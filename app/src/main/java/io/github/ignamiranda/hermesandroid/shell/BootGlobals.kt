package io.github.ignamiranda.hermesandroid.shell

/**
 * The `__HERMES_*` boot globals the upstream server injects into the index document it serves.
 *
 * Authoritative source (read 2026-12-09): `hermes_cli/web_server_dashboard.py`, `_serve_index`
 * (the `bootstrap_script` built around lines 242-260 and spliced in before `</head>`), plus the
 * values the gateway's browser-hosted Webapp mount sets in `gateway/run_api.py` (`ui_surface =
 * "webapp"`, `withhold_session_token = True`).
 *
 * The shell is not the dashboard: it serves the same `dist-webapp` bundle the gateway serves to
 * browsers, so it mirrors the *webapp* values, never the dashboard's. In particular the session
 * token is withheld (`null`) — the gateway's webapp surface deliberately never publishes it,
 * and the SPA picks its credential up through the launch/ticket path instead. Tickets 5-8 own
 * the gateway and auth legs and may widen this later.
 *
 * Names and value shapes are upstream's, verbatim:
 *   window.__HERMES_SESSION_TOKEN__          (omitted while withheld)
 *   window.__HERMES_DASHBOARD_EMBEDDED_CHAT__ = <bool>
 *   window.__HERMES_BASE_PATH__               = <string>
 *   window.__HERMES_AUTH_REQUIRED__           = <bool>
 *   window.__HERMES_INITIAL_PROFILE__         = <string>
 *   window.__HERMES_UI_SURFACE__              = <string>   (only when the host names one)
 *   window.__HERMES_DASHBOARD_PROFILE__       = <string>
 */
data class BootGlobals(
    val sessionToken: String? = null,
    val embeddedChat: Boolean = false,
    val basePath: String = "",
    val authRequired: Boolean = false,
    val initialProfile: String = "",
    val uiSurface: String? = "webapp",
    val dashboardProfile: String = "",
    /**
     * Late, page-scoped script evaluated per served index (ticket 7): the sessionStorage write
     * that hands the signed-in token to the SPA. A function, not a value, because the token is
     * minted after the server starts and a sign-in that lands later must still reach the page.
     * Receives [basePath] so the storage key the script writes cannot drift from the
     * `__HERMES_BASE_PATH__` this same document declares.
     */
    val sessionScript: (basePath: String) -> String = { "" },
) {

    /** The `<script>` element upstream splices in immediately before `</head>`. */
    fun bootstrapScript(): String = buildString {
        append("<script>")
        sessionToken?.let { append("window.__HERMES_SESSION_TOKEN__=").append(jsonString(it)).append(';') }
        append("window.__HERMES_DASHBOARD_EMBEDDED_CHAT__=").append(embeddedChat).append(';')
        append("window.__HERMES_BASE_PATH__=").append(jsonString(basePath)).append(';')
        append("window.__HERMES_AUTH_REQUIRED__=").append(authRequired).append(';')
        append("window.__HERMES_INITIAL_PROFILE__=").append(jsonString(initialProfile)).append(';')
        uiSurface?.let { append("window.__HERMES_UI_SURFACE__=").append(jsonString(it)).append(';') }
        append("window.__HERMES_DASHBOARD_PROFILE__=").append(jsonString(dashboardProfile)).append(';')
        // Before the module entry that follows the head: the SPA reads the session at boot.
        append(sessionScript(basePath))
        append("</script>")
    }

    private fun jsonString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '<' -> append("\\u003c") // no `</script>` break-out from a hostile value
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
