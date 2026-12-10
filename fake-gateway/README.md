# fake-gateway

A fake Hermes gateway: the one testing seam of the v1 spec (issue #3). It is a Kotlin/JVM Ktor
server that runs **in-process on `127.0.0.1` at an ephemeral port** and answers the part of a stock
gateway that the webapp and the shell's proxies actually touch, with the real one's guards, TTLs and
one-use rules.

It exists so that later tickets test external behaviour — what a page or an app would see — instead
of mocking the shell's internals.

```
./gradlew :fake-gateway:test          # this module, no Android SDK
./gradlew test                        # everything, including :app's unit tests (needs the SDK)
```

## Starting it (tickets 5, 6, 7, 8)

```kotlin
val gateway = FakeGateway().also { it.start() }          // ephemeral loopback port
try {
    val shell = ShellServer(bundle, extraRoutes = listOf(restProxy(gateway.origin)))
    shell.start()
    // ... drive the shell at shell.url("/"), assert what the gateway recorded ...
    gateway.recorder.all      // method, path, Host, Origin, token, cookies
} finally {
    gateway.stop()
}
```

`FakeGateway` is stateless across instances and touches no disk. `start()` returns the port;
`origin` is `http://127.0.0.1:<port>` and is the authority a proxy must present as `Host` **and**
`Origin` on the upstream leg. `sessionToken` is the loopback credential a proxy attaches as
`X-Hermes-Session-Token`.

Clock injection — for TTL tests, never `Thread.sleep`:

```kotlin
var now = 1_700_000_000_000L
val gateway = FakeGateway(clock = { now })
now += 31_000      // the next socket ticket has now expired
```

Everything else a test needs is HTTP. `GatewayTestSupport.kt` in `src/test` has the JDK client, a
raw-socket HTTP client (the JDK refuses to send `Host`/`Origin`) and a raw WebSocket client.

## Endpoints

| Method + path | Behaviour |
|---|---|
| `GET /api/health` | public; `{ok, version, displayVersion, commit, auth_required}` (`status.py:157-168`) |
| `GET /api/status` | public; `version`, `commit`, `release_date`, `auth_required`, `auth_providers`, `auth_flows: ["cookie","native_pkce"]` (`status.py:624-690`) |
| `GET/POST /api/echo` | **not upstream**: echoes `{method, path, query, host, origin, session_token_present, body}` so a proxy test can see what arrived |
| `POST /api/webapp/socket-ticket` | authenticated; `{ticket, ttl_seconds:30}` or `{tickets:[{socket,ticket,ttl_seconds}], ttl_seconds}`; unknown socket → 400 (`webapp.py:342-388`) |
| `GET /api/ws` (upgrade) | needs `hermes-gateway-v1` + `hermes-gateway-ticket.<t>`; hello frame, then echo/stream both ways |
| `GET /login` | password form (`routes.py:273-280`) |
| `POST /auth/password-login` | JSON **or** form `{provider, username, password, next[, broker]}` → `{ok, next}` + `hermes_session_at/_rt/_provider` cookies; 401 / 404 / 400 (`routes.py:560-615`) |
| `GET /auth/native/authorize` | S256 + canonical loopback `redirect_uri` → 302 to the fake IdP (600 s pending entry) (`routes.py:381-431`) |
| `GET /auth/callback` | IdP return leg → 302 to the app's `redirect_uri?code&state` (one-time code, 120 s) (`routes.py:195-209`) |
| `POST /auth/native/token` | `{code, code_verifier}` → `{access_token, refresh_token, token_type, expires_at, provider, user_id}` (`routes.py:708-721`) |
| `POST /auth/native/refresh` | rotation; replay → 401 `session_expired` and the session is revoked (`routes.py:729-766`) |
| `GET/POST /fake-idp/authorize` | the fake identity provider standing in for the Portal round trip (not upstream: the Portal is not in this repo) |

Credentials accepted under `/api`: `X-Hermes-Session-Token: <sessionToken>`, legacy
`Authorization: Bearer <sessionToken>`, `Authorization: Bearer <access token>` and the
`hermes_session_at` cookie (`web_server.py:306-317`). Public allowlist is the upstream eight paths,
matched exactly (`dashboard_auth/public_paths.py:10-33`).

## Guards

* **Host** — `/api/*` with an authority that is not the bound host (port ignored, loopback aliases
  allowed) → `400 {"detail": "Invalid Host header…"}` (`web_server.py:395-413`). Malformed
  authorities fail closed.
* **Origin on the socket** — mismatched `Host` or `Origin` closes `4403`; an absent `Origin` or a
  non-http scheme is accepted; a loopback origin on another port is refused
  (`web_server_boundary.py:288-324`).
* **CORS** — only the listener's own loopback origin gets `Access-Control-Allow-Origin`; a preflight
  from any other port is `400` (`web_server.py:589-603`). Never `*`.
* **Socket ticket** — single use, 30 s, read only from the subprotocol pair; `?ticket=` is refused,
  and the credential protocol is never echoed back (`ws_tickets.py:20-21`,
  `web_server_boundary.py:182-203`).

## Where the fake deliberately differs

Every one of these is a place a test should not read as gateway behaviour:

1. **The identity provider is internal.** `/auth/native/authorize` redirects to `/fake-idp/authorize`
   instead of `portal.nousresearch.com`; the broker handle rides a query parameter because there is
   no cookie jar between the app and a fake. Upstream keeps it in its own PKCE cookie.
2. **`state` on the callback leg is the broker handle.** Upstream compares the query `state` with its
   PKCE cookie and carries the app's state in the pending store; the fake has no cookie, so the
   broker handle *is* that state. The app's `state` still comes back on the loopback redirect.
3. **Only the `gateway` socket is minted.** Upstream mints `host-terminal`, `speak-stream`,
   `transcribe-stream`, `relay` and `plugin` tickets too (`webapp.py:240-247`); a fake for the v1
   Webapp needs only `/api/ws`.
4. **No per-IP or global pending caps, no audit trail, no provider chooser, no rate limiting.**
   A missing provider is a 404, not a chooser (`routes.py:396-416`).
5. **The password endpoint accepts form-encoded bodies** so a plain `<form>` works; upstream's page
   posts JSON.
6. **Ticket 5's proxy owns the real forwarding.** The seam test installs a throwaway `ShellRoute`
   that forwards one path; that route is the slot the real handler drops into.
