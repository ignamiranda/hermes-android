package io.github.ignamiranda.hermesandroid.gateway

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger

/**
 * A real loopback gateway for the device test: accepts HTTP/1.1 requests on 127.0.0.1 and answers
 * `/api/health` with 200. `android.jar` has no `com.sun.net.httpserver`, so the responder is a
 * plain `ServerSocket` loop — still a real socket, which is what the probe has to talk to.
 *
 * Written for `androidTest` and compiled, but NOT run in this environment (no emulator, no device).
 */
class LocalHealthGateway(private val status: Int = 200) : Closeable {

    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    private val served = AtomicInteger()
    private val thread = Thread(::serve, "local-health-gateway").apply {
        isDaemon = true
        start()
    }

    val port: Int = socket.localPort
    val baseUrl: String = "http://127.0.0.1:$port"

    /** How many requests the gateway has answered, so a retry loop would be visible. */
    val requestCount: Int
        get() = served.get()

    private fun serve() {
        while (!socket.isClosed) {
            try {
                socket.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val input = connection.getInputStream().bufferedReader()
                    input.readLine() ?: return@use
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                    }
                    val body = """{"status":"ok"}""".toByteArray()
                    val head = "HTTP/1.1 $status OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${body.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    connection.getOutputStream().apply {
                        write(head.toByteArray())
                        write(body)
                        flush()
                    }
                    served.incrementAndGet()
                }
            } catch (e: IOException) {
                if (socket.isClosed) return
            }
        }
    }

    override fun close() {
        runCatching { socket.close() }
        runCatching { thread.join(2_000) }
    }
}
