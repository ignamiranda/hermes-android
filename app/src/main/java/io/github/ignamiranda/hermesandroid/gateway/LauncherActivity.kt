package io.github.ignamiranda.hermesandroid.gateway

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * The exported launcher: no UI, no layout, one decision.
 *
 * A saved home gateway starts [io.github.ignamiranda.hermesandroid.MainActivity]; anything else
 * starts [GatewaySetupActivity] before any Hermes UI exists. The decision itself is the pure
 * [startDestination] function so it is JVM-tested; this activity only turns it into intents.
 */
class LauncherActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val destination = startDestination(GatewayPrefs.store(this))
        val next = when (destination) {
            StartDestination.MAIN -> Intent(this, io.github.ignamiranda.hermesandroid.MainActivity::class.java)
            StartDestination.GATEWAY_SETUP -> GatewaySetupActivity.intent(this)
        }
        startActivity(next)
        finish()
    }
}
