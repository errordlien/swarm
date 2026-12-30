package app.swarm.android

import android.annotation.SuppressLint
import android.content.Context
import android.util.AndroidRuntimeException
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import app.swarm.core.ChatException
import app.swarm.core.HiddenBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import android.os.Handler
import android.os.Looper

/** A web page nobody sees, to run code in. Android keeps it in a process of its own, away from Swarm's. */
class HiddenWebView(private val context: Context) : HiddenBrowser {
    @SuppressLint("SetJavaScriptEnabled")
    override suspend fun open(address: String, gone: () -> Unit): Closeable = withContext(Dispatchers.Main) {
        val view = try { WebView(context) } catch (e: AndroidRuntimeException) { throw ChatException("This device has no working WebView, which code runs in. Update or turn on Android System WebView.", e) }
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = false
        view.settings.allowContentAccess = false
        // Nobody sees the page, but the person is waiting for it.
        view.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        var dead = false
        fun end() {
            if (dead) return
            dead = true
            view.destroy()
            // Nothing a page kept may stay for the next. Swarm's other pages can't keep anything.
            WebStorage.getInstance().deleteAllData()
        }
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                gone()
                end()
                return true
            }
        }
        view.loadUrl(address)
        Closeable { Handler(Looper.getMainLooper()).post(::end) }
    }
}
