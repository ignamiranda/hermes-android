package io.github.ignamiranda.hermesandroid.gateway

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The probe against a real local socket, never a mock: a one-connection-at-a-time HTTP responder
 * on 127.0.0.1 that records the requested path and answers `/api/health` with the status each case
 * needs — 200, 401, 503 — plus a closed port and a gateway that never answers.
 *
 * The responder speaks HTTP over `java.net.ServerSocket` rather than `com.sun.net.httpserver`
 * because Android unit tests are compiled against `android.jar` with the JDK's own classes hidden
 * (`-no-jdk`), so the `jdk.httpserver` module is not on the compile classpath; the socket below is
 * a real loopback socket either way.
 */
class GatewayProbeTest {

    private var server: LocalHttpResponder? = null

    @After
    fun tearDown() {
        server?.close()
    }

    private fun gateway(port: Int, prefix: String = ""): GatewayUrl {
        val parsed = GatewayUrl.parse("http://127.0.0.1:$port$prefix")
        assertTrue("test gateway should parse, got $parsed", parsed is GatewayUrlResult.Valid)
        return (parsed as GatewayUrlResult.Valid).url
    }

    @Test
    fun `a 200 from api health is reachable`() {
        val responder = LocalHttpResponder(status = 200).also { server = it }
        val result = GatewayProbe().probeBlocking(gateway(responder.port))

        assertTrue("expected reachable, got $result", result.reachable)
        assertEquals(200, result.httpStatus)
        assertNull(result.failure)
        assertNull(result.failureMessage)
        assertEquals(listOf("/api/health"), responder.requestedPaths)
    }

    @Test
    fun `a 401 means the gateway is up and asking for auth, so it is reachable`() {
        val responder = LocalHttpResponder(status = 401).also { server = it }
        val result = GatewayProbe().probeBlocking(gateway(responder.port))

        assertTrue("expected reachable, got $result", result.reachable)
        assertEquals(401, result.httpStatus)
        assertNull(result.failure)
    }

    @Test
    fun `a 503 is unreachable and reports the status`() {
        val responder = LocalHttpResponder(status = 503).also { server = it }
        val result = GatewayProbe(GatewayProbe.defaultClient(2_000)).probeBlocking(gateway(responder.port))

        assertEquals(false, result.reachable)
        assertEquals(503, result.httpStatus)
        assertEquals(ProbeFailure.HTTP_STATUS, result.failure)
        assertEquals("one request per probe, no retry loop", 1, responder.requestedPaths.size)
    }

    @Test
    fun `the health path joins onto a gateway with a path prefix`() {
        val responder = LocalHttpResponder(status = 200).also { server = it }
        GatewayProbe().probeBlocking(gateway(responder.port, prefix = "/hermes"))

        assertEquals(listOf("/hermes/api/health"), responder.requestedPaths)
    }

    @Test
    fun `a closed port is unreachable as refused`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        val result = GatewayProbe(GatewayProbe.defaultClient(2_000)).probeBlocking(gateway(port))

        assertEquals(false, result.reachable)
        assertNull(result.httpStatus)
        assertEquals(ProbeFailure.REFUSED, result.failure)
        assertEquals(ProbeFailure.REFUSED.message, result.failureMessage)
    }

    @Test
    fun `a gateway that never answers times out instead of hanging`() {
        val responder = LocalHttpResponder(status = 200, delayMillis = 2_000).also { server = it }

        val startedAt = System.nanoTime()
        val result = GatewayProbe(GatewayProbe.defaultClient(250)).probeBlocking(gateway(responder.port))
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(false, result.reachable)
        assertEquals(ProbeFailure.TIMEOUT, result.failure)
        assertTrue(
            "probe should give up well before the responder answers, took ${elapsedMillis}ms",
            elapsedMillis < 1_500,
        )
    }

    @Test
    fun `health status classification is explicit`() {
        assertTrue(GatewayProbe.isHealthyStatus(200))
        assertTrue(GatewayProbe.isHealthyStatus(204))
        assertTrue(GatewayProbe.isHealthyStatus(401))
        assertTrue(GatewayProbe.isHealthyStatus(403))
        assertEquals(false, GatewayProbe.isHealthyStatus(404))
        assertEquals(false, GatewayProbe.isHealthyStatus(500))
    }
}

/**
 * A real loopback HTTP server with no framework: accepts one request at a time, records the path,
 * optionally stalls, then answers with the configured status and a small JSON body.
 */
private class LocalHttpResponder(
    private val status: Int,
    private val delayMillis: Long = 0,
) : Closeable {

    val requestedPaths = CopyOnWriteArrayList<String>()
    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val stopping = CountDownLatch(1)

    val port: Int = socket.localPort

    private val thread = Thread(::serve, "test-http-responder").apply {
        isDaemon = true
        start()
    }

    private fun serve() {
        while (!socket.isClosed && stopping.count > 0L) {
            try {
                socket.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val input = connection.getInputStream().bufferedReader()
                    val requestLine = input.readLine() ?: return@use
                    requestedPaths += requestLine.split(' ').getOrElse(1) { "" }
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                    }
                    if (delayMillis > 0) Thread.sleep(delayMillis)
                    val body = """{"status":"ok"}""".toByteArray()
                    val head = "HTTP/1.1 $status ${reason(status)}\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    connection.getOutputStream().apply {
                        write(head.toByteArray())
                        write(body)
                        flush()
                    }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: IOException) {
                if (socket.isClosed || stopping.count == 0L) return
            }
        }
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    override fun close() {
        stopping.countDown()
        runCatching { socket.close() }
        runCatching { thread.interrupt() }
        runCatching { thread.join(TimeUnit.SECONDS.toMillis(2)) }
    }
}
