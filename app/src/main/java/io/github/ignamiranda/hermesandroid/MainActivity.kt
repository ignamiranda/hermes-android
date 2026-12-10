package io.github.ignamiranda.hermesandroid

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebView
import android.widget.TextView
import io.github.ignamiranda.hermesandroid.shell.AssetWebappBundle
import io.github.ignamiranda.hermesandroid.shell.ShellRuntime
import java.util.concurrent.Executors

/**
 * The shell's only screen for this ticket: start the loopback server, then load the bundled
 * Hermes UI from it into a plain WebView. No gateway is contacted yet — the setup screen,
 * proxy and phone behaviours arrive in later tickets.
 *
 * Server ownership lives in [ShellRuntime] so the proxy and auth tickets can register routes on
 * the same instance; this activity only starts it, loads [ShellRuntime.url] and stops it.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var errorView: TextView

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

        startShell()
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
                    if (!destroyed) {
                        errorView.text = getString(R.string.shell_error)
                        errorView.visibility = View.VISIBLE
                    }
                }
            }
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
    }
}
