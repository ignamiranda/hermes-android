package io.github.ignamiranda.hermesandroid

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.ignamiranda.hermesandroid.proxy.HttpProxy
import io.github.ignamiranda.hermesandroid.proxy.WebSocketProxy
import io.github.ignamiranda.hermesandroid.shell.AssetWebappBundle
import io.github.ignamiranda.hermesandroid.shell.ShellRuntime
import io.github.ignamiranda.hermesandroid.update.UpdateNotice
import io.github.ignamiranda.hermesandroid.webview.BackAction
import io.github.ignamiranda.hermesandroid.webview.BackPolicy
import io.github.ignamiranda.hermesandroid.webview.ShellChromeClient
import io.github.ignamiranda.hermesandroid.webview.ShellDownloadListener
import io.github.ignamiranda.hermesandroid.webview.ShellWebViewClient
import io.github.ignamiranda.hermesandroid.webview.pickedUris
import java.util.concurrent.Executors

/**
 * The shell's only screen: start the loopback server, then load the bundled Hermes UI from it
 * into a plain WebView. No gateway is contacted yet — the setup screen and proxy arrive in
 * later tickets.
 *
 * Server ownership lives in [ShellRuntime] so the proxy and auth tickets can register routes on
 * the same instance; this activity only starts it, loads [ShellRuntime.url] and stops it.
 *
 * Everything the WebView needs from the phone — the file picker, downloads, outside links, the
 * unreachable page and back — lives in the `webview/` package; this class only supplies the
 * activity's `ActivityResultLauncher` and the one-line wiring.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var errorView: TextView
    private lateinit var chromeClient: ShellChromeClient

    private val serverExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "hermes-shell-server")
    }

    @Volatile
    private var destroyed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webview)
        errorView = findViewById(R.id.shell_error)
        webView.setBackgroundColor(Color.parseColor("#111111"))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
        }

        // Phone behaviours (ticket 9). The picker's result comes back through the activity's
        // launcher; a backed-out picker arrives as a non-OK result and is cancelled in
        // ShellChromeClient rather than left hanging.
        val picker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            chromeClient.deliverResult(
                if (result.resultCode == Activity.RESULT_OK) result.data?.pickedUris() else null,
            )
        }
        chromeClient = ShellChromeClient(picker::launch)
        webView.webChromeClient = chromeClient
        webView.webViewClient = ShellWebViewClient(
            context = this,
            // The origin is only known once the server binds; a null answer means "not the
            // shell's page", so an early click cannot sneak a remote URL into the WebView.
            shellOrigin = { if (ShellRuntime.isRunning) ShellRuntime.url("/") else null },
            onUnreachable = { showError(R.string.shell_unreachable) },
        )
        webView.setDownloadListener(ShellDownloadListener.forContext(this))

        registerProxyRoutes()
        startShell()
        // One GitHub Releases check per launch, off the main thread and silent unless a newer
        // release exists (ticket 11). The banner, if any, is added over the shell root.
        UpdateNotice.watch(this)
    }

    /**
     * Ticket 5's REST proxy, installed once per process **before** the server binds: [ShellRuntime]
     * freezes its route table at start, so a route added later is a programming error and the page
     * would get the shell's 404 for every `/api` call.
     */
    private fun registerProxyRoutes() {
        if (proxyRegistered) return
        proxyRegistered = true
        runCatching {
            ShellRuntime.addRoutes(
                HttpProxy.forApp(applicationContext, assets) { notice -> Log.w(TAG, notice.message) },
                WebSocketProxy.forApp(applicationContext),
            )
        }.onFailure { Log.w(TAG, "Proxy routes were not registered; the shell was already running", it) }
    }

    private fun startShell() {
        serverExecutor.execute {
            try {
                ShellRuntime.start(AssetWebappBundle(assets))
                if (destroyed) {
                    ShellRuntime.stop()
                    return@execute
                }
                val url = ShellRuntime.url("/")
                runOnUiThread {
                    if (!destroyed) webView.loadUrl(url)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Could not start the local shell server", t)
                runOnUiThread {
                    if (!destroyed) showError(R.string.shell_error)
                }
            }
        }
    }

    private fun showError(messageId: Int) {
        errorView.text = getString(messageId)
        errorView.visibility = View.VISIBLE
    }

    /**
     * Standard Android 10 back: walk the WebView's history, and leave the app only at the root.
     * No double-tap-to-exit.
     */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (BackPolicy.actionFor(webView.canGoBack())) {
            BackAction.NAVIGATE_BACK -> webView.goBack()
            BackAction.FINISH_ACTIVITY -> finish()
        }
    }

    override fun onDestroy() {
        destroyed = true
        webView.destroy()
        serverExecutor.execute { ShellRuntime.stop() }
        serverExecutor.shutdown()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "HermesShell"

        /**
         * `ShellRuntime` outlives the activity and its routes are frozen at start, so the proxy is
         * registered once for the process rather than once per `onCreate`.
         */
        @Volatile
        var proxyRegistered = false
    }
}
