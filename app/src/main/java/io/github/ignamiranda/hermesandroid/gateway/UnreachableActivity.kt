package io.github.ignamiranda.hermesandroid.gateway

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import io.github.ignamiranda.hermesandroid.MainActivity
import io.github.ignamiranda.hermesandroid.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The native "can't reach your gateway" screen. Never a WebView error page: the shell UI is not
 * started until the gateway answers, so there is nothing to fail inside the WebView.
 *
 * Retry probes the same URL exactly once per tap — no timer, no loop, no backoff. On success the
 * URL is saved and [MainActivity] starts; Change gateway returns to setup with the URL prefilled.
 */
class UnreachableActivity : Activity() {

    private lateinit var gatewayView: TextView
    private lateinit var reasonView: TextView
    private lateinit var retryButton: Button
    private lateinit var changeButton: Button

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val probe by lazy { GatewayProbe() }
    private var retryJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_unreachable)

        gatewayView = findViewById(R.id.unreachable_gateway)
        reasonView = findViewById(R.id.unreachable_reason)
        retryButton = findViewById(R.id.unreachable_retry)
        changeButton = findViewById(R.id.unreachable_change)

        val gateway = (GatewayUrl.parse(intent.getStringExtra(EXTRA_URL).orEmpty()) as? GatewayUrlResult.Valid)?.url
        if (gateway == null) {
            // No usable candidate (a stale intent): setup is the only honest place to land.
            startActivity(GatewaySetupActivity.intent(this))
            finish()
            return
        }

        gatewayView.text = gateway.baseUrl
        reasonView.text = intent.getStringExtra(EXTRA_REASON) ?: getString(R.string.unreachable_default_reason)
        retryButton.setOnClickListener { retry(gateway) }
        changeButton.setOnClickListener {
            startActivity(GatewaySetupActivity.intent(this, gateway.baseUrl))
            finish()
        }
    }

    private fun retry(gateway: GatewayUrl) {
        if (retryJob?.isActive == true) return
        retryButton.isEnabled = false
        changeButton.isEnabled = false
        reasonView.text = getString(R.string.unreachable_retrying)

        retryJob = scope.launch {
            val result = try {
                probe.probe(gateway)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unexpected: Throwable) {
                ProbeResult.unreachable(ProbeFailure.NETWORK)
            }
            if (result.reachable) {
                GatewayPrefs.store(this@UnreachableActivity).save(gateway)
                startActivity(Intent(this@UnreachableActivity, MainActivity::class.java))
                finish()
            } else {
                reasonView.text = result.failureMessage ?: getString(R.string.unreachable_default_reason)
                retryButton.isEnabled = true
                changeButton.isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "io.github.ignamiranda.hermesandroid.gateway.UNREACHABLE_URL"
        const val EXTRA_REASON = "io.github.ignamiranda.hermesandroid.gateway.UNREACHABLE_REASON"

        fun intent(context: Context, gateway: GatewayUrl, result: ProbeResult): Intent =
            Intent(context, UnreachableActivity::class.java)
                .putExtra(EXTRA_URL, gateway.baseUrl)
                .putExtra(EXTRA_REASON, result.failureMessage)
    }
}
