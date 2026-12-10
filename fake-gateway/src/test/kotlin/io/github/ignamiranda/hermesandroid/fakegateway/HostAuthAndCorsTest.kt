package io.github.ignamiranda.hermesandroid.fakegateway

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The Host, CORS and credential guards — the behaviours a proxy ticket must satisfy, asserted on
 * the wire rather than in the fake's internals.
 *
 * Sources: `hermes_cli/web_server.py:395-413` (Host → 400), `:470-490` +
 * `dashboard_auth/public_paths.py:10-33` (credential allowlist), `:589-603` (CORS: own origin
 * only).
 */
class HostAuthAndCorsTest {

    private lateinit var gateway: FakeGateway
    private lateinit var client: GatewayClient

    @Before
    fun setUp() {
        gateway = FakeGateway().also { it.start() }
        client = GatewayClient(gateway)
    }

    @After
    fun tearDown() {
        gateway.stop()
    }

    @Test
    fun `api with a foreign Host answers 400 json`() {
        val raw = RawHttp(gateway.port).request("GET", "/api/health", hostHeader = "evil.example:8080")

        assertEquals(400, raw.status)
        assertTrue(
            "detail should name the bound hostname, was: ${raw.body}",
            raw.body.contains("Invalid Host header") && raw.body.contains("127.0.0.1"),
        )
        assertTrue("body should be json, was: ${raw.body}", raw.body.trimStart().startsWith("{"))
    }

    @Test
    fun `loopback aliases and the bare host are accepted`() {
        val raw = RawHttp(gateway.port)
        assertEquals(200, raw.request("GET", "/api/health", hostHeader = "localhost:${gateway.port}").status)
        assertEquals(200, raw.request("GET", "/api/health", hostHeader = "127.0.0.1").status)
        assertEquals(200, raw.request("GET", "/api/health", hostHeader = "127.0.0.1:${gateway.port}").status)
    }

    @Test
    fun `a malformed authority fails closed`() {
        val raw = RawHttp(gateway.port)
        val detail = GatewayGuards.hostRejectionDetail("", "127.0.0.1")

        // The unit-level rules the middleware depends on; a raw request cannot carry these
        // authorities, so they are asserted where they are decided.
        assertFalse(GatewayGuards.isAcceptedHost("http://127.0.0.1:${gateway.port}", "127.0.0.1"))
        assertFalse(GatewayGuards.isAcceptedHost("127.0.0.1:notaport", "127.0.0.1"))
        assertFalse(GatewayGuards.isAcceptedHost("::1", "127.0.0.1"))
        assertFalse(GatewayGuards.isAcceptedHost("127.0.0.1 8080", "127.0.0.1"))
        assertFalse(GatewayGuards.isAcceptedHost("", "127.0.0.1"))
        assertTrue(detail.startsWith("Invalid Host header"))
        // ...and the wire-level consequence for a Host that is well formed but foreign.
        assertEquals(400, raw.request("GET", "/api/health", hostHeader = "hermes.example.test").status)
    }

    @Test
    fun `api without a credential is 401 except the public allowlist`() {
        val refused = client.get("/api/echo")
        assertEquals(401, refused.status)
        assertEquals("Authentication required", refused.json()["detail"])

        assertEquals(200, client.get("/api/health").status)
        assertEquals(200, client.get("/api/status").status)

        // The allowlist matches exactly: a path below /api/status is not public.
        assertEquals(401, client.get("/api/status/extra").status)
        assertEquals(401, client.get("/api/healthz").status)
    }

    @Test
    fun `session header and legacy bearer both authenticate`() {
        assertEquals(200, client.get("/api/echo", client.sessionHeader()).status)
        assertEquals(
            200,
            client.get("/api/echo", "Authorization" to "Bearer ${gateway.sessionToken}").status,
        )
        assertEquals(
            401,
            client.get("/api/echo", FakeGateway.SESSION_TOKEN_HEADER to "not-the-token").status,
        )
        assertEquals(401, client.get("/api/echo", "Authorization" to "Bearer nope").status)
    }

    @Test
    fun `preflight from the gateway's own origin is allowed and from another port is not`() {
        val ownOrigin = gateway.origin
        val allowed = client.options(
            "/api/echo",
            "Origin" to ownOrigin,
            "Access-Control-Request-Method" to "GET",
        )
        assertEquals(200, allowed.status)
        assertEquals(ownOrigin, allowed.header("access-control-allow-origin"))
        assertEquals("*", allowed.header("access-control-allow-methods"))
        assertNotNull(allowed.header("vary"))

        // A page on another local port is a different origin: no wildcard, no "any local port".
        val foreignOrigin = "http://127.0.0.1:${gateway.port + 1}"
        val refused = client.options(
            "/api/echo",
            "Origin" to foreignOrigin,
            "Access-Control-Request-Method" to "GET",
        )
        assertEquals(400, refused.status)
        assertNull(refused.header("access-control-allow-origin"))
    }

    @Test
    fun `a simple cross-port request gets no cors header`() {
        val own = client.get("/api/health", "Origin" to gateway.origin)
        assertEquals(gateway.origin, own.header("access-control-allow-origin"))

        val other = client.get("/api/health", "Origin" to "http://127.0.0.1:1")
        assertNull(other.header("access-control-allow-origin"))
        assertEquals(200, other.status)
    }

    @Test
    fun `health and status are unauthenticated and carry the version contract`() {
        val health = client.get("/api/health").json()
        assertEquals(true, health["ok"])
        assertEquals(fakeVersion, health["version"])
        assertEquals(fakeVersion, health["displayVersion"])
        assertEquals("none", health["commit"])
        assertEquals(false, health["auth_required"])

        val status = client.get("/api/status").json()
        assertEquals(fakeVersion, status["version"])
        assertEquals("none", status["commit"])
        @Suppress("UNCHECKED_CAST")
        val flows = status["auth_flows"] as List<String>
        assertTrue("native broker must be discoverable, was $flows", flows.contains("native_pkce"))
        @Suppress("UNCHECKED_CAST")
        val providers = status["auth_providers"] as List<Map<String, Any?>>
        assertTrue(providers.any { it["supports_password"] == true })
        assertTrue(providers.any { it["supports_password"] == false })
    }

    @Test
    fun `every request is recorded with the headers a proxy test asserts`() {
        client.get(
            "/api/echo",
            "Origin" to gateway.origin,
            "Cookie" to "hermes_session_at=abc; other=1",
            client.sessionHeader(),
        )

        val recorded = gateway.recorder.lastFor("/api/echo") ?: throw AssertionError("no record")
        assertEquals("GET", recorded.method)
        assertEquals(
            "127.0.0.1:${gateway.port}",
            recorded.host,
        )
        assertEquals(gateway.origin, recorded.origin)
        assertEquals(gateway.sessionToken, recorded.sessionToken)
        assertEquals("abc", recorded.sessionCookie)
        assertEquals("1", recorded.cookies["other"])
    }

    private val fakeVersion: String = FakeGateway.HERMES_VERSION
}
