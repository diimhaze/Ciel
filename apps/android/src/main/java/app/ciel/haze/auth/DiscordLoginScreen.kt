package app.ciel.haze.auth

import android.annotation.SuppressLint
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.ciel.haze.data.TrackLog
import app.ciel.haze.data.web.QuietWebChromeClient

private const val TOKEN_SNIPPET = """
    (function () {
      try {
        var frame = document.createElement('iframe');
        document.body.appendChild(frame);
        var token = frame.contentWindow.localStorage.token;
        document.body.removeChild(frame);
        alert(token ? token.slice(1, -1) : '');
      } catch (e) {
        alert('');
      }
    })()
"""

private const val MAX_TOKEN_ATTEMPTS = 12
private const val TOKEN_RETRY_MS = 500L

internal fun isAllowedDiscordWebUrl(url: String?): Boolean {
    val host = runCatching { java.net.URI(url ?: return false).host?.lowercase() }.getOrNull() ?: return false
    return host == "discord.com" || host.endsWith(".discord.com") ||
        host == "discordapp.com" || host.endsWith(".discordapp.com")
}

fun clearDiscordWebSession() {
    val cookies = runCatching { CookieManager.getInstance() }.getOrNull()
    if (cookies != null) {
        DISCORD_SESSION_ORIGINS.forEach { origin ->
            val names = cookies.getCookie(origin)?.split(";")
                ?.map { it.substringBefore("=").trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()
            for (name in names) {
                val expired = "$name=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
                cookies.setCookie(origin, expired)
                cookies.setCookie(origin, "$expired; Domain=.discord.com")
                cookies.setCookie(origin, "$expired; Domain=.discordapp.com")
            }
        }
        runCatching { cookies.flush() }
    }
    runCatching {
        val storage = WebStorage.getInstance()
        DISCORD_SESSION_ORIGINS.forEach { storage.deleteOrigin(it) }
    }
}

private val DISCORD_SESSION_ORIGINS = listOf(
    "https://discord.com",
    "https://discordapp.com",
)

internal fun isDiscordTokenShape(token: String): Boolean =
    token.length >= 50 &&
        token.none { it.isWhitespace() } &&
        token.count { it == '.' } == 2

private val WEBVIEW_VERSION_TOKEN = Regex("""Version/\d+(\.\d+)*\s*""")

private const val FALLBACK_USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; SM-S921U; Build/UP1A.231005.007) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/129.0.0.0 Mobile Safari/537.36"

internal fun browserUserAgent(platformUserAgent: String?): String {
    val stripped = platformUserAgent
        ?.replace("; wv", "")
        ?.replace(WEBVIEW_VERSION_TOKEN, "")
        ?.replace("  ", " ")
        ?.trim()
    return stripped?.takeIf { it.contains("Chrome/") } ?: FALLBACK_USER_AGENT
}

private fun isSignedIn(url: String?): Boolean =
    url != null &&
        url.startsWith("https://discord.com/") &&
        !url.contains("/login") &&
        !url.contains("/register")

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun DiscordLoginScreen(
    onTokenCaptured: (token: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }

    var generation by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.key(generation) {
    AndroidView(
        modifier = modifier.fillMaxSize(),
        factory = { context ->
            WebView(context).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )

                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = browserUserAgent(settings.userAgentString)

                var captured = false
                var attempts = 0

                fun harvestToken() {
                    if (captured) return
                    if (attempts >= MAX_TOKEN_ATTEMPTS) {
                        TrackLog.w(
                            "Discord",
                            "no token in localStorage after $attempts tries",
                            about = null,
                        )
                        return
                    }
                    attempts++
                    evaluateJavascript(TOKEN_SNIPPET, null)
                }

                webViewClient = object : WebViewClient() {
                    override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        webView = null
                        app.ciel.haze.data.web.disposeWebView(view)
                        generation++
                        return true
                    }

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                        if (!isAllowedDiscordWebUrl(url)) return true
                        if (isSignedIn(url)) harvestToken()
                        return false
                    }

                    override fun doUpdateVisitedHistory(
                        view: WebView?,
                        url: String?,
                        isReload: Boolean,
                    ) {
                        if (isAllowedDiscordWebUrl(url) && isSignedIn(url)) harvestToken()
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        canGoBack = view?.canGoBack() == true
                        if (isAllowedDiscordWebUrl(url) && isSignedIn(url)) harvestToken()
                    }
                }

                webChromeClient = object : QuietWebChromeClient() {
                    override fun onJsAlert(
                        view: WebView,
                        url: String,
                        message: String,
                        result: JsResult,
                    ): Boolean {
                        result.confirm()
                        if (captured) return true
                        if (!isAllowedDiscordWebUrl(view.url) || !isDiscordTokenShape(message)) {
                            view.postDelayed({ harvestToken() }, TOKEN_RETRY_MS)
                            return true
                        }

                        val token = message.takeUnless {
                            it.isBlank() || it == "null" || it == "undefined"
                        }
                        if (token == null) {
                            view.postDelayed({ harvestToken() }, TOKEN_RETRY_MS)
                            return true
                        }

                        captured = true
                        TrackLog.d("Discord", "token captured after $attempts read(s)", about = null)
                        view.visibility = View.GONE
                        onTokenCaptured(token)
                        return true
                    }
                }

                webView = this
                loadUrl("https://discord.com/login")
            }
        },
        onRelease = { app.ciel.haze.data.web.disposeWebView(it) },
    )
    }

    BackHandler(enabled = canGoBack) {
        webView?.goBack()
    }
}
