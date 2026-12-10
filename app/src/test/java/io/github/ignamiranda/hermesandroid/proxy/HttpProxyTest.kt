package io.github.ignamiranda.hermesandroid.proxy

import io.github.ignamiranda.hermesandroid.fakegateway.FakeGateway
import io.github.ignamiranda.hermesandroid.gateway.GatewayStore
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrlResult
import io.github.ignamiranda.hermesandroid.gateway.InMemoryKeyValueStore
import io.github.ignamiranda.hermesandroid.shell.ShellServer
import io.github.ignamiranda.hermesandroid.shell.WebappBundle
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The REST proxy at the one seam the spec allows: a real [ShellServer] in front of the fake
 * gateway, driven by a real HTTP client on the shell's origin — what the bundled page does.
 *
 * The page-side client is OkHttp with no special headers beyond `Origin`: `Host` comes from the
 * URL, exactly as a browser sets it, so every assertion about the *upstream* `Host` is about what
 * the proxy sent, not about what a test rig forced.
 *
 * The fake's two guards fail differently, and the assertions follow suit
 * (`fakegateway/GatewayGuards.kt`): its **Host** guard ignores the port (a loopback alias is
 * accepted whatever port it names), so a Host that differs only in port cannot be *refused* — the
 * rewrite is asserted at the string level, which is what a named or prefixed gateway actually
 * depends on. Its **Origin** guard compares the port, so a preflight from the page's origin is a
 * real `400` unless the proxy rewrote it — that is the behavioural proof.
 */
class HttpProxyTest {

    private lateinit var gateway: FakeGateway
    private lateinit var shell: ShellServer
    private lateinit var store: GatewayStore
    private lateinit var pageClient: OkHttpClient

    private val shellOrigin: String
        get() = shell.url("/").removeSuffix("/")

    @Before
    fun setUp() {
        gateway = FakeGateway().also { it.start() }
        store = GatewayStore(InMemoryKeyValueStore()).also { it.save(saved(gateway.origin)) }
        shell = ShellServer(
            bundle = FIXTURE_BUNDLE,
            extraRoutes = listOf(HttpProxy(GatewayClient(store))),
        ).also { it.start() }
        pageClient = OkHttpClient.Builder()
            .followRedirects(false)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { shell.stop() }
        runCatching { gateway.stop() }
    }

    @Test
    fun `a request through the proxy reaches the fake gateway and the payload comes back`() {
        get("/api/echo?probe=seam").use { response ->
            assertEquals("proxied request failed: ${response.code}", 200, response.code)
            val body = response.body!!.string()
            assertTrue("path did not survive the proxy: $body", body.contains("\"path\":\"/api/echo\""))
            assertTrue("query did not survive the proxy: $body", body.contains("\"query\":\"probe=seam\""))
        }

        val recorded = gateway.recorder.lastFor("/api/echo")
            ?: return fail("the fake gateway recorded no /api/echo request")

        // What the page called is the shell's authority; what the gateway saw is its own.
        assertEquals("127.0.0.1:${gateway.port}", recorded.host)
        assertNotEquals("127.0.0.1:${shell.boundPort}", recorded.host)
        assertEquals("the Origin was not rewritten to the gateway's", gateway.origin, recorded.origin)
        assertEquals("the page's credential did not ride the upstream leg", gateway.sessionToken, recorded.sessionToken)
        assertEquals("probe=seam", recorded.query)
    }

    @Test
    fun `origin rewriting is what makes a preflight pass, because the gateway refuses the page's origin`() {
        // Control: the identical preflight straight to the gateway, presenting the page's origin.
        preflight(gateway.url("/api/echo")).use { direct ->
            assertEquals("the fake's Origin guard compares the port; expected a refusal", 400, direct.code)
            val body = direct.body!!.string()
            assertTrue("expected the CORS refusal, was $body", body.contains("Disallowed CORS origin"))
        }

        // Through the proxy: the gateway sees its own origin and answers the preflight.
        preflight(shell.url("/api/echo")).use { proxied ->
            assertEquals(200, proxied.code)
        }
        assertEquals(gateway.origin, gateway.recorder.lastFor("/api/echo")!!.origin)
    }

    @Test
    fun `a 401 from the gateway reaches the page unchanged`() {
        pageClient.newCall(
            Request.Builder().url(shell.url("/api/echo")).header("Origin", shellOrigin).build(),
        ).execute().use { response ->
            assertEquals("a 401 must survive the proxy: ${response.code}", 401, response.code)
            assertTrue(response.body!!.string().contains("Authentication required"))
        }
        assertNull("no credential was sent, and the proxy must not invent one", gateway.recorder.lastFor("/api/echo")!!.sessionToken)
    }

    @Test
    fun `credentials pass through and every Set-Cookie comes back`() {
        val signIn = """
            {"provider":"password","username":"${FakeGateway.DEFAULT_USER}","password":"${FakeGateway.DEFAULT_PASSWORD}","next":"/"}
        """.trimIndent()
        pageClient.newCall(
            Request.Builder().url(shell.url("/auth/password-login"))
                .header("Origin", shellOrigin)
                .header("Cookie", "hermes_probe=1")
                .post(signIn.toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute().use { response ->
            assertEquals("sign-in through the proxy failed: ${response.code}", 200, response.code)
            val cookies = response.headers.values("Set-Cookie")
            assertEquals("every Set-Cookie must be relayed, got $cookies", 3, cookies.size)
            assertTrue(
                "the session cookie lost its attributes: $cookies",
                cookies.any { it.startsWith("hermes_session_at=") && it.contains("HttpOnly") && it.contains("SameSite=Lax") },
            )
            assertEquals("""{"ok":true,"next":"/"}""", response.body!!.string())
        }

        val recorded = gateway.recorder.lastFor("/auth/password-login")
            ?: return fail("the sign-in POST never reached the gateway")
        assertEquals("the page's cookies did not ride the upstream leg", "1", recorded.cookies["hermes_probe"])
        assertEquals(gateway.origin, recorded.origin)
    }

    @Test
    fun `a large body streams through in both directions`() {
        val unit = "hermes-android-stream-"
        val payload = buildString { while (length < 4 * 1024 * 1024) append(unit) }

        pageClient.newCall(
            Request.Builder().url(shell.url("/api/echo?stream=1"))
                .header("Origin", shellOrigin)
                .header(FakeGateway.SESSION_TOKEN_HEADER, gateway.sessionToken)
                .post(payload.toRequestBody("text/plain".toMediaType()))
                .build(),
        ).execute().use { response ->
            assertEquals("a ${payload.length}-byte upload failed: ${response.code}", 200, response.code)
            // Streaming, not buffering: the response has no length the proxy could have known.
            assertEquals("chunked", response.header("Transfer-Encoding"))
            assertNull("the proxy must not buffer the body to compute a length", response.header("Content-Length"))
            val body = response.body!!.string()
            assertTrue("the body was truncated: ${body.length} bytes", body.length > payload.length)
            assertTrue("the first bytes were lost", body.contains(payload.substring(0, 2048)))
            assertTrue("the last bytes were lost", body.contains(payload.substring(payload.length - 2048)))
        }
    }

    @Test
    fun `an unknown api path answers the gateway's 404 and never the shell's index page`() {
        get("/api/not-a-route").use { response ->
            assertEquals(404, response.code)
            val body = response.body?.string().orEmpty()
            assertFalse("the SPA fallback answered an API path: $body", body.contains(FIXTURE_MARKER))
        }
        assertEquals(
            "the unknown path was never sent upstream",
            "/api/not-a-route",
            gateway.recorder.lastFor("/api/not-a-route")?.path,
        )
    }

    @Test
    fun `the sign-in page and the auth paths are proxied, not answered with index html`() {
        // /login is outside /api, so without a route the shell's SPA fallback would answer it.
        get("/login", token = null).use { response ->
            assertEquals(200, response.code)
            val body = response.body!!.string()
            assertTrue("expected the gateway's sign-in page, got: ${body.take(120)}", body.contains("/auth/password-login"))
            assertFalse("the shell answered with its own index page", body.contains(FIXTURE_MARKER))
        }
    }

    @Test
    fun `with no gateway saved the answer is json, not the shell's index page`() {
        store.clear()
        get("/api/status").use { response ->
            assertEquals(503, response.code)
            assertTrue(
                "expected a JSON content type, was ${response.header("Content-Type")}",
                response.header("Content-Type").orEmpty().startsWith("application/json"),
            )
            val body = response.body!!.string()
            assertTrue("expected a showable error, was $body", body.contains("\"error\":\"gateway_not_configured\""))
            assertFalse("index.html must never answer an API path", body.contains(FIXTURE_MARKER))
        }
    }

    @Test
    fun `an unreachable gateway answers json the page can show`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        store.save(saved("http://127.0.0.1:$closedPort"))

        get("/api/status").use { response ->
            assertEquals(502, response.code)
            val body = response.body!!.string()
            assertTrue("expected a showable error, was $body", body.contains("\"error\":\"gateway_unreachable\""))
            assertTrue("the message should name the gateway, was $body", body.contains("127.0.0.1:$closedPort"))
            assertFalse("index.html must never answer an API path", body.contains(FIXTURE_MARKER))
        }
    }

    @Test
    fun `a proxied response keeps the gateway's content type and is no-store`() {
        get("/api/echo").use { response ->
            assertEquals(200, response.code)
            assertTrue(
                "the gateway's Content-Type must survive the relay, was ${response.header("Content-Type")}",
                response.header("Content-Type").orEmpty().startsWith("application/json"),
            )
            assertEquals("no-store", response.header("Cache-Control"))
        }
    }

    @Test
    fun `a redirect is relayed to the page, not followed by the proxy`() {
        val redirectUri = java.net.URLEncoder.encode("http://127.0.0.1:4711/callback", "UTF-8")
        get("/auth/native/authorize?code_challenge=abc123&code_challenge_method=S256&state=app-state&redirect_uri=$redirectUri")
            .use { response ->
                assertEquals("expected the gateway's 302, not a followed hop", 302, response.code)
                assertTrue(
                    "the Location must be relayed as the gateway wrote it, was ${response.header("Location")}",
                    response.header("Location").orEmpty().startsWith("/fake-idp/authorize?state="),
                )
            }
    }

    // --- helpers ----------------------------------------------------------------------------------

    private fun get(path: String, token: String? = gateway.sessionToken): Response {
        val builder = Request.Builder().url(shell.url(path)).header("Origin", shellOrigin)
        if (token != null) builder.header(FakeGateway.SESSION_TOKEN_HEADER, token)
        return pageClient.newCall(builder.build()).execute()
    }

    private fun preflight(url: String): Response =
        pageClient.newCall(
            Request.Builder().url(url)
                .header("Origin", shellOrigin)
                .header("Access-Control-Request-Method", "POST")
                .method("OPTIONS", null)
                .build(),
        ).execute()

    private fun saved(origin: String): GatewayUrl = when (val parsed = GatewayUrl.parse(origin)) {
        is GatewayUrlResult.Valid -> parsed.url
        is GatewayUrlResult.Invalid -> throw AssertionError("test gateway URL did not parse: ${parsed.rejection}")
    }

    private companion object {
        /** The marker the fixture's index page carries, so a fallback is impossible to miss. */
        const val FIXTURE_MARKER: String = "shell-fixture-home"

        val FIXTURE_BUNDLE: WebappBundle = object : WebappBundle {
            override fun open(path: String): InputStream? =
                if (path == "index.html") {
                    ("<!doctype html><html><head><title>$FIXTURE_MARKER</title></head>" +
                        "<body>bundled shell</body></html>").byteInputStream(Charsets.UTF_8)
                } else {
                    null
                }
        }
    }
}

/**
 * The version notice seen from the proxy: it fires once per gateway, after the answer the page
 * asked for has been written, and it never changes that answer.
 */
class HttpProxyVersionNoticeTest {

    private lateinit var gateway: FakeGateway
    private lateinit var shell: ShellServer
    private lateinit var pageClient: OkHttpClient

    private val notices = AtomicInteger()
    private val firstNotice = CountDownLatch(1)

    @Before
    fun setUp() {
        // The gateway is a different release from the one the bundle claims to carry.
        gateway = FakeGateway(version = "1.3.0").also { it.start() }
        val store = GatewayStore(InMemoryKeyValueStore()).also {
            it.save((GatewayUrl.parse(gateway.origin) as GatewayUrlResult.Valid).url)
        }
        val client = GatewayClient(store)
        val proxy = HttpProxy(
            client = client,
            versionMismatch = VersionMismatch(
                client = client,
                bundled = BundledVersion.Known("1.0.0", "test"),
                flags = InMemoryKeyValueStore(),
            ),
            onVersionNotice = {
                notices.incrementAndGet()
                firstNotice.countDown()
            },
        )
        shell = ShellServer(
            bundle = object : WebappBundle {
                override fun open(path: String): InputStream? =
                    if (path == "index.html") "<html><body>fixture</body></html>".byteInputStream() else null
            },
            extraRoutes = listOf(proxy),
        ).also { it.start() }
        pageClient = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
    }

    @After
    fun tearDown() {
        runCatching { shell.stop() }
        runCatching { gateway.stop() }
    }

    @Test
    fun `a version mismatch warns once per gateway and every request still succeeds`() {
        repeat(3) {
            pageClient.newCall(
                Request.Builder().url(shell.url("/api/echo?attempt=$it"))
                    .header(FakeGateway.SESSION_TOKEN_HEADER, gateway.sessionToken)
                    .build(),
            ).execute().use { response ->
                assertEquals("a version mismatch must never block: ${response.code}", 200, response.code)
                assertTrue(response.body!!.string().contains("\"path\":\"/api/echo\""))
            }
        }

        assertTrue("the version notice never arrived", firstNotice.await(5, TimeUnit.SECONDS))
        Thread.sleep(300) // a second check, if one were scheduled, would have landed by now
        assertEquals("the warning must be one-shot per gateway", 1, notices.get())
        assertEquals(
            "the check must run once per gateway, not once per request",
            1,
            gateway.recorder.all.count { it.path == "/api/health" },
        )
    }
}
