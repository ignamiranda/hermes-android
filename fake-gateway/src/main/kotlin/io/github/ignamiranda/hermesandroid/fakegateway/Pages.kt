package io.github.ignamiranda.hermesandroid.fakegateway

/**
 * The two HTML pages the fake serves, so the password flow and the native broker flow can be driven
 * by a browser or a WebView end to end.
 *
 * Upstream's `/login` is a server-rendered page with a password form and OAuth buttons
 * (`dashboard_auth/login_page.py:482-532`), and a loopback Webapp refuses the cookie flow but allows
 * the native broker (`routes.py:79-90`). Neither page is a pixel copy; only the form fields the
 * endpoints read are fixed.
 */
internal object Pages {

    fun login(providers: List<FakeGateway.Provider>, next: String, broker: String?): String {
        val passwordProvider = providers.firstOrNull { it.supportsPassword }
        val nativeProviders = providers.filter { !it.supportsPassword }.joinToString(", ") { it.name }
        val brokerField = broker?.let { """<input type="hidden" name="broker" value="${escape(it)}">""" }.orEmpty()
        val nextField = """<input type="hidden" name="next" value="${escape(next)}">"""
        val providerField = passwordProvider
            ?.let { """<input type="hidden" name="provider" value="${escape(it.name)}">""" }
            .orEmpty()
        return page(
            title = "Sign in — Hermes (fake gateway)",
            body = """
                <h1>Sign in</h1>
                <p class="note">Fake Hermes gateway: this page exists so a test can complete a password sign-in.</p>
                <form method="post" action="/auth/password-login">
                  $providerField$nextField$brokerField
                  <label>Username <input name="username" autocomplete="username"></label>
                  <label>Password <input name="password" type="password" autocomplete="current-password"></label>
                  <button type="submit">Sign in</button>
                </form>
                <p class="note">Native broker sign-in starts at <code>/auth/native/authorize</code>
                and needs the app's own PKCE challenge. Providers: $nativeProviders.</p>
            """.trimIndent(),
        )
    }

    /** The fake identity provider's consent form for a pending native authorization. */
    fun idp(brokerState: String): String = page(
        title = "Fake identity provider",
        body = """
            <h1>Fake identity provider</h1>
            <p class="note">Approving this form stands in for the Nous Portal round trip.</p>
            <form method="post" action="/fake-idp/authorize">
              <input type="hidden" name="state" value="${escape(brokerState)}">
              <label>Email <input name="username" autocomplete="username"></label>
              <label>Password <input name="password" type="password" autocomplete="current-password"></label>
              <button type="submit">Authorize</button>
            </form>
        """.trimIndent(),
    )

    fun error(title: String, message: String): String = page(
        title = "$title — Hermes (fake gateway)",
        body = "<h1>${escape(title)}</h1><p>${escape(message)}</p>",
    )

    private fun page(title: String, body: String): String = """
        <!doctype html>
        <html lang="en">
          <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>${escape(title)}</title>
            <style>
              body { font: 16px/1.5 system-ui, sans-serif; margin: 2rem auto; max-width: 28rem; padding: 0 1rem; }
              form { display: grid; gap: .75rem; margin: 1.5rem 0; }
              label { display: grid; gap: .25rem; }
              input, button { font: inherit; padding: .5rem; }
              .note { color: #555; font-size: .875rem; }
            </style>
          </head>
          <body>
        $body
          </body>
        </html>
    """.trimIndent()

    private fun escape(value: String): String = value
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")
}
