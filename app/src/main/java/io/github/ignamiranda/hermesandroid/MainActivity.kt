package io.github.ignamiranda.hermesandroid

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebView
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import io.github.ignamiranda.hermesandroid.auth.CallbackRoute
import io.github.ignamiranda.hermesandroid.auth.ShellAuth
import io.github.ignamiranda.hermesandroid.auth.SignInFailure
import io.github.ignamiranda.hermesandroid.auth.SignInOutcome
import io.github.ignamiranda.hermesandroid.auth.StartResult
import io.github.ignamiranda.hermesandroid.gateway.GatewayPrefs
import io.github.ignamiranda.hermesandroid.gateway.GatewaySetupActivity
import io.github.ignamiranda.hermesandroid.proxy.HttpProxy
import io.github.ignamiranda.hermesandroid.proxy.WebSocketProxy
import io.github.ignamiranda.hermesandroid.shell.AssetWebappBundle
import io.github.ignamiranda.hermesandroid.shell.BootGlobals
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
 * into a plain WebView.
 *
 * Sign-in (ticket 7) is the gateway's own RFC 8252 broker flow, started from the native panel in
 * [R.layout.activity_main] and finished by the system browser on the shell's `/callback`. The
 * session lives in memory ([io.github.ignamiranda.hermesandroid.auth.ShellAuth]); after it lands,
 * the page is reloaded and the shell's own index carries the sessionStorage credential the bundled
 * SPA reads. Nothing about the app's UI is a sign-in form of the shell's own.
 *
 * Server ownership lives in [ShellRuntime] so the proxy and auth tickets register routes on the
 * same instance; this activity only starts it, loads [ShellRuntime.url] and stops it.
 *
 * Everything the WebView needs from the phone — the file picker, downloads, outside links, the
 * unreachable page and back — lives in the `webview/` package; this class only supplies the
 * activity's `ActivityResultLauncher` and the one-line wiring.
 */
class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var errorView: TextView
    private lateinit var chromeClient: ShellChromeClient

    private lateinit var signInPanel: View
    private lateinit var signInStatus: TextView
    private lateinit var signInButton: Button

    /** Set once the signed-in page has been reloaded, so a return from the browser reloads once. */
    private var reloadedSignedIn = false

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
        signInPanel = findViewById(R.id.sign_in_panel)
        signInStatus = findViewById(R.id.sign_in_status)
        signInButton = findViewById(R.id.sign_in_button)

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

        ShellAuth.install(this)
        ShellAuth.signIn().onOutcome = { outcome -> runOnUiThread { renderOutcome(outcome) } }
        signInButton.setOnClickListener { beginSignIn() }
        findViewById<Button>(R.id.sign_in_change_gateway).setOnClickListener {
            startActivity(GatewaySetupActivity.intent(this, GatewayPrefs.store(this).readRaw()))
            finish()
        }
        renderAuthState()

        registerProxyRoutes()
        startShell()
        // One GitHub Releases check per launch, off the main thread and silent unless a newer
        // release exists (ticket 11). The banner, if any, is added over the shell root.
        UpdateNotice.watch(this)
    }

    /**
     * Ticket 5's REST proxy and ticket 7's callback route, installed once per process **before**
     * the server binds: [ShellRuntime] freezes its route table at start, so a route added later is
     * a programming error and the page would get the shell's 404 for every `/api` call.
     */
    private fun registerProxyRoutes() {
        if (proxyRegistered) return
        proxyRegistered = true
        runCatching {
            ShellRuntime.bootGlobals = BootGlobals(
                sessionScript = { basePath -> ShellAuth.credential().injectedScript(basePath) },
            )
            ShellRuntime.addRoutes(
                HttpProxy.forApp(
                    context = applicationContext,
                    assets = assets,
                    onVersionNotice = { notice -> Log.w(TAG, notice.message) },
                    credential = ShellAuth.credential(),
                ),
                WebSocketProxy.forApp(applicationContext),
                CallbackRoute { ShellAuth.signIn() },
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

    // --- sign-in ---------------------------------------------------------------------------------

    /**
     * Starts the gateway's own sign-in. The authorize URL opens in the **system browser**
     * (`Intent.ACTION_VIEW`), never a WebView: the reference implementation does the same, and an
     * embedded WebView may be refused by the identity provider (exploration `oauth.md` §8, item 3).
     * The gateway authenticates the user with whatever it is configured with — the password form
     * included — and returns to this app's own `/callback`.
     */
    private fun beginSignIn() {
        signInButton.isEnabled = false
        signInStatus.text = getString(R.string.auth_waiting)

        val started = ShellAuth.signIn().start(openBrowser = { url -> openInBrowser(url) })
        if (started is StartResult.Failed) {
            signInButton.isEnabled = true
            showFailure(started.reason)
        }
    }

    private fun openInBrowser(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (missing: ActivityNotFoundException) {
            Log.w(TAG, "No browser answered the sign-in intent", missing)
            signInButton.isEnabled = true
            signInStatus.text = getString(R.string.auth_browser_missing)
        }
    }

    private fun renderAuthState() {
        val signedIn = ShellAuth.signIn().isSignedIn
        signInPanel.visibility = if (signedIn) View.GONE else View.VISIBLE
        if (!signedIn) {
            signInButton.isEnabled = true
            signInStatus.text = getString(R.string.auth_signed_out)
        }
    }

    private fun renderOutcome(outcome: SignInOutcome) {
        when (outcome) {
            SignInOutcome.SignedIn -> {
                signInPanel.visibility = View.GONE
                signInStatus.text = ""
                signInButton.isEnabled = true
                // A fresh index carries the sessionStorage credential the SPA reads at boot.
                if (!reloadedSignedIn) {
                    reloadedSignedIn = true
                    webView.reload()
                }
            }
            is SignInOutcome.Failed -> {
                signInPanel.visibility = View.VISIBLE
                signInButton.isEnabled = true
                // A later sign-in must reload the page again, so a previous success does not
                // swallow this attempt's credential.
                reloadedSignedIn = false
                showFailure(outcome.reason)
            }
        }
    }

    private fun showFailure(reason: SignInFailure) {
        signInStatus.text = getString(
            when (reason) {
                SignInFailure.STATE_MISMATCH, SignInFailure.EXPIRED_STATE -> R.string.auth_state_mismatch
                SignInFailure.EXPIRED_CODE -> R.string.auth_expired_code
                SignInFailure.SESSION_EXPIRED -> R.string.auth_session_expired
                SignInFailure.GATEWAY_NOT_CONFIGURED -> R.string.auth_no_gateway
                SignInFailure.SHELL_NOT_RUNNING,
                SignInFailure.GATEWAY_UNREACHABLE,
                SignInFailure.BAD_RESPONSE,
                SignInFailure.GATEWAY_ERROR,
                -> R.string.auth_failed
            },
        )
    }

    override fun onResume() {
        super.onResume()
        // The browser had the foreground while the callback landed; catch up if the activity was
        // rebuilt in between and the outcome listener belongs to a newer instance.
        if (ShellAuth.signIn().isSignedIn) {
            signInPanel.visibility = View.GONE
            if (!reloadedSignedIn) {
                reloadedSignedIn = true
                webView.reload()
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
        ShellAuth.signIn().onOutcome = null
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
