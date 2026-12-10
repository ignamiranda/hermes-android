package io.github.ignamiranda.hermesandroid.auth

import io.github.ignamiranda.hermesandroid.proxy.GatewayCredential
import okhttp3.Request

/**
 * How the shell's in-memory session reaches the bundled webapp, and the only place the token
 * leaves the shell.
 *
 * **The mechanism, verified in upstream** (`apps/desktop/src/lib/browser-transport.ts:246-263`
 * and `apps/desktop/src/lib/browser-launch-session.ts:12-25`):
 *
 * ```ts
 * const privateSession = !win.__HERMES_AUTH_REQUIRED__ && win.__HERMES_UI_SURFACE__ === 'webapp'
 * const token = privateSession ? readWebappSession(basePath) : ''
 * // readWebappSession:
 * return sessionStorage.getItem(`hermes.webapp.session.v1:${JSON.stringify([location.origin, basePath])}`) || ''
 * // ...and the fetch sets: headers.set('X-Hermes-Session-Token', token)
 * ```
 *
 * So the credential is a **sessionStorage entry**, not a boot global: the key is the literal
 * prefix `hermes.webapp.session.v1:` followed by `JSON.stringify([location.origin, basePath])`,
 * and the value is the raw token string. `__HERMES_SESSION_TOKEN__` is deliberately withheld on
 * the Webapp surface (`web_server_dashboard.py:228-230`; the legend at `browser-transport.ts:255`
 * says the bundle does not read it). The gateway normally fills that entry from `/webapp/launch`
 * → `/webapp/window-session` (`hermes_cli/web_routers/webapp.py:427-453`); the shell owns the HTML
 * it serves, so it writes the same entry itself.
 *
 * The write must happen **before the bundle's module script runs**, which is why it is spliced
 * into the same `<script>` the shell already injects before `</head>` (see [BootGlobals.sessionScript]).
 * Without it the SPA behaves exactly like a browser visitor with no launch link: every fetch
 * throws `webappSignInRequired()` before it is sent (`browser-transport.ts:379-381`), which is the
 * "Sign in to Hermes — Run hermes webapp on this computer" card.
 *
 * `location.origin` is evaluated in the page at runtime, so the key always matches what the SPA
 * computes for the port the shell actually bound; a key built from a guessed port would silently
 * read back as empty.
 */
class SessionCredential(private val signIn: NativeSignIn) : GatewayCredential {

    /**
     * The sessionStorage write for the served index, evaluated per request so a sign-in that
     * happens after the server started still ships. Empty while signed out — the page then shows
     * the native panel's sign-in state instead of a stale credential.
     */
    fun injectedScript(basePath: String = ""): String {
        val token = signIn.accessTokenInMemory() ?: return ""
        return "try{sessionStorage.setItem(" + storageKeyExpression(basePath) + "," +
            jsString(token) + ")}catch(e){}"
    }

    /**
     * The upstream credential: the page's `X-Hermes-Session-Token` is removed (the gateway would
     * compare it against its process token and refuse), and the shell's bearer — refreshed first
     * if it is about to expire — becomes `Authorization: Bearer`. With no session, nothing is
     * added: the gateway answers `401` and the page shows its sign-in state, which is the truth.
     */
    override fun applyTo(builder: Request.Builder) {
        builder.removeHeader(SESSION_HEADER)
        val token = signIn.currentAccessToken() ?: return
        builder.header(AUTHORIZATION, "Bearer $token")
    }

    companion object {
        /** `browser-transport.ts:18`. */
        const val SESSION_HEADER: String = "X-Hermes-Session-Token"

        const val AUTHORIZATION: String = "Authorization"

        /** `browser-launch-session.ts:17` — the literal, including the trailing colon. */
        const val STORAGE_KEY_PREFIX: String = "hermes.webapp.session.v1:"

        /**
         * `'hermes.webapp.session.v1:'+JSON.stringify([location.origin,"<basePath>"])` — the key
         * expression the bundle itself evaluates. basePath is embedded as a JSON string literal
         * because the SPA compares it to `__HERMES_BASE_PATH__`, which the shell also serves.
         */
        fun storageKeyExpression(basePath: String = ""): String =
            "'" + STORAGE_KEY_PREFIX + "'+JSON.stringify([location.origin," + jsString(basePath) + "])"

        /** A JavaScript string literal that cannot close the `<script>` it lives in. */
        internal fun jsString(value: String): String = JsLiteral.string(value)
    }
}
