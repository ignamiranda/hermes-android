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
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The socket proxy at the one seam the spec allows: a real [ShellServer] in front of the
 * [FakeGateway], dialled by a real WebSocket client on the shell's origin — what the bundled page
 * does, including the subprotocol pair it puts its one-use ticket in.
 *
 * The page-side client is OkHttp with the headers a browser sends: `Origin`, and
 * `Sec-WebSocket-Protocol` naming `hermes-gateway-v1` plus the ticket. Everything asserted about the
 * upstream leg is therefore what the proxy produced, not what a rig forced.
 *
 * The fake only completes a dial after its Host/Origin guard and its ticket check pass, and it sends
 * `hello` only then — so "the page received hello" is itself the proof that `Host`, `Origin` and the
 * subprotocol pair all crossed the proxy intact.
 */
class WebSocketProxyTest {

    private lateinit var gateway: FakeGateway
    private lateinit var store: GatewayStore
    private lateinit var shell: ShellServer
    private lateinit var pageClient: OkHttpClient

    private val shellOrigin: String
        get() = shell.url("/").removeSuffix("/")

    @Before
    fun setUp() {
        gateway = FakeGateway().also { it.start() }
        store = GatewayStore(InMemoryKeyValueStore()).also { it.save(saved(gateway.origin)) }
        // Both proxies installed, exactly as MainActivity wires them: `/api/ws` must reach the socket
        // route, not HttpProxy's `/api/{path...}` forwarder (which answers 501 to an upgrade).
        val client = GatewayClient(store)
        shell = ShellServer(
            bundle = FIXTURE_BUNDLE,
            extraRoutes = listOf(HttpProxy(client), WebSocketProxy(client)),
        ).also { it.start() }
        pageClient = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { shell.stop() }
        runCatching { gateway.stop() }
    }

    // --- frames -------------------------------------------------------------------------------------

    @Test
    fun `a text frame crosses the shell in both directions`() {
        val page = dial(mintTicket())
        try {
            assertTrue("the page's socket never opened", page.opened.await(10, TimeUnit.SECONDS))
            val hello = page.nextText()
            assertTrue("expected the gateway's hello, was $hello", hello.contains("\"type\":\"hello\""))

            page.webSocket.send("""{"type":"echo","data":"ping-1"}""")
            val echo = page.nextText()
            assertTrue("the gateway's echo did not come back, was $echo", echo.contains("\"type\":\"echo\""))
            assertTrue("the payload was mangled, was $echo", echo.contains("ping-1"))
        } finally {
            page.cancel()
        }

        // The upstream leg presented the gateway's own Host and Origin, not the page's.
        val recorded = gateway.recorder.lastFor(WebSocketProxy.SOCKET_PATH)
            ?: return fail("the fake gateway recorded no socket upgrade")
        assertEquals(gateway.origin, recorded.origin)
        assertEquals("127.0.0.1:${gateway.port}", recorded.host)
    }

    @Test
    fun `the subprotocol pair reaches the fake, whose ticket check consumes it`() {
        val ticket = mintTicket()
        val page = dial(ticket)
        try {
            assertTrue(page.opened.await(10, TimeUnit.SECONDS))
            // The gateway echoes only the base protocol, and only once it has accepted the pair.
            assertEquals(
                "the proxy must offer `hermes-gateway-v1` and echo it back",
                FakeGateway.WS_PROTOCOL,
                page.protocol(),
            )
            assertTrue("the ticket check did not pass", page.nextText().contains("\"type\":\"hello\""))
        } finally {
            page.cancel()
        }

        // A second dial with the same ticket is refused 4401, so the *first* one carried it verbatim
        // and the gateway consumed it — single use is the gateway's rule, honoured through the proxy.
        val replay = dial(ticket)
        try {
            val close = replay.awaitClose()
            assertEquals("a spent ticket must close 4401", 4401, close.first)
        } finally {
            replay.cancel()
        }
    }

    @Test
    fun `a bad ticket surfaces the gateway's 4401 close code`() {
        val page = dial("not-a-real-ticket")
        try {
            val (code, reason) = page.awaitClose()
            assertEquals("the gateway's refusal must reach the page as its own code", 4401, code)
            assertTrue("the gateway's reason was lost, was '$reason'", reason.contains("ticket_invalid"))
        } finally {
            page.cancel()
        }
    }

    @Test
    fun `binary frames survive byte-for-byte`() {
        val payload = ByteArray(256) { it.toByte() }.toByteString()
        val page = dial(mintTicket())
        try {
            assertTrue(page.opened.await(10, TimeUnit.SECONDS))
            page.nextText() // hello
            assertTrue("the binary frame was not sent", page.webSocket.send(payload))

            val echoed = page.binary.poll(10, TimeUnit.SECONDS)
            assertNotNull("the binary frame did not come back", echoed)
            assertEquals("the bytes must cross both legs unchanged", payload, echoed)
            assertEquals("the frame must stay binary, not become text", 0, page.texts.size)
        } finally {
            page.cancel()
        }
    }

    @Test
    fun `the query string and the credentials reach the gateway unchanged`() {
        val page = dial(
            mintTicket(),
            path = "/api/ws?profile=work&native_dial=browser",
            headers = mapOf(
                "Cookie" to "hermes_session_at=session-cookie",
                "Authorization" to "Bearer native-token",
                FakeGateway.SESSION_TOKEN_HEADER to gateway.sessionToken,
            ),
        )
        try {
            assertTrue(page.opened.await(10, TimeUnit.SECONDS))
            assertTrue(page.nextText().contains("\"type\":\"hello\""))
        } finally {
            page.cancel()
        }

        val recorded = gateway.recorder.lastFor(WebSocketProxy.SOCKET_PATH)
            ?: return fail("the fake gateway recorded no socket upgrade")
        assertEquals("profile=work&native_dial=browser", recorded.query)
        assertEquals("session-cookie", recorded.sessionCookie)
        assertEquals("Bearer native-token", recorded.authorization)
        assertEquals(gateway.sessionToken, recorded.sessionToken)
    }

    // --- teardown -----------------------------------------------------------------------------------

    @Test
    fun `a gateway close ends the page socket and the shell does not dial again`() {
        val page = dial(mintTicket())
        assertTrue(page.opened.await(10, TimeUnit.SECONDS))
        assertTrue(page.nextText().contains("\"type\":\"hello\""))
        assertEquals("the dial reached the gateway once", 1, gateway.socketDials())

        // The gateway goes away mid-session: the page's socket must end, with a close frame.
        gateway.stop()
        assertTrue("the page's socket stayed open after the gateway closed", page.closed.await(10, TimeUnit.SECONDS))
        assertTrue("the page must see a close frame, not a dropped TCP socket", page.closes.size >= 1)
        assertTrue("the page's socket failed instead of closing", page.failures.isEmpty())

        // A second gateway, saved while the first one is down: a shell-side reconnect would dial it.
        val second = FakeGateway().also { it.start() }
        try {
            store.save(saved(second.origin))
            Thread.sleep(1_000)
            assertEquals(
                "the shell must not redial: the webapp owns reconnection",
                0,
                second.socketDials(),
            )
            assertEquals("exactly one dial for one page socket", 1, page.openCount.get())
        } finally {
            second.stop()
            page.cancel()
        }
    }

    // --- errors -------------------------------------------------------------------------------------

    @Test
    fun `a socket with no gateway configured answers json, not the page`() {
        val unconfigured = ShellServer(
            bundle = FIXTURE_BUNDLE,
            extraRoutes = listOf(WebSocketProxy(GatewayClient(GatewayStore(InMemoryKeyValueStore())))),
        ).also { it.start() }
        try {
            pageClient.newCall(Request.Builder().url(unconfigured.url(WebSocketProxy.SOCKET_PATH)).build())
                .execute().use { response ->
                    assertEquals(503, response.code)
                    assertTrue(
                        "expected a JSON error, was ${response.header("Content-Type")}",
                        response.header("Content-Type").orEmpty().startsWith("application/json"),
                    )
                    val body = response.body!!.string()
                    assertTrue("the error code was lost, was $body", body.contains(ProxyError.GATEWAY_NOT_CONFIGURED))
                    assertTrue("the page must never receive index.html here", !body.contains(FIXTURE_MARKER))
                }
        } finally {
            unconfigured.stop()
        }
    }

    @Test
    fun `a plain request to the socket path is the socket route's 400, not the rest proxy's 501`() {
        pageClient.newCall(Request.Builder().url(shell.url(WebSocketProxy.SOCKET_PATH)).build())
            .execute().use { response ->
                assertEquals("a non-upgrade GET is the socket route's own refusal", 400, response.code)
                val body = response.body!!.string()
                assertTrue("expected the socket route's answer, was $body", body.contains(ProxyError.BAD_REQUEST))
                assertTrue(
                    "HttpProxy's 501 means the constant route did not win",
                    !body.contains(ProxyError.WEBSOCKET_UNAVAILABLE),
                )
            }
    }

    // --- helpers ------------------------------------------------------------------------------------

    /** Mints a one-use socket ticket the way the page does: the gateway's own credential, no shell. */
    private fun mintTicket(): String {
        val response = pageClient.newCall(
            Request.Builder()
                .url(gateway.url("/api/webapp/socket-ticket"))
                .header(FakeGateway.SESSION_TOKEN_HEADER, gateway.sessionToken)
                .post("""{"socket":"gateway"}""".toRequestBody("application/json".toMediaType()))
                .build(),
        ).execute()
        response.use {
            assertEquals("ticket minting failed: ${it.code}", 200, it.code)
            val body = it.body!!.string()
            return ProxyJson.string(body, "ticket") ?: throw AssertionError("no ticket in $body")
        }
    }

    /** Dials `/api/ws` through the shell exactly as the bundled page does. */
    private fun dial(
        ticket: String,
        path: String = WebSocketProxy.SOCKET_PATH,
        headers: Map<String, String> = emptyMap(),
    ): PageSocket {
        val page = PageSocket()
        val builder = Request.Builder()
            .url(shell.url(path))
            .header("Origin", shellOrigin)
            .header(
                "Sec-WebSocket-Protocol",
                "${FakeGateway.WS_PROTOCOL}, ${FakeGateway.WS_TICKET_PROTOCOL_PREFIX}$ticket",
            )
        headers.forEach { (name, value) -> builder.header(name, value) }
        page.webSocket = pageClient.newWebSocket(builder.build(), page)
        return page
    }

    private fun saved(origin: String): GatewayUrl = when (val parsed = GatewayUrl.parse(origin)) {
        is GatewayUrlResult.Valid -> parsed.url
        is GatewayUrlResult.Invalid -> throw AssertionError("test gateway URL did not parse: ${parsed.rejection}")
    }

    private fun FakeGateway.socketDials(): Int = recorder.all.count { it.path == WebSocketProxy.SOCKET_PATH }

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

    /**
     * The page's side of the socket: an OkHttp client with the browser's event surface, so the test
     * sees exactly what a page would — text, binary, the subprotocol the server selected, and the
     * close code it was given.
     */
    private class PageSocket : WebSocketListener() {

        lateinit var webSocket: WebSocket

        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val openCount = AtomicInteger()

        val texts = LinkedBlockingQueue<String>()
        val binary = LinkedBlockingQueue<ByteString>()
        val closes = LinkedBlockingQueue<Pair<Int, String>>()
        val failures = LinkedBlockingQueue<Throwable>()

        @Volatile
        private var selectedProtocol: String? = null

        override fun onOpen(webSocket: WebSocket, response: Response) {
            selectedProtocol = response.header("Sec-WebSocket-Protocol")
            openCount.incrementAndGet()
            opened.countDown()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            texts.add(text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            binary.add(bytes)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closes.add(code to reason)
            // Finish the close handshake, as a page's WebSocket implementation does.
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closed.countDown()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failures.add(t)
            closed.countDown()
        }

        fun protocol(): String? = selectedProtocol

        fun nextText(timeoutSeconds: Long = 10): String =
            texts.poll(timeoutSeconds, TimeUnit.SECONDS)
                ?: throw AssertionError("no text frame arrived within ${timeoutSeconds}s")

        fun awaitClose(timeoutSeconds: Long = 10): Pair<Int, String> =
            closes.poll(timeoutSeconds, TimeUnit.SECONDS)
                ?: throw AssertionError("the socket was not closed within ${timeoutSeconds}s")

        fun cancel() {
            runCatching { webSocket.cancel() }
        }
    }
}
