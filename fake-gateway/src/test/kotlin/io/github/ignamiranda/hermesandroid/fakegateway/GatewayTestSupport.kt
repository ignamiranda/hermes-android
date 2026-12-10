package io.github.ignamiranda.hermesandroid.fakegateway

import java.io.BufferedInputStream
import java.io.InputStream
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.time.Duration
import java.util.Base64
import java.util.concurrent.BlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Test clients for the fake gateway.
 *
 * [GatewayClient] is the ordinary client: the JDK's `HttpClient`, which is what a proxy or an app
 * request looks like. It cannot set a `Host` header (the JDK forbids it), so the Host-guard tests
 * use [RawHttp] and [RawWebSocket] — a hand-written HTTP/1.1 and WebSocket client over a socket,
 * which is also the only way to assert that a refused upgrade closes `4403` rather than failing the
 * handshake.
 */
internal class GatewayClient(private val gateway: FakeGateway) {

    private val http: HttpClient = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build()

    fun get(path: String, vararg headers: Pair<String, String>): Response =
        send("GET", path, null, null, headers)

    fun authorizedGet(path: String): Response = get(path, sessionHeader())

    fun postJson(path: String, body: String, vararg headers: Pair<String, String>): Response =
        send("POST", path, body, "application/json", headers)

    fun postForm(path: String, form: Map<String, String>): Response =
        send("POST", path, encodeForm(form), "application/x-www-form-urlencoded", emptyArray())

    fun options(path: String, vararg headers: Pair<String, String>): Response =
        send("OPTIONS", path, null, null, headers)

    fun sessionHeader(): Pair<String, String> = FakeGateway.SESSION_TOKEN_HEADER to gateway.sessionToken

    fun send(
        method: String,
        path: String,
        body: String?,
        contentType: String?,
        headers: Array<out Pair<String, String>>,
    ): Response {
        val builder = HttpRequest.newBuilder(URI.create(gateway.origin + path))
            .timeout(Duration.ofSeconds(10))
        headers.forEach { (name, value) -> builder.header(name, value) }
        if (contentType != null) builder.header("Content-Type", contentType)
        val publisher = if (body == null) {
            HttpRequest.BodyPublishers.noBody()
        } else {
            HttpRequest.BodyPublishers.ofString(body)
        }
        val response = http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        return Response(response.statusCode(), response.body(), response.headers())
    }

    class Response(val status: Int, val body: String, val headers: HttpHeaders) {
        fun json(): Map<String, Any?> =
            Json.parseObject(body) ?: throw AssertionError("expected a JSON object, got: $body")

        fun header(name: String): String? = headers.firstValue(name).orElse(null)

        fun headerValues(name: String): List<String> = headers.allValues(name)

        fun cookie(name: String): String? = headerValues("set-cookie")
            .mapNotNull { value -> parseCookieHeader(value.split(';').first())[name] }
            .firstOrNull()

        override fun toString(): String = "HTTP $status $body"
    }

    private companion object {
        fun encodeForm(form: Map<String, String>): String = form.entries.joinToString("&") {
            URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
        }
    }
}

/** A WebSocket dial through the JDK client, collecting text frames and the close reason. */
internal class WsSession(
    val webSocket: WebSocket,
    private val texts: BlockingQueue<String>,
    private val closeState: CompletableFuture<Closed>,
) {
    data class Closed(val code: Int, val reason: String)

    /** The next text frame, failing the test rather than hanging when none arrives. */
    fun nextText(timeoutMs: Long = 5_000): String =
        texts.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw AssertionError("no text frame arrived")

    fun awaitClose(timeoutMs: Long = 5_000): Closed = closeState.get(timeoutMs, TimeUnit.MILLISECONDS)

    fun send(text: String) {
        webSocket.sendText(text, true).join()
    }

    fun abort() = webSocket.abort()
}

/**
 * Dial `/api/ws` with an explicit subprotocol list. Throws [java.net.http.WebSocketHandshakeException]
 * when the gateway refuses the handshake outright (no matching route, 404).
 */
internal fun openSocket(
    gateway: FakeGateway,
    protocols: List<String>,
    path: String = "/api/ws",
    origin: String? = null,
): WsSession {
    val texts = LinkedBlockingQueue<String>()
    val closed = CompletableFuture<WsSession.Closed>()
    val listener = object : WebSocket.Listener {
        private val buffer = StringBuilder()

        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
            buffer.append(data)
            if (last) {
                texts.add(buffer.toString())
                buffer.setLength(0)
            }
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closed.complete(WsSession.Closed(statusCode, reason))
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            closed.completeExceptionally(error)
        }
    }
    val builder = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(10))
        .build()
        .newWebSocketBuilder()
    if (protocols.isNotEmpty()) builder.subprotocols(protocols.first(), *protocols.drop(1).toTypedArray())
    if (origin != null) builder.header("Origin", origin)
    val ws = builder.buildAsync(URI.create(gateway.origin.replace("http://", "ws://") + path), listener).join()
    return WsSession(ws, texts, closed)
}

/**
 * One hand-written HTTP/1.1 exchange, for headers the JDK client refuses to send — `Host` above
 * all. The response is read until the server closes, which keeps it simple at the price of
 * requiring `Connection: close`.
 */
internal class RawHttp(private val port: Int, private val host: String = "127.0.0.1") {

    data class RawResponse(val status: Int, val reason: String, val headers: List<Pair<String, String>>, val body: String) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
    }

    fun request(
        method: String,
        path: String,
        hostHeader: String?,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ): RawResponse {
        Socket(host, port).use { socket ->
            socket.soTimeout = 10_000
            val head = buildString {
                append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader ?: "$host:$port").append("\r\n")
                extraHeaders.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val raw = socket.getInputStream().readBytes().toString(Charsets.UTF_8)
            return parse(raw)
        }
    }

    private fun parse(raw: String): RawResponse {
        val split = raw.indexOf("\r\n\r\n")
        val head = if (split >= 0) raw.substring(0, split) else raw
        val body = if (split >= 0) raw.substring(split + 4) else ""
        val lines = head.split("\r\n")
        val statusLine = lines.firstOrNull().orEmpty().split(' ')
        val status = statusLine.getOrNull(1)?.toIntOrNull() ?: throw AssertionError("no status line in: $raw")
        val headers = lines.drop(1).mapNotNull { line ->
            val colon = line.indexOf(':')
            if (colon <= 0) null else line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }
        return RawResponse(status, statusLine.getOrNull(2).orEmpty(), headers, body)
    }
}

/**
 * A hand-written WebSocket client: opening handshake with arbitrary headers, then frame reads.
 * Only what the `4403` test needs — a close frame's code — plus enough to see a text frame if the
 * server sends one first.
 */
internal class RawWebSocket private constructor(
    private val socket: Socket,
    private val input: BufferedInputStream,
    val handshake: String,
) : AutoCloseable {

    data class WsFrame(val opcode: Int, val payload: String) {
        val closeCode: Int?
            get() = if (opcode == OPCODE_CLOSE && payload.length >= 2) {
                ((payload[0].code and 0xff) shl 8) or (payload[1].code and 0xff)
            } else {
                null
            }

        val closeReason: String
            get() = if (opcode == OPCODE_CLOSE && payload.length > 2) payload.substring(2) else ""
    }

    /** The next frame, or null at end of stream. */
    fun nextFrame(timeoutMs: Int = 10_000): WsFrame? {
        socket.soTimeout = timeoutMs
        val first = input.read()
        val second = input.read()
        if (first < 0 || second < 0) return null
        val opcode = first and 0x0f
        val masked = (second and 0x80) != 0
        var length = (second and 0x7f).toLong()
        if (length == 126L) {
            length = ((input.read() shl 8) or input.read()).toLong()
        } else if (length == 127L) {
            var value = 0L
            repeat(8) { value = (value shl 8) or input.read().toLong() }
            length = value
        }
        val mask = if (masked) readExactly(4) else null
        val payload = readExactly(length.toInt())
        if (mask != null) {
            for (index in payload.indices) {
                payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload.toString(Charsets.UTF_8))
    }

    /** Reads frames until a close frame arrives. */
    fun awaitClose(timeoutMs: Int = 10_000): WsFrame {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val frame = nextFrame((deadline - System.currentTimeMillis()).toInt().coerceAtLeast(1))
                ?: throw AssertionError("socket closed with no close frame")
            if (frame.opcode == OPCODE_CLOSE) return frame
        }
        throw AssertionError("no close frame within ${timeoutMs}ms")
    }

    private fun readExactly(count: Int): ByteArray {
        val buffer = ByteArray(count)
        var read = 0
        while (read < count) {
            val step = input.read(buffer, read, count - read)
            if (step < 0) throw AssertionError("stream ended mid-frame")
            read += step
        }
        return buffer
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        const val OPCODE_TEXT: Int = 0x1
        const val OPCODE_CLOSE: Int = 0x8

        fun open(
            port: Int,
            hostHeader: String?,
            protocols: String?,
            host: String = "127.0.0.1",
            path: String = "/api/ws",
            extraHeaders: List<Pair<String, String>> = emptyList(),
        ): RawWebSocket {
            val socket = Socket(host, port)
            socket.soTimeout = 10_000
            val key = Base64.getEncoder().encodeToString(ByteArray(16) { (it + 1).toByte() })
            val request = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader ?: "$host:$port").append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                if (protocols != null) append("Sec-WebSocket-Protocol: ").append(protocols).append("\r\n")
                extraHeaders.forEach { (name, value) -> append(name).append(": ").append(value).append("\r\n") }
                append("\r\n")
            }
            socket.getOutputStream().apply {
                write(request.toByteArray(Charsets.US_ASCII))
                flush()
            }
            val input = BufferedInputStream(socket.getInputStream())
            val handshake = readHeader(input)
            return RawWebSocket(socket, input, handshake)
        }

        private fun readHeader(input: InputStream): String {
            val builder = StringBuilder()
            var last4 = 0
            while (true) {
                val byte = input.read()
                if (byte < 0) break
                builder.append(byte.toChar())
                last4 = (last4 shl 8) or byte
                if (last4 == 0x0d0a0d0a) break
            }
            return builder.toString()
        }
    }
}
