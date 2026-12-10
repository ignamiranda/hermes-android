# ADR 0004: Sign in through the gateway's native broker, not browser cookies

## Decision

The shell signs in with the gateway's own RFC 8252 native flow — the same one upstream's desktop app
uses — and hands the resulting token to the bundled webapp through the sessionStorage entry the
webapp already reads. The shell holds tokens in memory for the session only; nothing is persisted.

Flow: the shell generates a PKCE verifier + S256 challenge and its own `state`, opens
`{gateway}/auth/native/authorize?...&redirect_uri=http://127.0.0.1:<shellPort>/callback` in the
**system browser**, receives the gateway's one-time code on its own loopback route, redeems it at
`POST /auth/native/token`, and refreshes via `POST /auth/native/refresh` (rotation honoured).
`/auth/native/*` reaches the gateway through the same proxy as everything else.

## Why not the browser cookie flow

Three independent reasons, each sufficient:

- A loopback Webapp refuses browser cookie sign-in with `403` by design (`dashboard_auth/routes.py`,
  "opens through a private launch link, not browser login cookies").
- Cookies are scoped by host, not port, so a cookie set by the gateway cannot be made to land on
  the shell's `127.0.0.1:<ephemeral port>` origin — and the webapp is served from that origin.
- The cookie flow's `redirect_uri` is always on the gateway's own origin. Completing it would need
  either a Portal allowlist change (unknown, server-side) or the browser to leave the proxy origin,
  which then cannot deliver a session back to it.

The native flow avoids all three: the gateway is the OAuth client, so the Portal never sees the
phone's loopback address and no Nous Research client ID is reused.

## Why the token goes to sessionStorage, not a boot global

The bundled webapp reads its credential as the sessionStorage entry
`hermes.webapp.session.v1:${JSON.stringify([location.origin, basePath])}` and sends it as
`X-Hermes-Session-Token` (`apps/desktop/src/lib/browser-transport.ts`,
`browser-launch-session.ts`). `__HERMES_SESSION_TOKEN__` is not read by the webapp build at all, and
the webapp surface withholds it server-side. The shell injects the sessionStorage write into the
head of the document it serves — which is the shell configuring its own served copy, not a Hermes
source change. On the gateway leg the proxy drops that header and sends `Authorization: Bearer`,
because that is the credential a gated gateway accepts from a native app.

## The "stores no credentials" reading

The spec says the shell stores no credentials. Read literally as "no credential reaches the app",
the native flow could not exist. Read as "the shell persists no credentials, holds no credential
store, and keeps sign-in the gateway's business", it does: tokens live in a process-scoped object,
a restart signs in again, and the only persisted key remains the gateway URL. The webapp's own
sessionStorage entry dies with the WebView session, exactly as it does with an upstream launch link.

## Consequences

- A restart requires signing in again. Accepted for v1; the alternative is a credential store.
- Signing in leaves the app (system browser). Upstream's desktop does the same.
- What code cannot settle — whether a real provider authenticates a user through this path on a
  real stock gateway — is the manual v1 gate on the reference device, not an assumption.
