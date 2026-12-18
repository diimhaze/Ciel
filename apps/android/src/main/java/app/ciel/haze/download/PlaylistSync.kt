package app.ciel.haze.download

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.ciel.haze.R
import app.ciel.haze.data.DebugLog as Log
import app.ciel.haze.data.LikeState
import app.ciel.haze.data.YtMusicRepository
import app.ciel.haze.data.model.LikeStatus
import app.ciel.haze.data.model.Song
import app.ciel.haze.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.TimeUnit

object PlaylistSync {

    private const val TAG = "Ciel"
    private const val PERIODIC_WORK = "playlist_sync"
    private const val ONE_OFF_WORK = "playlist_sync_now"
    private const val LIKED_WORK = "liked_sync_soon"
    private const val PREFS = "ciel_playlist_sync"
    private const val KEY_LAST_CHECK = "last_complete_check"
    private const val CHANNEL_ID = "playlist_updates"
    internal const val KEY_APPROVED = "approved"
    internal const val KEY_LIKED_ONLY = "liked_only"

    private const val PERIOD_HOURS = 12L
    private const val FLEX_HOURS = 4L

    private const val CATCH_UP_MILLIS = 6L * 60 * 60 * 1000

    internal const val ASK_ABOVE = 50

    private const val LIKED_SETTLE_SECONDS = 20L

    private const val PAUSE_MILLIS = 400L

    private val running = Mutex()

    private val enabled: Boolean
        get() = AppSettings.syncDownloadedPlaylists.value || AppSettings.downloadLikedSongs.value

    fun init(app: Application) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope.launch {
            var was: Pair<Boolean, Boolean>? = null
            AppSettings.syncDownloadedPlaylists
                .combine(AppSettings.downloadLikedSongs) { playlists, liked -> playlists to liked }
                .combine(AppSettings.wifiOnlyDownloads) { settings, wifiOnly -> settings to wifiOnly }
                .distinctUntilChanged()
                .collect { (settings, wifiOnly) ->
                    val (playlists, liked) = settings
                    val before = was
                    if (playlists || liked) {
                        schedule(app, wifiOnly, replace = before != null)
                        val turnedOn = before != null &&
                            ((playlists && !before.first) || (liked && !before.second))
                        if (turnedOn) checkNow(app)
                    } else if (before != null) {
                        cancel(app)
                    }
                    was = settings
                }
        }
        scope.launch {
            var before = LikeState.overrides.value
            LikeState.overrides.collect { now ->
                val newlyLiked = now.any { (id, status) ->
                    status == LikeStatus.LIKE && before[id] != LikeStatus.LIKE
                }
                before = now
                if (newlyLiked && AppSettings.downloadLikedSongs.value) checkLikedSoon(app)
            }
        }
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (enabled && catchUpDue(app)) checkNow(app)
            }
        })
    }

    fun checkNow(context: Context, approved: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInputData(workDataOf(KEY_APPROVED to approved))
            .build()
        val policy = if (approved) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(ONE_OFF_WORK, policy, request)
    }

    private fun checkLikedSoon(context: Context) {
        val request = OneTimeWorkRequestBuilder<PlaylistSyncWorker>()
            .setConstraints(constraints(AppSettings.wifiOnlyDownloads.value))
            .setInitialDelay(LIKED_SETTLE_SECONDS, TimeUnit.SECONDS)
            .setInputData(workDataOf(KEY_LIKED_ONLY to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(LIKED_WORK, ExistingWorkPolicy.REPLACE, request)
    }

    internal fun cancel(context: Context) {
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(PERIODIC_WORK)
        work.cancelUniqueWork(ONE_OFF_WORK)
        work.cancelUniqueWork(LIKED_WORK)
    }

    private fun schedule(context: Context, wifiOnly: Boolean, replace: Boolean) {
        val request = PeriodicWorkRequestBuilder<PlaylistSyncWorker>(
            PERIOD_HOURS,
            TimeUnit.HOURS,
            FLEX_HOURS,
            TimeUnit.HOURS,
        ).setConstraints(constraints(wifiOnly)).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            PERIODIC_WORK,
            if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    private fun constraints(wifiOnly: Boolean): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .setRequiresBatteryNotLow(true)
        .setRequiresStorageNotLow(true)
        .build()

    private fun catchUpDue(context: Context): Boolean =
        System.currentTimeMillis() - prefs(context).getLong(KEY_LAST_CHECK, 0L) >= CATCH_UP_MILLIS

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal suspend fun check(context: Context, approved: Boolean, likedOnly: Boolean = false) {
        if (approved || likedOnly) running.lock() else if (!running.tryLock()) return
        try {
            if (!storageWritable(context)) return
            var whole = true
            if (!likedOnly && AppSettings.syncDownloadedPlaylists.value) {
                for (id in Downloads.collections.value.keys) {
                    if (!AppSettings.syncDownloadedPlaylists.value || !AppSettings.downloadsAllowedNow) {
                        whole = false
                        break
                    }
                    val record = Downloads.collections.value[id] ?: continue
                    val browseId = syncableBrowseId(record) ?: continue
                    if (browseId == YtMusicRepository.LIKED_MUSIC && AppSettings.downloadLikedSongs.value) continue
                    val listing = readWholePlaylist(
                        first = { YtMusicRepository.browseSongs(browseId) },
                        more = { YtMusicRepository.moreSongs(it) },
                    )
                    if (!listing.complete) whole = false
                    update(context, record, listing, approved)
                    delay(PAUSE_MILLIS)
                }
            }
            if (AppSettings.downloadLikedSongs.value) {
                if (!AppSettings.downloadsAllowedNow || !checkLiked(context, approved, likedOnly)) whole = false
            }
            if (whole && !likedOnly) prefs(context).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        } finally {
            running.unlock()
        }
    }

    private suspend fun checkLiked(context: Context, approved: Boolean, newestOnly: Boolean): Boolean {
        val existing = Downloads.collections.value[YtMusicRepository.LIKED_MUSIC]
        val listing = if (newestOnly && existing != null) {
            val page = YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC).getOrNull()
                ?: return false
            Listing(page.songs.distinctBy { it.videoId }, complete = true, cover = page.header?.thumbnailUrl)
        } else {
            readWholePlaylist(
                first = { YtMusicRepository.browseSongs(YtMusicRepository.LIKED_MUSIC) },
                more = { YtMusicRepository.moreSongs(it) },
            )
        }
        val record = existing ?: SavedCollection(
            id = YtMusicRepository.LIKED_MUSIC,
            title = context.getString(R.string.auto_liked),
            thumbnailUrl = listing.cover,
            playlist = true,
        )
        update(
            context,
            record,
            listing,
            approved = approved || existing == null,
            create = existing == null,
            announce = !newestOnly,
        )
        return listing.complete
    }

    private suspend fun update(
        context: Context,
        record: SavedCollection,
        listing: Listing,
        approved: Boolean,
        create: Boolean = false,
        announce: Boolean = true,
    ) {
        val fresh = newTracks(listing.songs, record)
        val notification = record.id.hashCode()
        if (fresh.isEmpty()) {
            notifications(context)?.cancel(notification)
            return
        }
        if (fresh.size > ASK_ABOVE && !approved) {
            post(context, notification, askNotification(context, notification, record.title, fresh.size))
            return
        }
        val saved = Downloads.saved.value
        val (onDevice, missing) = fresh.partition { it.videoId in saved }
        val cover = listing.cover ?: record.thumbnailUrl?.takeIf { it.startsWith("http") }
        val fetch = missing.map { song ->
            if (song.thumbnailUrl.isNullOrBlank() && cover != null) song.copy(thumbnailUrl = cover) else song
        }
        val handled = onDevice.mapTo(HashSet()) { it.videoId } + Downloads.downloadNow(context, fetch, record.title)

        val current = Downloads.collections.value[record.id] ?: record.takeIf { create } ?: return
        val order = listingToRecord(listing.songs, current, handled)
        Downloads.rememberCollection(
            DownloadTarget(
                id = current.id,
                title = current.title,
                subtitle = current.subtitle,
                thumbnailUrl = current.thumbnailUrl,
                playlist = true,
            ),
            order,
        )
        val arrived = missing.count { it.videoId in handled && it.videoId in Downloads.saved.value }
        if (announce && arrived > 0) post(context, notification, doneNotification(context, record.title, arrived))
    }

    private fun storageWritable(context: Context): Boolean =
        !AppSettings.exportDownloads.value || !DownloadStore.needsLegacyPermission() ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    internal class Listing(val songs: List<Song>, val complete: Boolean, val cover: String? = null)

    internal suspend fun readWholePlaylist(
        first: suspend () -> Result<YtMusicRepository.SongPage>,
        more: suspend (String) -> Result<YtMusicRepository.SongPage>,
    ): Listing {
        val opening = first().getOrNull() ?: return Listing(emptyList(), complete = false)
        val cover = opening.header?.thumbnailUrl
        val songs = LinkedHashMap<String, Song>()
        opening.songs.forEach { songs.putIfAbsent(it.videoId, it) }
        var next = opening.continuation
        while (next != null) {
            delay(PAUSE_MILLIS)
            val page = more(next).getOrNull() ?: return Listing(songs.values.toList(), complete = false, cover)
            val before = songs.size
            page.songs.forEach { songs.putIfAbsent(it.videoId, it) }
            if (songs.size == before) break
            next = page.continuation
        }
        return Listing(songs.values.toList(), complete = true, cover)
    }

    internal fun syncableBrowseId(record: SavedCollection): String? {
        val id = record.id
        return when {
            !record.playlist || ':' in id || id.startsWith("MP") -> null
            id.startsWith("VL") -> id
            else -> "VL$id"
        }
    }

    internal fun newTracks(listing: List<Song>, record: SavedCollection): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId !in known }
    }

    internal fun listingToRecord(listing: List<Song>, record: SavedCollection, handled: Set<String>): List<Song> {
        val known = record.videoIds.toHashSet()
        return listing.filter { it.videoId in known || it.videoId in handled }
    }

    private fun notifications(context: Context): NotificationManager? =
        context.getSystemService(NotificationManager::class.java)

    private fun post(context: Context, id: Int, notification: Notification) {
        val manager = notifications(context) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.playlist_updates_channel),
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        runCatching { manager.notify(id, notification) }
            .onFailure { Log.w(TAG, "playlist update not posted: ${it.message}") }
    }

    private fun askNotification(context: Context, id: Int, playlist: String, count: Int): Notification {
        val approve = PendingIntent.getBroadcast(
            context,
            id,
            Intent(context, PlaylistSyncApproval::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_ask_title, playlist, count))
            .addAction(0, context.getString(R.string.save), approve)
            .setContentIntent(context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, id, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            })
            .build()
    }

    private fun doneNotification(context: Context, playlist: String, count: Int): Notification {
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }
        return builder(context)
            .setContentTitle(context.getString(R.string.playlist_sync_done_title, playlist, count))
            .setContentIntent(open)
            .build()
    }

    private fun builder(context: Context) = NotificationCompat.Builder(context, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification_logo)
        .setAutoCancel(true)
}

class PlaylistSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (!AppSettings.syncDownloadedPlaylists.value && !AppSettings.downloadLikedSongs.value) {
            PlaylistSync.cancel(applicationContext)
            return Result.success()
        }
        PlaylistSync.check(
            applicationContext,
            approved = inputData.getBoolean(PlaylistSync.KEY_APPROVED, false),
            likedOnly = inputData.getBoolean(PlaylistSync.KEY_LIKED_ONLY, false),
        )
        return Result.success()
    }
}

class PlaylistSyncApproval : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        PlaylistSync.checkNow(context, approved = true)
    }
}
