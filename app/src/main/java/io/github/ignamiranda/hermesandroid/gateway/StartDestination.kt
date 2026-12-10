package io.github.ignamiranda.hermesandroid.gateway

/** Where the launcher sends the user on a cold start. */
enum class StartDestination {
    /** A saved gateway exists: start the shell UI. */
    MAIN,

    /** Nothing usable is saved: collect the home gateway first. */
    GATEWAY_SETUP,
}

/**
 * The launcher's whole decision, kept out of the activity so it is JVM-testable: exactly one saved
 * gateway means MainActivity, anything else means the setup screen.
 */
fun startDestination(store: GatewayStore): StartDestination =
    if (store.hasGateway()) StartDestination.MAIN else StartDestination.GATEWAY_SETUP
