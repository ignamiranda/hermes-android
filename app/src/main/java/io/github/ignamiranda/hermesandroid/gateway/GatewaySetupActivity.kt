package io.github.ignamiranda.hermesandroid.gateway

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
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
 * The shell's own first-launch screen: one field for the home gateway URL and one Save button.
 *
 * Save validates locally ([GatewayUrl.parse]), then — after the unencrypted-traffic warning for a
 * plain-HTTP gateway — probes `{url}/api/health` once and only persists the URL when the gateway
 * answers. A gateway that does not answer keeps its candidate URL out of storage and hands the
 * user to [UnreachableActivity], which offers Retry and Change gateway. Nothing is ever retried
 * automatically.
 */
class GatewaySetupActivity : Activity() {

    private lateinit var urlField: EditText
    private lateinit var errorView: TextView
    private lateinit var statusView: TextView
    private lateinit var saveButton: Button

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val probe by lazy { GatewayProbe() }
    private var probeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_gateway_setup)

        urlField = findViewById(R.id.gateway_url)
        errorView = findViewById(R.id.gateway_error)
        statusView = findViewById(R.id.gateway_status)
        saveButton = findViewById(R.id.gateway_save)

        initialUrl()?.let { urlField.setText(it) }
        urlField.setOnEditorActionListener { _, _, _ ->
            save()
            true
        }
        saveButton.setOnClickListener { save() }
    }

    /** The URL to start from: an explicit prefill (Change gateway) or the saved one. */
    private fun initialUrl(): String? =
        intent.getStringExtra(EXTRA_PREFILL_URL) ?: GatewayPrefs.store(this).readRaw()

    private fun save() {
        val parsed = GatewayUrl.parse(urlField.text.toString())
        when (parsed) {
            is GatewayUrlResult.Invalid -> showError(parsed.rejection.message)
            is GatewayUrlResult.Valid -> {
                val gateway = parsed.url
                if (gateway.isPlainHttp) confirmPlainHttp(gateway) else probe(gateway)
            }
        }
    }

    private fun confirmPlainHttp(gateway: GatewayUrl) {
        AlertDialog.Builder(this)
            .setTitle(R.string.gateway_plain_http_title)
            .setMessage(R.string.gateway_plain_http_message)
            .setNegativeButton(R.string.gateway_plain_http_cancel, null)
            .setPositiveButton(R.string.gateway_plain_http_continue) { _, _ -> probe(gateway) }
            .show()
    }

    private fun probe(gateway: GatewayUrl) {
        if (probeJob?.isActive == true) return
        errorView.visibility = View.GONE
        statusView.text = getString(R.string.gateway_checking)
        statusView.visibility = View.VISIBLE
        saveButton.isEnabled = false
        urlField.isEnabled = false

        probeJob = scope.launch {
            val result = try {
                probe.probe(gateway)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (unexpected: Throwable) {
                // Never strand the screen on a surprise: report it as a plain network failure.
                ProbeResult.unreachable(ProbeFailure.NETWORK)
            }
            if (result.reachable) {
                GatewayPrefs.store(this@GatewaySetupActivity).save(gateway)
                startActivity(Intent(this@GatewaySetupActivity, MainActivity::class.java))
                finish()
            } else {
                startActivity(UnreachableActivity.intent(this@GatewaySetupActivity, gateway, result))
                finish()
            }
        }
    }

    private fun showError(message: String) {
        statusView.visibility = View.GONE
        errorView.text = message
        errorView.visibility = View.VISIBLE
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PREFILL_URL = "io.github.ignamiranda.hermesandroid.gateway.PREFILL_URL"

        fun intent(context: Context, prefillUrl: String? = null): Intent =
            Intent(context, GatewaySetupActivity::class.java).apply {
                if (prefillUrl != null) putExtra(EXTRA_PREFILL_URL, prefillUrl)
            }
    }
}
