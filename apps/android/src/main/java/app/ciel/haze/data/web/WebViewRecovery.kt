package app.ciel.haze.data.web

import android.view.ViewGroup
import android.webkit.WebView
import java.util.WeakHashMap

// WebViews are disposed on the main thread. A renderer failure can also trigger onRelease.
private val disposedViews = WeakHashMap<WebView, Unit>()

internal fun disposeWebView(view: WebView) {
    if (disposedViews.put(view, Unit) != null) return
    (view.parent as? ViewGroup)?.removeView(view)
    view.destroy()
}
