package io.github.ignamiranda.hermesandroid.fakegateway

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.request.contentType
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.net.URI

/**
 * Every endpoint the fake gateway answers, with the upstream line each shape comes from.
 *
 * HTTP guards run before routing, in [installFakeGateway], and are the only place a request can be
 * refused without a route having matched — exactly as a stock gateway's middleware works.
 */
internal fun Application.installFakeGateway(gateway: FakeGateway) {
    install(WebSockets) {
        maxFrameSize = 1L shl 20
    }

    // Setup is the first phase, so these guards see every call before the router resolves a route.
    intercept(ApplicationCallPipeline.Setup) { call.applyGatewayGuards(gateway) }

    routing {
        // --- auth pages and the native (RFC 8252) broker -----------------------------------
        get("/login") { call.serveLogin(gateway) }
        post("/auth/password-login") { call.servePasswordLogin(gateway) }
        get("/auth/native/authorize") { call.serveNativeAuthorize(gateway) }
        get("/auth/callback") { call.serveAuthCallback(gateway) }
        post("/auth/native/token") { call.serveNativeToken(gateway) }
        post("/auth/native/refresh") { call.serveNativeRefresh(gateway) }

        // The fake identity provider standing in for the Portal round trip.
        get("/fake-idp/authorize") { call.serveIdpPage(gateway) }
        post("/fake-idp/authorize") { call.serveIdpSubmit(gateway) }

        // --- /api ---------------------------------------------------------------------------
        route("/api") {
            get("/health") { call.serveHealth(gateway) }
            get("/status") { call.serveStatus(gateway) }
            // Not upstream: the fake's own probe, so a proxy test can see what actually arrived.
            get("/echo") { call.serveEcho() }
            post("/echo") { call.serveEcho() }
            post("/webapp/socket-ticket") { call.serveSocketTicket(gateway) }
        }

        // --- /api/ws ------------------------------------------------------------------------
        // The protocol selector makes this route match only a handshake that offers
        // `hermes-gateway-v1`, and Ktor then echoes exactly that one protocol back — never the
        // ticket protocol (`web_server_boundary.py:188-198`, `web_server_chat.py:415-420`).
        webSocket("/api/ws", FakeGateway.WS_PROTOCOL) { serveGatewaySocket(gateway) }
    }
}

// --- guards -----------------------------------------------------------------------------------

/**
 * Host, CORS and credential enforcement for every path under `/api`.
 *
 * Order is upstream's: Host first (`web_server.py:395-413`), then CORS
 * (`web_server.py:589-603`), then the credential check against the public allowlist
 * (`web_server.py:470-490`, `dashboard_auth/public_paths.py:10-33`).
 *
 * `/api/ws` is skipped here on purpose: HTTP middleware never runs for an upgrade, and the socket
 * route refuses with a close code (`4403`), not a `400` (`web_server_chat.py:470-474`).
 */
private suspend fun ApplicationCall.applyGatewayGuards(gateway: FakeGateway) {
    val path = request.path()
    val origin = request.headers["Origin"]

    gateway.recorder.record(
        method = request.httpMethod.value,
        path = path,
        query = request.queryString().ifEmpty { null },
        host = request.headers[HttpHeaders.Host],
        origin = origin,
        sessionToken = request.headers[FakeGateway.SESSION_TOKEN_HEADER],
        authorization = request.headers[HttpHeaders.Authorization],
        cookieHeader = request.headers[HttpHeaders.Cookie],
        atMillis = gateway.now(),
    )

    if (path == "/api/ws" || path.startsWith("/api/ws/")) return

    val underApi = path == "/api" || path.startsWith("/api/")

    if (underApi) {
        val hostHeader = request.headers[HttpHeaders.Host].orEmpty()
        if (!GatewayGuards.isAcceptedHost(hostHeader, gateway.host)) {
            respondJson(
                HttpStatusCode.BadRequest,
                Json.obj("detail" to GatewayGuards.hostRejectionDetail(hostHeader, gateway.host)),
            )
            return
        }
    }

    if (origin != null) {
        val trusted = GatewayGuards.isTrustedLocalOrigin(origin, gateway.port)
        val preflight = request.httpMethod == HttpMethod.Options &&
            request.headers["Access-Control-Request-Method"] != null
        if (preflight) {
            if (!trusted) {
                respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to "Disallowed CORS origin"))
                return
            }
            response.header(HttpHeaders.AccessControlAllowOrigin, origin)
            response.header(HttpHeaders.Vary, "Origin")
            response.header(HttpHeaders.AccessControlAllowMethods, "*")
            response.header(HttpHeaders.AccessControlAllowHeaders, "*")
            respondText("", status = HttpStatusCode.OK)
            return
        }
        if (trusted) {
            response.header(HttpHeaders.AccessControlAllowOrigin, origin)
            response.header(HttpHeaders.Vary, "Origin")
        }
    }

    if (underApi && path !in FakeGateway.PUBLIC_API_PATHS && !isAuthenticated(gateway)) {
        respondJson(HttpStatusCode.Unauthorized, Json.obj("detail" to "Authentication required"))
    }
}

/**
 * The two credential shapes of a loopback gateway: the process token as `X-Hermes-Session-Token`
 * (or legacy `Authorization: Bearer`), and — gated mode — the `hermes_session_at` cookie holding a
 * bearer this gateway issued (`web_server.py:306-317`; `dashboard_auth/cookies.py:36-42`).
 */
private fun ApplicationCall.isAuthenticated(gateway: FakeGateway): Boolean {
    val headerToken = request.headers[FakeGateway.SESSION_TOKEN_HEADER]
    if (headerToken != null && GatewayCredentials.constantTimeEquals(headerToken, gateway.sessionToken)) {
        return true
    }
    val bearer = request.headers[HttpHeaders.Authorization]
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substring("Bearer ".length)
        ?.trim()
    if (!bearer.isNullOrEmpty()) {
        if (GatewayCredentials.constantTimeEquals(bearer, gateway.sessionToken)) return true
        if (gateway.credentials.accessTokenValid(bearer)) return true
    }
    val sessionCookie = parseCookieHeader(request.headers[HttpHeaders.Cookie])[SESSION_COOKIE_AT]
    return sessionCookie != null && gateway.credentials.accessTokenValid(sessionCookie)
}

// --- WebSocket --------------------------------------------------------------------------------

/**
 * `/api/ws`: Host and Origin first (`4403`), then the one-use ticket from the subprotocol pair
 * (`4401`), then frames both ways. `web_server_chat.py:204-364`, `:448-481`;
 * `dashboard_auth/ws_tickets.py:20-21`.
 */
private suspend fun io.ktor.server.websocket.DefaultWebSocketServerSession.serveGatewaySocket(gateway: FakeGateway) {
    val headers = call.request.headers
    val rejection = GatewayGuards.wsHostOriginReason(
        hostHeader = headers[HttpHeaders.Host],
        originHeader = headers["Origin"],
        boundHost = gateway.host,
        boundPort = gateway.port,
    )
    if (rejection != null) {
        close(CloseReason(CLOSE_HOST_OR_ORIGIN, rejection))
        return
    }

    val ticket = subprotocolTicket(headers[HttpHeaders.SecWebSocketProtocol])
    if (ticket == null || !gateway.credentials.consumeTicket(ticket)) {
        close(CloseReason(CLOSE_BAD_CREDENTIAL, "ticket_invalid"))
        return
    }

    send(Frame.Text(Json.obj("type" to "hello", "protocol" to FakeGateway.WS_PROTOCOL)))

    var seq = 0
    for (frame in incoming) {
        // Binary payloads are opaque to a gateway: echo them unchanged so a proxy test can compare
        // the bytes that crossed it without parsing anything.
        if (frame is Frame.Binary) {
            send(Frame.Binary(true, frame.readBytes()))
            continue
        }
        if (frame !is Frame.Text) continue
        val text = frame.readText()
        seq++
        val message = Json.parseObject(text)
        if (message != null && Json.string(message, "type") == "stream") {
            val count = (Json.int(message, "count") ?: 1).coerceIn(1, 100)
            val payload = Json.string(message, "payload").orEmpty()
            repeat(count) { index ->
                send(Frame.Text(Json.obj("type" to "stream", "seq" to index, "payload" to payload)))
            }
        } else {
            send(Frame.Text(Json.obj("type" to "echo", "seq" to seq, "data" to text)))
        }
    }
}

/**
 * The ticket from an unambiguous `Sec-WebSocket-Protocol` set: exactly one
 * `hermes-gateway-ticket.<ticket>` **and** the base protocol present. Anything else is
 * `ticket_invalid` (`web_server_boundary.py:188-198`).
 */
private fun subprotocolTicket(header: String?): String? {
    val protocols = header.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val ticketProtocols = protocols.filter { it.startsWith(FakeGateway.WS_TICKET_PROTOCOL_PREFIX) }
    if (ticketProtocols.size != 1) return null
    if (protocols.none { it == FakeGateway.WS_PROTOCOL }) return null
    return ticketProtocols.first().removePrefix(FakeGateway.WS_TICKET_PROTOCOL_PREFIX).ifEmpty { null }
}

// --- /api endpoints ---------------------------------------------------------------------------

/** `GET /api/health` — `{ok, version, displayVersion, commit, auth_required}` (`status.py:157-168`). */
private suspend fun ApplicationCall.serveHealth(gateway: FakeGateway) {
    respondJson(
        body = Json.obj(
            "ok" to true,
            "version" to gateway.version,
            "displayVersion" to gateway.version,
            "commit" to gateway.commit,
            "auth_required" to false,
        ),
    )
}

/** `GET /api/status` — the gate shape plus version (`status.py:624-690`, `:439-467`). */
private suspend fun ApplicationCall.serveStatus(gateway: FakeGateway) {
    respondJson(
        body = Json.obj(
            "version" to gateway.version,
            "commit" to gateway.commit,
            "release_date" to "2026-12-09",
            "gateway_running" to true,
            "gateway_state" to "running",
            "overall" to "ok",
            "auth_required" to false,
            "auth_providers" to gateway.providers.map { it.toJson() },
            "auth_flows" to listOf("cookie", "native_pkce"),
        ),
    )
}

/** The fake's own probe: what the gateway actually received, after any Host/Origin rewriting. */
private suspend fun ApplicationCall.serveEcho() {
    val body = if (request.httpMethod == HttpMethod.Post) receiveText() else ""
    respondJson(
        body = Json.obj(
            "method" to request.httpMethod.value,
            "path" to request.path(),
            "query" to request.queryString().ifEmpty { null },
            "host" to request.headers[HttpHeaders.Host],
            "origin" to request.headers["Origin"],
            "session_token_present" to (request.headers[FakeGateway.SESSION_TOKEN_HEADER] != null),
            "body" to body,
        ),
    )
}

/**
 * `POST /api/webapp/socket-ticket` — one-use ticket for the next `/api/ws` dial
 * (`webapp.py:342-388`, `dashboard_auth/ws_tickets.py:20-21`).
 *
 * Three shapes, as upstream: body-less single (`?socket=gateway`) →
 * `{ticket, ttl_seconds}`; `{socket, count}` or `{sockets: [...]}` →
 * `{tickets: [{socket, ticket, ttl_seconds}], ttl_seconds}`.
 */
private suspend fun ApplicationCall.serveSocketTicket(gateway: FakeGateway) {
    val raw = receiveText()
    val body = if (raw.isBlank()) {
        emptyMap()
    } else {
        Json.parseObject(raw) ?: return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "Invalid JSON body"),
        )
    }

    val batchNames = (body["sockets"] as? List<*>)?.map { it?.toString().orEmpty() }
    val requestedNames: List<String> = when {
        batchNames != null -> batchNames
        else -> {
            val name = Json.string(body, "socket") ?: request.queryParameters["socket"]
                ?: FakeGateway.GATEWAY_SOCKET
            val count = Json.int(body, "count") ?: 1
            if (count < 1) {
                return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to "count must be positive"))
            }
            List(count) { name }
        }
    }
    if (requestedNames.any { it != FakeGateway.GATEWAY_SOCKET }) {
        return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to "Unknown socket"))
    }

    if (batchNames == null && requestedNames.size == 1) {
        respondJson(
            body = Json.obj(
                "ticket" to gateway.credentials.mintTicket(),
                "ttl_seconds" to FakeGateway.TICKET_TTL_SECONDS,
            ),
        )
        return
    }
    respondJson(
        body = Json.obj(
            "tickets" to requestedNames.map {
                mapOf(
                    "socket" to it,
                    "ticket" to gateway.credentials.mintTicket(),
                    "ttl_seconds" to FakeGateway.TICKET_TTL_SECONDS,
                )
            },
            "ttl_seconds" to FakeGateway.TICKET_TTL_SECONDS,
        ),
    )
}

// --- auth endpoints ---------------------------------------------------------------------------

/** `GET /login` — the sign-in page (`routes.py:273-280`, `login_page.py:482-532`). */
private suspend fun ApplicationCall.serveLogin(gateway: FakeGateway) {
    respondHtml(
        Pages.login(
            providers = gateway.providers,
            next = request.queryParameters["next"].orEmpty().ifEmpty { "/" },
            broker = request.queryParameters["broker"],
        ),
    )
}

/**
 * `POST /auth/password-login` — `{provider, username, password, next}` → `{ok, next}` plus the
 * session cookies; `401` bad credentials, `404` unknown provider (`routes.py:560-615`).
 *
 * The form-encoded shape is the fake's concession to a plain HTML `<form>`: upstream's page posts
 * JSON, and both land on this same handler here.
 */
private suspend fun ApplicationCall.servePasswordLogin(gateway: FakeGateway) {
    val form = readSubmittedForm() ?: return respondJson(
        HttpStatusCode.BadRequest,
        Json.obj("detail" to "Invalid request body"),
    )
    val providerName = form["provider"].orEmpty()
    val provider = gateway.providers.firstOrNull { it.name == providerName }
        ?: return respondJson(
            HttpStatusCode.NotFound,
            Json.obj("detail" to "Unknown provider: '$providerName'"),
        )
    if (!provider.supportsPassword) {
        return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "Provider does not support password login: '${provider.name}'"),
        )
    }
    val username = form["username"].orEmpty()
    val expected = gateway.users[username]
    val password = form["password"].orEmpty()
    if (expected == null || !GatewayCredentials.constantTimeEquals(expected, password)) {
        // Same body for unknown user and wrong password: no username oracle.
        return respondJson(
            HttpStatusCode.Unauthorized,
            Json.obj("detail" to "Invalid username or password"),
        )
    }

    // A password provider can broker a native sign-in: the broker handle riding the form finishes
    // the loopback redirect instead of setting cookies (`routes.py:423-427`).
    val broker = form["broker"]
    if (!broker.isNullOrEmpty()) {
        val pending = gateway.credentials.peekPending(broker) ?: return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to NATIVE_EXPIRED_DETAIL),
        )
        val code = gateway.credentials.completePending(broker, provider.name, username)
            ?: return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to NATIVE_EXPIRED_DETAIL))
        respondRedirect(loopbackRedirect(pending.redirectUri, code, pending.clientState))
        return
    }

    val session = gateway.credentials.issueSession(provider.name, username)
    response.headers.append(HttpHeaders.SetCookie, sessionCookie(SESSION_COOKIE_AT, session.accessToken))
    response.headers.append(HttpHeaders.SetCookie, sessionCookie(SESSION_COOKIE_RT, session.refreshToken))
    response.headers.append(
        HttpHeaders.SetCookie,
        sessionCookie(SESSION_COOKIE_PROVIDER, session.provider),
    )
    respondJson(
        body = Json.obj(
            "ok" to true,
            "next" to form["next"].orEmpty().ifEmpty { "/" },
        ),
    )
}

/**
 * `GET /auth/native/authorize` — RFC 8252 broker start (`routes.py:381-431`).
 *
 * `code_challenge_method` must be `S256`, the challenge non-empty, and `redirect_uri` a canonical
 * `http://127.0.0.1:<port>/…` (or `[::1]`) URL (`routes.py:334-368`). The pending entry lives
 * [FakeGateway.PENDING_TTL_SECONDS] seconds. With more than one provider and none named, the real
 * gateway renders a chooser; the fake picks [FakeGateway.defaultProvider] so a test has one hop
 * fewer, and says so.
 */
private suspend fun ApplicationCall.serveNativeAuthorize(gateway: FakeGateway) {
    val params = request.queryParameters
    if (!params["code_challenge_method"].orEmpty().equals("S256", ignoreCase = true)) {
        return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "code_challenge_method must be S256"),
        )
    }
    val challenge = params["code_challenge"].orEmpty()
    if (challenge.isEmpty()) {
        return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to "code_challenge required"))
    }
    val redirectUri = validateLoopbackRedirectUri(params["redirect_uri"].orEmpty())
        ?: return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "native redirect_uri must be a canonical http:// loopback URL"),
        )
    val requestedProvider = params["provider"].orEmpty()
    val provider = if (requestedProvider.isEmpty()) {
        gateway.defaultProvider
    } else {
        gateway.providers.firstOrNull { it.name == requestedProvider }
            ?: return respondJson(
                HttpStatusCode.NotFound,
                Json.obj("detail" to "Unknown provider: '$requestedProvider'"),
            )
    }

    val brokerState = gateway.credentials.registerPending(
        codeChallenge = challenge,
        redirectUri = redirectUri,
        clientState = params["state"].orEmpty(),
        provider = provider.name,
    )
    // Upstream rides the handle in its own PKCE cookie; the fake has no cookie jar between the app
    // and the gateway, so the handle is the query parameter of the next hop.
    if (provider.supportsPassword) {
        respondRedirect("/login?broker=" + urlEncode(brokerState))
    } else {
        respondRedirect("/fake-idp/authorize?state=" + urlEncode(brokerState))
    }
}

/**
 * `GET /auth/callback` — the fake IdP's return leg (`routes.py:195-209`, `:456-500`).
 *
 * It consumes the IdP code, requires the pending entry to still be live and the app's `state` to
 * match, then `302`s to the app's own loopback URL with the one-time gateway code.
 */
private suspend fun ApplicationCall.serveAuthCallback(gateway: FakeGateway) {
    val params = request.queryParameters
    val brokerState = gateway.credentials.consumeIdpCode(params["code"].orEmpty())
        ?: return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "Invalid or expired authorization code."),
        )
    val pending = gateway.credentials.peekPending(brokerState)
        ?: return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to NATIVE_EXPIRED_DETAIL))
    // The `state` on this leg is the gateway's own (here: the broker handle); the app's state rides
    // in the pending entry and is echoed back to the loopback URL (`routes.py:467-479`).
    if (params["state"].orEmpty() != brokerState) {
        return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "OAuth state mismatch (CSRF check failed)"),
        )
    }
    val code = gateway.credentials.completePending(brokerState, pending.provider, gateway.nativeUserId)
        ?: return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to NATIVE_EXPIRED_DETAIL))
    respondRedirect(loopbackRedirect(pending.redirectUri, code, pending.clientState))
}

/**
 * `POST /auth/native/token {code, code_verifier}` → bearer JSON, no cookies
 * (`routes.py:708-721`). Every failure is the same generic `400`: the code is consumed before the
 * PKCE comparison, so a wrong verifier cannot be retried and the body is no oracle.
 */
private suspend fun ApplicationCall.serveNativeToken(gateway: FakeGateway) {
    val body = Json.parseObject(receiveText()) ?: return respondJson(
        HttpStatusCode.BadRequest,
        Json.obj("detail" to "Invalid JSON body"),
    )
    val code = Json.string(body, "code")
    val verifier = Json.string(body, "code_verifier")
    if (code.isNullOrEmpty() || verifier.isNullOrEmpty()) {
        return respondJson(
            HttpStatusCode.BadRequest,
            Json.obj("detail" to "code and code_verifier are required"),
        )
    }
    val session = gateway.credentials.redeemCode(code, verifier) ?: return respondJson(
        HttpStatusCode.BadRequest,
        Json.obj("detail" to "Invalid or expired authorization code."),
    )
    respondJson(body = bearerPayload(session))
}

/**
 * `POST /auth/native/refresh {refresh_token, provider}` — rotation, and `401 session_expired` when
 * the token is unknown, spent or expired (`routes.py:729-766`).
 */
private suspend fun ApplicationCall.serveNativeRefresh(gateway: FakeGateway) {
    val body = Json.parseObject(receiveText()) ?: return respondJson(
        HttpStatusCode.BadRequest,
        Json.obj("detail" to "Invalid JSON body"),
    )
    val refreshToken = Json.string(body, "refresh_token").orEmpty()
    if (refreshToken.isEmpty()) {
        return respondJson(HttpStatusCode.BadRequest, Json.obj("detail" to "refresh_token required"))
    }
    val session = gateway.credentials.refresh(refreshToken) ?: return respondJson(
        HttpStatusCode.Unauthorized,
        Json.obj(
            "error" to "session_expired",
            "detail" to "Refresh token expired or invalid; start a new sign-in.",
        ),
    )
    respondJson(body = bearerPayload(session))
}

/** `_bearer_payload` (`routes.py:187-192`): the same six members on token and refresh. */
private fun bearerPayload(session: GatewayCredentials.Session): String = Json.obj(
    "access_token" to session.accessToken,
    "refresh_token" to session.refreshToken,
    "token_type" to "Bearer",
    "expires_at" to session.expiresAtMillis / 1000L,
    "provider" to session.provider,
    "user_id" to session.userId,
)

/** `GET /fake-idp/authorize?state=<broker state>` — the fake IdP's consent page. */
private suspend fun ApplicationCall.serveIdpPage(gateway: FakeGateway) {
    val state = request.queryParameters["state"].orEmpty()
    if (gateway.credentials.peekPending(state) == null) {
        return respondHtml(
            Pages.error("Sign-in expired", NATIVE_EXPIRED_DETAIL),
            status = HttpStatusCode.BadRequest,
        )
    }
    respondHtml(Pages.idp(state))
}

/** `POST /fake-idp/authorize` — the IdP's form submit; bounces back into `/auth/callback`. */
private suspend fun ApplicationCall.serveIdpSubmit(gateway: FakeGateway) {
    val form = runCatching { receiveParameters() }.getOrNull() ?: return respondHtml(
        Pages.error("Bad request", "Expected a form submission."),
        status = HttpStatusCode.BadRequest,
    )
    val state = form["state"].orEmpty()
    val username = form["username"].orEmpty()
    val password = form["password"].orEmpty()
    if (gateway.credentials.peekPending(state) == null) {
        return respondHtml(
            Pages.error("Sign-in expired", NATIVE_EXPIRED_DETAIL),
            status = HttpStatusCode.BadRequest,
        )
    }
    val expected = gateway.users[username]
    if (expected == null || !GatewayCredentials.constantTimeEquals(expected, password)) {
        return respondHtml(
            Pages.error("Sign-in failed", "Invalid username or password."),
            status = HttpStatusCode.Unauthorized,
        )
    }
    val idpCode = gateway.credentials.issueIdpCode(state)
    respondRedirect("/auth/callback?code=" + urlEncode(idpCode) + "&state=" + urlEncode(state))
}

// --- helpers ----------------------------------------------------------------------------------

internal const val SESSION_COOKIE_AT: String = "hermes_session_at"
internal const val SESSION_COOKIE_RT: String = "hermes_session_rt"
internal const val SESSION_COOKIE_PROVIDER: String = "hermes_session_provider"

/** `routes.py:59`, quoted so a test can match the refusal body exactly. */
internal const val NATIVE_EXPIRED_DETAIL: String = "Native login expired or unknown; restart sign-in."

private val CLOSE_HOST_OR_ORIGIN: Short = 4403
private val CLOSE_BAD_CREDENTIAL: Short = 4401

private suspend fun ApplicationCall.respondJson(
    status: HttpStatusCode = HttpStatusCode.OK,
    body: String,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(body, ContentType.Application.Json.withCharset(Charsets.UTF_8), status)
}

private suspend fun ApplicationCall.respondHtml(
    html: String,
    status: HttpStatusCode = HttpStatusCode.OK,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html.withCharset(Charsets.UTF_8), status)
}

private fun loopbackRedirect(redirectUri: String, code: String, state: String): String {
    val separator = if (redirectUri.contains('?')) "&" else "?"
    return redirectUri + separator + "code=" + urlEncode(code) + "&state=" + urlEncode(state)
}

private fun urlEncode(value: String): String =
    java.net.URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun sessionCookie(name: String, value: String): String = buildString {
    append(name).append('=').append(value)
    append("; HttpOnly")
    append("; SameSite=Lax")
    append("; Path=/")
}

/** JSON body, form body, or neither — the password endpoint accepts both (`routes.py:560-615`). */
private suspend fun ApplicationCall.readSubmittedForm(): Map<String, String>? {
    val contentType = runCatching { request.contentType() }.getOrNull()
    return when {
        contentType?.match(ContentType.Application.FormUrlEncoded) == true ->
            receiveParameters().entries().associate { it.key to it.value.first() }
        else -> {
            val raw = receiveText()
            if (raw.isBlank()) {
                emptyMap()
            } else {
                Json.parseObject(raw)?.mapValues { (_, value) -> value?.toString().orEmpty() }
            }
        }
    }
}

/**
 * `_validate_loopback_redirect_uri` (`routes.py:334-368`): canonical `http://` loopback IP literal,
 * no userinfo, no fragment, ASCII only, numeric port, brackets kept on IPv6.
 */
internal fun validateLoopbackRedirectUri(raw: String): String? {
    if (raw.isEmpty()) return null
    if (!raw.all { it.code in 0x21..0x7E }) return null // ASCII, no control chars, no spaces
    if (raw.contains('\\') || raw.contains('#')) return null
    val uri = runCatching { URI(raw) }.getOrNull() ?: return null
    if (!uri.scheme.equals("http", ignoreCase = true)) return null
    if (uri.rawUserInfo != null) return null
    val hostname = uri.host ?: return null
    val canonicalHost = when (hostname) {
        "127.0.0.1" -> "127.0.0.1"
        "[::1]", "::1" -> "[::1]"
        else -> return null // `localhost` included: RFC 8252 §8.3 wants the IP literal
    }
    val port = uri.port
    val expectedAuthority = canonicalHost + if (port >= 0) ":$port" else ""
    if (uri.rawAuthority != expectedAuthority) return null
    val path = if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath
    val query = uri.rawQuery?.let { "?$it" }.orEmpty()
    return "http://$expectedAuthority$path$query"
}
