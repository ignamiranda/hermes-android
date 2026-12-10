package io.github.ignamiranda.hermesandroid.webview

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * Keeps the shell's own pages in the WebView and hands everything else to the phone.
 *
 * [LinkPolicy] makes the decision; this class only carries it out:
 *
 *  - `LOAD_IN_WEBVIEW` returns false, so the WebView navigates as usual;
 *  - `OPEN_EXTERNALLY` fires an `ACTION_VIEW` intent and returns true, which is how the WebView
 *    is told not to load the URL at all — the browser, mail app or dialer gets it instead.
 *
 * [onUnreachable] is the unreachable-gateway hook: when the main frame fails (the loopback
 * server died, or the gateway proxy answered nothing), the WebView's raw "net::ERR_..." page is
 * replaced with `about:blank` and the host activity is asked to draw its own honest error. The
 * WebView cannot refuse to show its error page, so blanking it is the mechanism.
 */
class ShellWebViewClient(
    private val context: Context,
    private val shellOrigin: () -> String?,
    private val onUnreachable: (url: String) -> Unit = {},
    private val openExternally: (Intent) -> Boolean = { context.openExternally(it) },
) : WebViewClient() {

    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest): Boolean {
        // A subframe is the page's own business: upstream embeds its own documents, and the
        // policy is about what replaces the shell, not what fills a box inside it.
        if (!request.isForMainFrame) return false
        val url = request.url.toString()
        return when (LinkPolicy.decide(url, shellOrigin())) {
            LinkDecision.LOAD_IN_WEBVIEW -> false
            LinkDecision.OPEN_EXTERNALLY -> {
                openExternally(viewIntent(request.url))
                Log.i(TAG, "handed $url to another app")
                true
            }
        }
    }

    override fun onReceivedError(view: WebView?, request: WebResourceRequest, error: WebResourceError) {
        // Subresource failures (a missing image, a websocket handshake) are not the shell being
        // unreachable; only a failed document is.
        if (!request.isForMainFrame) return
        onMainFrameError(view, request.url.toString(), "${error.errorCode} ${error.description}")
    }

    /**
     * The unreachable-gateway path, split out of [onReceivedError] so a device test can drive it
     * without a real failed navigation (the SDK's WebResourceError cannot be constructed).
     */
    internal fun onMainFrameError(view: WebView?, url: String, detail: String) {
        Log.w(TAG, "main frame failed: $url ($detail)")
        view?.stopLoading()
        view?.loadUrl(ABOUT_BLANK)
        onUnreachable(url)
    }

    private companion object {
        const val TAG = "HermesWebView"
        const val ABOUT_BLANK = "about:blank"
    }
}

/** The intent an outside link becomes: the phone picks the app that can open it. */
internal fun viewIntent(uri: Uri): Intent = Intent(Intent.ACTION_VIEW, uri)

/**
 * Returns true when some app took the intent. A phone with no browser, no mail app or no dialer
 * is not an error worth crashing over — the link simply goes nowhere, as it would in Chrome.
 */
internal fun Context.openExternally(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (e: ActivityNotFoundException) {
    Log.w("HermesWebView", "no activity for ${intent.data}", e)
    false
} catch (e: SecurityException) {
    Log.w("HermesWebView", "not allowed to open ${intent.data}", e)
    false
}
