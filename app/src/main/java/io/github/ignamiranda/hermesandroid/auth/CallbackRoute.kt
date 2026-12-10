package io.github.ignamiranda.hermesandroid.auth

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.response.respondText
import io.github.ignamiranda.hermesandroid.shell.ShellRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The app's own OAuth callback, served by the shell on its loopback origin.
 *
 * This is the `redirect_uri` the native broker flow hands the gateway
 * (`http://127.0.0.1:<shell port>/callback`, `native-oauth-login.ts:241-257`). The **system
 * browser** lands here after the gateway authenticates the user; the shell answers the browser
 * with a small self-contained page and hands the one-time `code` to [NativeSignIn].
 *
 * Only this sign-in's own `state` is accepted. A request with any other `state` — a stray probe,
 * another tab, a replayed callback — is a `400` and changes nothing; the pending entry it would
 * have needed is either absent or still waiting for the real browser. The route is registered as
 * a [ShellRoute], so it is installed before the SPA catch-all and `/callback` never falls through
 * to `index.html`.
 *
 * The exchange runs on [Dispatchers.IO] because [NativeSignIn.onCallback] performs the blocking
 * `POST /auth/native/token`; the browser waits for that answer, so the page it gets reflects the
 * real outcome ("signed in" or "could not complete") rather than a guess.
 */
class CallbackRoute(private val signIn: () -> NativeSignIn?) : ShellRoute {

    override fun install(routing: Routing) {
        routing.get(PATH) {
            val flow = signIn()
            if (flow == null) {
                call.respondPlain(HttpStatusCode.BadRequest, NO_FLOW)
                return@get
            }
            val params = call.request.queryParameters
            val result = withContext(Dispatchers.IO) {
                flow.onCallback(
                    code = params["code"],
                    state = params["state"],
                    error = params["error"],
                )
            }
            when (result) {
                is CallbackResult.Accepted -> {
                    val signedIn = result.outcome is SignInOutcome.SignedIn
                    call.response.header(HttpHeaders.CacheControl, NO_STORE)
                    call.response.header("Referrer-Policy", "no-referrer")
                    call.respondText(
                        if (signedIn) SIGNED_IN_PAGE else FAILED_PAGE,
                        ContentType.Text.Html.withCharset(Charsets.UTF_8),
                        HttpStatusCode.OK,
                    )
                }
                is CallbackResult.Rejected -> call.respondPlain(HttpStatusCode.BadRequest, NOT_OURS)
            }
        }
    }

    private suspend fun io.ktor.server.application.ApplicationCall.respondPlain(
        status: HttpStatusCode,
        body: String,
    ) {
        response.header(HttpHeaders.CacheControl, NO_STORE)
        respondText(body, ContentType.Text.Plain.withCharset(Charsets.UTF_8), status)
    }

    companion object {
        const val PATH: String = NativeSignIn.CALLBACK_PATH
        private const val NO_STORE = "no-store"

        private const val NO_FLOW =
            "The Hermes app is not in a sign-in state. Return to the app and start sign-in there."

        private const val NOT_OURS =
            "This is not a sign-in return this app asked for, so it was ignored. " +
                "Return to the Hermes app and start sign-in again."

        /**
         * Self-contained on purpose: the browser may be offline by the time it renders this, and
         * nothing here should load from anywhere. "Return to the app" is the whole instruction —
         * the app's own panel shows whether the session actually arrived.
         */
        private fun page(heading: String, body: String): String = """
            <!doctype html>
            <html lang="en">
              <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta name="referrer" content="no-referrer">
                <title>$heading — Hermes</title>
                <style>
                  body { background:#111; color:#e8e8e8; font:16px/1.5 system-ui,sans-serif;
                         margin:0; min-height:100vh; display:grid; place-items:center; padding:24px; }
                  main { max-width:28rem; text-align:center; }
                  h1 { font-size:1.4rem; margin:0 0 .75rem; }
                  p { color:#b0b0b0; margin:0; }
                </style>
              </head>
              <body><main><h1>$heading</h1><p>$body</p></main></body>
            </html>
        """.trimIndent()

        private val SIGNED_IN_PAGE: String =
            page("Signed in", "You can close this tab and return to the Hermes app.")

        private val FAILED_PAGE: String = page(
            "Sign-in could not be completed",
            "Return to the Hermes app and start sign-in again.",
        )
    }
}
