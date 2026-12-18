package app.ciel.haze.data.sources

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import app.ciel.haze.auth.EncryptedPrefs
import app.ciel.haze.data.Http
import app.ciel.haze.data.TrackLog
import app.ciel.haze.data.proxy.ProxyConfig
import app.ciel.haze.data.proxy.ProxyRouter
import app.ciel.haze.data.proxy.SourceProxy
import app.ciel.haze.data.proxy.SourceRoute
import app.ciel.haze.data.settings.AppSettings
import app.ciel.haze.data.settings.permits
import app.ciel.haze.data.sources.addon.AddonAuth
import app.ciel.haze.data.sources.addon.AddonClient
import app.ciel.haze.data.sources.addon.AddonException
import app.ciel.haze.data.sources.addon.AddonQualityOption
import app.ciel.haze.data.sources.addon.AddonUrlCodec
import app.ciel.haze.data.sources.addon.DetectedFormat
import app.ciel.haze.data.sources.addon.SourceFormats
import app.ciel.haze.data.settings.AudioQuality
import app.ciel.haze.playback.audio.LosslessOutput
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import java.util.UUID

@Serializable
data class SourceConfig(
    val id: String = UUID.randomUUID().toString(),
    val kind: SourceKind,
    val label: String = "",
    val baseUrl: String = "",
    val proxy: SourceProxy = SourceProxy(),
    val enabled: Boolean = kind != SourceKind.JIOSAAVN && kind != SourceKind.NETEASE,
    val allowDownloads: Boolean = true,
    val checkValidLossless: Boolean = false,
    val qualityOptions: List<AddonQualityOption> = emptyList(),
    val pickedQuality: String? = null,
    val cielAuth: Boolean? = null,
) {
    val activeQuality: AddonQualityOption?
        get() = qualityOptions.firstOrNull { it.value == pickedQuality } ?: qualityOptions.firstOrNull()

    val awaitsLosslessOutput: Boolean
        get() = checkValidLossless && !LosslessOutput.capable

    val needsAddonUpdate: Boolean
        get() = kind == SourceKind.ADDON && cielAuth == false

    internal fun withPolicyOf(other: SourceConfig) =
        copy(
            allowDownloads = other.allowDownloads,
            checkValidLossless = other.checkValidLossless,
            qualityOptions = other.qualityOptions,
            cielAuth = other.cielAuth,
        )

    val displayName: String
        get() = label.ifBlank {
            baseUrl.takeIf { it.isNotBlank() }
                ?.let { runCatching { Uri.parse(it).host }.getOrNull() }
                ?: kind.label
        }

    val isComplete: Boolean
        get() = !kind.needsServer || baseUrl.isNotBlank()
}

object SourceRegistry {

    private const val TAG = "Ciel"

    private lateinit var prefs: SharedPreferences

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val configs = MutableStateFlow<List<SourceConfig>>(emptyList())

    private var instances: Map<String, MusicSource> = emptyMap()

    fun init(context: Context) {
        prefs = EncryptedPrefs.open(context, "ciel_sources", "ciel_sources_plain")

        val stored = prefs.getString(KEY_SOURCES, null)?.let(::decodeStored) ?: emptyList()
        val jioOptInMigrationDone = prefs.getBoolean(KEY_JIOSAAVN_OPT_IN_V1, false)
        val defaultsSeeded = prefs.getBoolean(KEY_DEFAULT_ADDONS_V1, false)
        val archiveDefaultSet = prefs.getBoolean(KEY_ARCHIVE_OPT_IN, false)
        val after = sourcesForInit(stored, forceJioSaavnOff = !jioOptInMigrationDone, seedDefaultAddons = !defaultsSeeded)
            .map { if (!archiveDefaultSet && it.kind == SourceKind.ADDON && it.baseUrl.trimEnd('/') == DEFAULT_ADDONS[1])
                it.copy(enabled = false) else it }

        publish(after, persist = false)
        if (after != stored || !jioOptInMigrationDone || !defaultsSeeded || !archiveDefaultSet) {
            prefs.edit()
                .putString(KEY_SOURCES, json.encodeToString(ListSerializer(SourceConfig.serializer()), after))
                .putBoolean(KEY_JIOSAAVN_OPT_IN_V1, true)
                .putBoolean(KEY_DEFAULT_ADDONS_V1, true)
                .putBoolean(KEY_ARCHIVE_OPT_IN, true)
                .apply()
        }
    }

    internal fun sourcesForInit(
        stored: List<SourceConfig>,
        forceJioSaavnOff: Boolean,
        seedDefaultAddons: Boolean = false,
    ): List<SourceConfig> {
        val stored = stored.map { config ->
            if (config.kind == SourceKind.ADDON) {
                config.copy(baseUrl = config.baseUrl.replace(ARCHIVE_HOST_MIGRATION, "archive"))
            } else config
        }
        val defaults = if (!seedDefaultAddons) emptyList() else DEFAULT_ADDONS
            .filter { url -> stored.none { it.kind == SourceKind.ADDON && it.baseUrl.trimEnd('/') == url } }
            .map { SourceConfig(kind = SourceKind.ADDON, baseUrl = it, enabled = it == DEFAULT_ADDONS[0]) }
        val seeded = defaults + stored + BUILT_IN_KINDS
            .filter { kind -> stored.none { it.kind == kind } }
            .map { SourceConfig(kind = it) }

        return seeded
            .filterNot { it.kind == SourceKind.MODULE }
            .map { config ->
                when {
                    config.kind == SourceKind.JIOSAAVN && forceJioSaavnOff -> config.copy(enabled = false)
                    else -> config
                }
            }
    }

    private fun decodeStored(raw: String): List<SourceConfig> {
        val elements = runCatching { json.parseToJsonElement(raw).jsonArray }
            .getOrElse { return emptyList() }
        return elements.mapNotNull { element ->
            runCatching { json.decodeFromJsonElement(SourceConfig.serializer(), element) }
                .onFailure { TrackLog.w(TAG, "dropping unreadable stored source: ${it.message}") }
                .getOrNull()
        }
    }

    fun active(): List<MusicSource> {
        val unverified = AddonAuth.standingRefusal() != null
        return enabledConfigs(configs.value)
            .filterNot { it.awaitsLosslessOutput }
            .filterNot { unverified && it.kind == SourceKind.ADDON && it.cielAuth == true }
            .sortedBy { it.kind.rank }
            .mapNotNull { instances[it.id] }
    }

    fun activeForDownload(): List<MusicSource> =
        active().filter { config(it.configId)?.allowDownloads != false }

    enum class DownloadExclusion {
        DOWNLOADS_NOT_ALLOWED,

        NEEDS_LOSSLESS_OUTPUT,
    }

    fun addonsLeftOutOfDownloads(): List<Pair<SourceConfig, DownloadExclusion>> =
        enabledConfigs(configs.value)
            .filter { it.kind == SourceKind.ADDON }
            .mapNotNull { config ->
                when {
                    !config.allowDownloads -> config to DownloadExclusion.DOWNLOADS_NOT_ALLOWED
                    config.awaitsLosslessOutput -> config to DownloadExclusion.NEEDS_LOSSLESS_OUTPUT
                    else -> null
                }
            }

    fun updatePolicy(
        configId: String,
        allowDownloads: Boolean,
        checkValidLossless: Boolean,
        qualityOptions: List<AddonQualityOption>,
        cielAuth: Boolean,
    ) {
        val current = config(configId) ?: return
        if (current.allowDownloads == allowDownloads &&
            current.checkValidLossless == checkValidLossless &&
            current.qualityOptions == qualityOptions &&
            current.cielAuth == cielAuth
        ) {
            return
        }
        TrackLog.d(
            TAG,
            "${current.displayName}: manifest now says allowDownloads=$allowDownloads " +
                "checkValidLossless=$checkValidLossless qualityOptions=${qualityOptions.map { it.value }} " +
                "cielAuth=$cielAuth",
        )
        publish(
            configs.value.map {
                if (it.id == configId) {
                    it.copy(
                        allowDownloads = allowDownloads,
                        checkValidLossless = checkValidLossless,
                        qualityOptions = qualityOptions,
                        cielAuth = cielAuth,
                    )
                } else {
                    it
                }
            },
        )
    }

    fun markAddonOutdated(configId: String) {
        val current = config(configId) ?: return
        if (current.cielAuth == false) return
        TrackLog.d(TAG, "${current.displayName}: no usable manifest, so it can't declare cielAuth")
        publish(configs.value.map { if (it.id == configId) it.copy(cielAuth = false) else it })
    }

    internal fun enabledConfigs(configs: List<SourceConfig>): List<SourceConfig> =
        configs.filter { it.enabled && it.isComplete }

    fun activeForPlayback(): List<MusicSource> {
        val ceiling = AppSettings.effectiveAudioQuality
        return active().filter { ceiling.permits(it.kind) }
    }

    fun permitsForPlayback(
        configId: String?,
        ceiling: AudioQuality = AppSettings.effectiveAudioQuality,
    ): Boolean {
        val kind = configId?.let { config(it)?.kind } ?: return true
        return ceiling.permits(kind)
    }

    fun instance(configId: String): MusicSource? = instances[configId]

    fun config(configId: String): SourceConfig? = configs.value.firstOrNull { it.id == configId }

    fun clearCompletedAddonTrackCalls() {
        instances.values
            .filterIsInstance<AddonSource>()
            .forEach(AddonSource::clearCompletedTrackCalls)
    }

    fun add(config: SourceConfig) = publish(configs.value + config.tidied())

    fun update(config: SourceConfig) =
        config.tidied().let { tidied ->
            publish(configs.value.map { if (it.id == tidied.id) tidied else it })
        }

    private fun SourceConfig.tidied(): SourceConfig =
        if (kind == SourceKind.ADDON) {
            copy(
                baseUrl = AddonClient.normalizeBase(baseUrl),
                proxy = proxy.normalized(),
            )
        } else {
            copy(proxy = proxy.normalized())
        }

    fun remove(configId: String) {
        val target = config(configId) ?: return
        if (target.kind in BUILT_IN_KINDS) return
        publish(configs.value.filterNot { it.id == configId })
    }

    fun setEnabled(configId: String, enabled: Boolean) {
        publish(configs.value.map { if (it.id == configId) it.copy(enabled = enabled) else it })
    }

    fun reorderAddons(orderedIds: List<String>) {
        val addons = configs.value.filter { it.kind.isUserAdded }
        if (addons.size < 2) return
        val byId = addons.associateBy { it.id }
        val moved = orderedIds.mapNotNull(byId::get)
        val missed = addons.filterNot { config -> moved.any { it.id == config.id } }
        val reordered = moved + missed
        if (reordered.map { it.id } == addons.map { it.id }) return
        publish(reordered + configs.value.filterNot { it.kind.isUserAdded })
    }

    private fun publish(next: List<SourceConfig>, persist: Boolean = true) {
        configs.value = next
        val proxyRoutes = next
            .filter { it.kind.isUserAdded && it.baseUrl.isNotBlank() }
            .mapNotNull { config ->
                ProxyRouter.hostOf(config.baseUrl)?.let { host ->
                    SourceRoute(
                        sourceId = config.id,
                        host = host,
                        mode = config.proxy.mode,
                        config = config.proxy.customConfig() ?: ProxyConfig(),
                    )
                }
            }
        if (ProxyRouter.setSourceRoutes(proxyRoutes)) Http.evictConnectionsInBackground()
        val previous = instances
        instances = next.associate { config ->
            val existing = previous[config.id]?.takeIf { it.configuredBy(config) }
            config.id to (existing ?: build(config))
        }
        previous.values.filterNot { it in instances.values }
            .filterIsInstance<AddonSource>()
            .forEach { it.release() }
        if (persist && ::prefs.isInitialized) {
            prefs.edit()
                .putString(KEY_SOURCES, json.encodeToString(ListSerializer(SourceConfig.serializer()), next))
                .apply()
        }
    }

    suspend fun identify(url: String, existing: SourceConfig? = null): Result<SourceConfig> {
        val detected = SourceFormats.identify(url).getOrElse { return Result.failure(it) }
        return when (detected) {
            is DetectedFormat.Addon -> Result.success(
                (existing ?: SourceConfig(kind = SourceKind.ADDON)).copy(
                    kind = SourceKind.ADDON,
                    baseUrl = detected.baseUrl,
                    label = detected.manifest.displayName,
                    allowDownloads = detected.manifest.downloadsAllowed,
                    checkValidLossless = detected.manifest.requiresLosslessOutput,
                    qualityOptions = detected.manifest.qualityOptions,
                    cielAuth = detected.manifest.requiresCielAuth,
                    pickedQuality = existing?.pickedQuality?.takeIf { picked ->
                        detected.manifest.qualityOptions.any { it.value == picked }
                    },
                ),
            )
            is DetectedFormat.ModuleIndex -> Result.success(
                (existing ?: SourceConfig(kind = SourceKind.CUSTOM_MODULE)).copy(
                    kind = SourceKind.CUSTOM_MODULE,
                    baseUrl = detected.url,
                    label = existing?.label.orEmpty(),
                    qualityOptions = emptyList(),
                    pickedQuality = null,
                ),
            )
            is DetectedFormat.Unsupported -> Result.failure(AddonException(detected.reason))
        }
    }

    fun duplicateOf(url: String, exceptId: String? = null): SourceConfig? {
        val wanted = canonicalUrl(url)
        if (wanted.isEmpty()) return null
        return configs.value.firstOrNull { it.id != exceptId && canonicalUrl(it.baseUrl) == wanted }
    }

    private fun canonicalUrl(raw: String): String {
        val trimmed = AddonUrlCodec.resolve(raw).trim().trimEnd('/')
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed
        val path = parsed.encodedPath.trimEnd('/')
        val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
        return "${parsed.scheme}://${parsed.host}${if (parsed.port != defaultPort(parsed.scheme)) ":${parsed.port}" else ""}$path$query"
    }

    private fun defaultPort(scheme: String) = if (scheme == "https") 443 else 80

    suspend fun probeCandidate(config: SourceConfig): SourceHealth = build(config).health()

    private fun build(config: SourceConfig): MusicSource = when (config.kind) {
        SourceKind.ADDON -> AddonSource(config)
        SourceKind.CUSTOM_MODULE -> ModuleSource(config)
        SourceKind.MODULE -> ModuleSource(config)
        SourceKind.JIOSAAVN -> JioSaavnSource(config)
        SourceKind.NETEASE -> NeteaseSource(config)
        SourceKind.YOUTUBE -> YouTubeSource(config)
    }

    private fun MusicSource.configuredBy(config: SourceConfig): Boolean =
        this is ConfigBacked && this.config.withPolicyOf(config) == config

    internal interface ConfigBacked {
        val config: SourceConfig
    }

    fun trackKey(configId: String, trackId: String) = "$PREFIX$configId$SEPARATOR$trackId"

    fun parseTrackKey(key: String): Pair<String, String>? = SourceTrackKeys.parse(key)

    fun trackUri(configId: String, trackId: String): String =
        Uri.Builder()
            .scheme("ciel")
            .authority("source")
            .appendQueryParameter("s", configId)
            .appendQueryParameter("t", trackId)
            .build()
            .toString()

    private val BUILT_IN_KINDS = listOf(SourceKind.JIOSAAVN, SourceKind.NETEASE, SourceKind.YOUTUBE)

    private const val KEY_SOURCES = "sources"
    private const val KEY_JIOSAAVN_OPT_IN_V1 = "jiosaavn_opt_in_v1"
    private const val KEY_DEFAULT_ADDONS_V1 = "default_addons_v1"
    private const val KEY_ARCHIVE_OPT_IN = "archive_opt_in_v1"
    internal val DEFAULT_ADDONS = listOf("https://flachires.ciel.party", "https://archive.ciel.party",
        "https://monochrome.ciel.party", "https://hires.ciel.party", "https://flaclo.ciel.party",
        "https://trueloss.ciel.party", "https://selfflac.ciel.party", "https://loless.ciel.party")
    private val ARCHIVE_HOST_MIGRATION = Regex("(?<=://)archives(?=\\.ciel\\.party(?:[/:?#]|$))", RegexOption.IGNORE_CASE)
    private const val PREFIX = "src:"
    private const val SEPARATOR = "::"
}
