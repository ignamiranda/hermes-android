package io.github.ignamiranda.hermesandroid.proxy

import okhttp3.Request

/**
 * The gateway credential the shell adds to an upstream request.
 *
 * The bundled webapp sends its credential as `X-Hermes-Session-Token` from sessionStorage
 * (`apps/desktop/src/lib/browser-transport.ts:18`, `:392-394`), which a gateway accepts only for
 * its *own process token* (`hermes_cli/web_server.py:306-317`). A sign-in the app performed through
 * the native broker yields a provider-minted bearer, and the gated middleware serves exactly that
 * on any non-public path: `bearer = _extract_bearer(request)` → `_serve_bearer(...)`, described in
 * its own comment as "the RFC 8252 native-app bearer path ... no cookie read or set"
 * (`dashboard_auth/middleware.py:342-344`; header form `request_utils.py:30-35`; verification
 * `middleware.py:183-206`).
 *
 * So the proxy translates: the page's header is dropped and the shell's bearer goes upstream.
 * [HttpProxy] calls this once per proxied request, on its I/O thread, immediately before the
 * request is sent; a null implementation leaves the page's headers exactly as they arrived.
 */
fun interface GatewayCredential {
    fun applyTo(builder: Request.Builder)
}
