package io.github.ignamiranda.hermesandroid.shell

import io.github.ignamiranda.hermesandroid.fakegateway.FakeGateway
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.post
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Socket

/**
 * The one seam the spec asks for: a request through the shell to the fake gateway and back.
 *
 * Ticket 5 owns the real REST proxy; this test installs a throwaway [ShellRoute] that forwards a
 * single path, so the wiring — "CI can start the fake gateway and the shell and drive a request
 * through the shell to the fake gateway" — is proven now and the real handler drops into the same
 * slot later.
 *
 * What it pins beyond the round trip: the upstream leg must present the gateway's **own** Host and
 * Origin. The page talks to `127.0.0.1:<shell port>`; the fake answers any other Host with `400`
 * (`hermes_cli/web_server.py:395-413`) and refuses a socket for a foreign Origin. So a `200`
 * carrying the payload is itself proof that both headers were rewritten, and the fake's own record
 * of the request says so explicitly.
 *
 * Both legs are hand-written HTTP/1.1 over a socket, because the JDK's `HttpURLConnection` refuses
 * to send `Origin` (and `Host`) — the two headers under test.
 */
class ShellToFakeGatewaySeamTest {

    private lateinit var gateway: FakeGateway
    private lateinit var shell: ShellServer
    private lateinit var forwarder: EchoForwardRoute

    @Before
    fun setUp() {
        gateway = FakeGateway().also { it.start() }
        forwarder = EchoForwardRoute(gateway)
        shell = ShellServer(
            bundle = MapBundle(
                mapOf(
                    "index.html" to
                        "<!doctype html><html><head><title>fixture</title></head><body>hermes</body></html>",
                ),
            ),
            extraRoutes = listOf(forwarder),
        )
        shell.start()
    }

    @After
    fun tearDown() {
        shell.stop()
        gateway.stop()
    }

    @Test
    fun `a post through the shell reaches the fake gateway and the body comes back`() {
        val shellOrigin = shell.url("/").removeSuffix("/")
        val response = httpExchange(
            port = shell.boundPort,
            method = "POST",
            path = "/api/echo?probe=seam",
            hostHeader = "127.0.0.1:${shell.boundPort}",
            origin = shellOrigin,
            body = "seam-payload".toByteArray(Charsets.UTF_8),
        )

        assertEquals("round trip failed: ${response.status} ${response.body}", 200, response.status)
        assertTrue(
            "the fake's echo should carry the forwarded body, was ${response.body}",
            response.body.contains("\"body\":\"seam-payload\""),
        )
        assertTrue(response.body.contains("\"path\":\"/api/echo\""))
        assertTrue(response.body.contains("\"query\":\"probe=seam\""))

        // What the shell received is the page's own authority...
        assertEquals("127.0.0.1:${shell.boundPort}", forwarder.inboundHost)
        assertEquals(shellOrigin, forwarder.inboundOrigin)

        // ...and what the gateway received is its own, on both headers.
        val recorded = gateway.recorder.lastFor("/api/echo")
            ?: throw AssertionError("the fake gateway recorded no /api/echo request")
        assertEquals("127.0.0.1:${gateway.port}", recorded.host)
        assertEquals(gateway.origin, recorded.origin)
        assertNotEquals(forwarder.inboundHost, recorded.host)
        assertNotEquals(forwarder.inboundOrigin, recorded.origin)
        assertEquals("the credential rides the upstream leg", gateway.sessionToken, recorded.sessionToken)
    }

    @Test
    fun `the gateway refuses a foreign host, which is what the rewrite avoids`() {
        // A page loaded from a name the gateway is not bound to cannot talk to it directly: 400, as
        // upstream's host_header_middleware answers. A proxy that forwarded its own Host would hit
        // exactly this, so the upstream leg presents the gateway's authority instead.
        val refused = httpExchange(
            port = gateway.port,
            method = "GET",
            path = "/api/echo",
            hostHeader = "hermes.example.test",
            extraHeaders = listOf(FakeGateway.SESSION_TOKEN_HEADER to gateway.sessionToken),
        )

        assertEquals(400, refused.status)
        assertTrue("expected the Host refusal, was ${refused.body}", refused.body.contains("Invalid Host header"))
    }

    @Test
    fun `the page path still comes from the bundled webapp`() {
        val response = httpExchange(
            port = shell.boundPort,
            method = "GET",
            path = "/",
            hostHeader = "127.0.0.1:${shell.boundPort}",
        )

        assertEquals(200, response.status)
        assertTrue(response.body.contains("<title>fixture</title>"))
    }

    /**
     * The stand-in for ticket 5's proxy: it forwards exactly one path, presenting the gateway's own
     * Host and Origin and the gateway's session credential — the three things the page cannot
     * supply for the upstream leg.
     */
    private class EchoForwardRoute(private val gateway: FakeGateway) : ShellRoute {

        @Volatile
        var inboundHost: String? = null
            private set

        @Volatile
        var inboundOrigin: String? = null
            private set

        override fun install(routing: Routing) {
            routing.post("/api/echo") {
                inboundHost = call.request.headers[HttpHeaders.Host]
                inboundOrigin = call.request.headers["Origin"]
                val body = call.receiveText()
                val query = call.request.queryString()

                val upstream = httpExchange(
                    port = gateway.port,
                    method = "POST",
                    path = "/api/echo" + if (query.isEmpty()) "" else "?$query",
                    hostHeader = "127.0.0.1:${gateway.port}",
                    origin = gateway.origin,
                    extraHeaders = listOf(FakeGateway.SESSION_TOKEN_HEADER to gateway.sessionToken),
                    body = body.toByteArray(Charsets.UTF_8),
                )
                call.respondText(
                    upstream.body,
                    ContentType.Application.Json,
                    HttpStatusCode.fromValue(upstream.status),
                )
            }
        }
    }

    private class MapBundle(private val files: Map<String, String>) : WebappBundle {
        override fun open(path: String): InputStream? = files[path]?.byteInputStream(Charsets.UTF_8)
    }
}

private data class HttpResponse(val status: Int, val body: String)

/**
 * One HTTP/1.1 exchange over a socket. Reads exactly the body the framing declares, so a server
 * that keeps the connection open cannot hang the test.
 */
private fun httpExchange(
    port: Int,
    method: String,
    path: String,
    hostHeader: String,
    origin: String? = null,
    extraHeaders: List<Pair<String, String>> = emptyList(),
    body: ByteArray? = null,
): HttpResponse {
    Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 10_000
        val head = buildString {
            append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            if (origin != null) append("Origin: ").append(origin).append("\r\n")
            extraHeaders.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
            if (body != null) {
                append("Content-Type: text/plain\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        socket.getOutputStream().apply {
            write(head.toByteArray(Charsets.US_ASCII))
            if (body != null) write(body)
            flush()
        }

        val input = BufferedInputStream(socket.getInputStream())
        val statusLine = readLine(input)
        val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw AssertionError("no status line, got: '$statusLine'")
        var contentLength = -1
        var chunked = false
        while (true) {
            val line = readLine(input)
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            when (line.substring(0, colon).trim().lowercase()) {
                "content-length" -> contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: -1
                "transfer-encoding" -> chunked = line.substring(colon + 1).trim().contains("chunked", true)
            }
        }
        val payload = when {
            chunked -> readChunked(input)
            contentLength >= 0 -> readExactly(input, contentLength).toString(Charsets.UTF_8)
            else -> input.readBytes().toString(Charsets.UTF_8)
        }
        return HttpResponse(status, payload)
    }
}

private fun readLine(input: InputStream): String {
    val line = StringBuilder()
    while (true) {
        val byte = input.read()
        if (byte < 0) break
        if (byte == '\n'.code) break
        if (byte != '\r'.code) line.append(byte.toChar())
    }
    return line.toString()
}

private fun readExactly(input: InputStream, count: Int): ByteArray {
    val buffer = ByteArray(count)
    var read = 0
    while (read < count) {
        val step = input.read(buffer, read, count - read)
        if (step < 0) break
        read += step
    }
    return if (read == count) buffer else buffer.copyOf(read)
}

private fun readChunked(input: InputStream): String {
    val out = StringBuilder()
    while (true) {
        val size = readLine(input).trim().toIntOrNull(16) ?: break
        if (size == 0) {
            readLine(input)
            break
        }
        out.append(readExactly(input, size).toString(Charsets.UTF_8))
        readLine(input)
    }
    return out.toString()
}
