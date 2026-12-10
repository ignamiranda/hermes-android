package io.github.ignamiranda.hermesandroid.update

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The release check against recorded GitHub payloads served over a real loopback socket: the
 * three outcomes (newer, no newer release, check failed), a release with no APK asset, the 404
 * that is this repository's "nothing released yet" answer, and the no-throw guarantees.
 *
 * The payloads are the JSON fixtures under `src/test/resources/update/`; they are shaped like
 * `repos/ignamiranda/hermes-android/releases/latest` responses, including the asset list.
 */
class ReleaseCheckTest {

    private var server: FixtureServer? = null

    @After
    fun tearDown() {
        server?.close()
    }

    private fun fixture(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/update/$name")) { "missing fixture $name" }
            .bufferedReader()
            .use { it.readText() }

    private fun serve(status: Int, body: String?, delayMillis: Long = 0): FixtureServer =
        FixtureServer(status, body, delayMillis).also { server = it }

    private fun check(
        status: Int,
        body: String?,
        installed: String = "1.0.0.7",
        timeoutMillis: Long = 2_000,
        delayMillis: Long = 0,
    ): Pair<UpdateCheckResult, FixtureServer> {
        val fixtureServer = serve(status, body, delayMillis)
        val result = ReleaseCheck(
            client = ReleaseCheck.defaultClient(timeoutMillis),
            endpoint = "http://127.0.0.1:${fixtureServer.port}/releases/latest",
        ).checkBlocking(installed)
        return result to fixtureServer
    }

    @Test
    fun `a newer release is reported with its tag release page and apk asset`() {
        val (result, _) = check(200, fixture("release-newer.json"))

        assertTrue("expected a newer release, got $result", result is UpdateCheckResult.Newer)
        val release = (result as UpdateCheckResult.Newer).release
        assertEquals("v1.0.0.11", release.tag)
        assertEquals(AppVersion(1, 0, 0, 11), release.version)
        assertEquals(
            "https://github.com/ignamiranda/hermes-android/releases/tag/v1.0.0.11",
            release.htmlUrl,
        )
        assertEquals(
            "https://github.com/ignamiranda/hermes-android/releases/download/v1.0.0.11/hermes-android-1.0.0.11.apk",
            release.apkUrl,
        )
    }

    @Test
    fun `a newer release with no apk asset is still reported, with no apk url`() {
        val (result, _) = check(200, fixture("release-no-apk.json"))

        assertTrue("expected a newer release, got $result", result is UpdateCheckResult.Newer)
        val release = (result as UpdateCheckResult.Newer).release
        assertEquals("v1.0.0.12", release.tag)
        assertNull("the .sha256 asset is not an APK", release.apkUrl)
        assertEquals(
            "https://github.com/ignamiranda/hermes-android/releases/tag/v1.0.0.12",
            release.htmlUrl,
        )
    }

    @Test
    fun `a 404 is the no-release case, not a failure`() {
        // The repository has no release today and GitHub answers exactly this.
        val (result, _) = check(404, """{"message":"Not Found","status":"404"}""")

        assertEquals(UpdateCheckResult.NoNewerRelease, result)
    }

    @Test
    fun `the installed version is no newer release`() {
        val (result, _) = check(200, fixture("release-current.json"))

        assertEquals(UpdateCheckResult.NoNewerRelease, result)
    }

    @Test
    fun `an older release is no newer release`() {
        val (result, _) = check(200, fixture("release-older.json"))

        assertEquals(UpdateCheckResult.NoNewerRelease, result)
    }

    @Test
    fun `a draft release is never offered`() {
        val (result, _) = check(200, fixture("release-draft.json"))

        assertEquals(UpdateCheckResult.NoNewerRelease, result)
    }

    @Test
    fun `a server error is a check failure`() {
        val (result, _) = check(500, """{"message":"Internal Server Error"}""")

        assertEquals(UpdateCheckResult.CheckFailed, result)
    }

    @Test
    fun `an unreadable body is a check failure, not an exception`() {
        val malformed = "{ this is not json"
        assertEquals(UpdateCheckResult.CheckFailed, check(200, malformed).first)
        assertEquals(UpdateCheckResult.CheckFailed, check(200, "").first)
        assertEquals(UpdateCheckResult.CheckFailed, check(200, "<html>rate limited</html>").first)
    }

    @Test
    fun `a JSON body that is not a release is a check failure`() {
        val (result, _) = check(200, fixture("release-not-a-release.json"))

        assertEquals(UpdateCheckResult.CheckFailed, result)
    }

    @Test
    fun `an unparseable installed version fails without even asking GitHub`() {
        val (result, fixtureServer) = check(200, fixture("release-newer.json"), installed = "1.0.0")

        assertEquals(UpdateCheckResult.CheckFailed, result)
        assertEquals("no request should be sent when the local version is unknown", 0, fixtureServer.requestCount)
    }

    @Test
    fun `an unreachable host is a check failure, not a crash`() {
        val port = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }

        val result = ReleaseCheck(
            client = ReleaseCheck.defaultClient(2_000),
            endpoint = "http://127.0.0.1:$port/releases/latest",
        ).checkBlocking("1.0.0.7")

        assertEquals(UpdateCheckResult.CheckFailed, result)
    }

    @Test
    fun `a stalled host times out as a check failure instead of holding the launch`() {
        val startedAt = System.nanoTime()
        val (result, _) = check(200, fixture("release-newer.json"), timeoutMillis = 250, delayMillis = 2_000)
        val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000

        assertEquals(UpdateCheckResult.CheckFailed, result)
        assertTrue("check should give up well before the server answers, took ${elapsedMillis}ms", elapsedMillis < 1_500)
    }

    @Test
    fun `the request names the app and carries no credentials`() {
        val (_, fixtureServer) = check(200, fixture("release-newer.json"))

        val headers = fixtureServer.requestHeaders.single()
        val userAgent = headers["user-agent"]
        assertNotNull("GitHub requires a User-Agent", userAgent)
        assertTrue("User-Agent should name this app, was $userAgent", userAgent!!.startsWith("HermesAndroid-Unofficial"))
        assertFalse("the check must not send an Authorization header", headers.containsKey("authorization"))
        assertEquals("exactly one request per check, no retry loop", 1, fixtureServer.requestCount)
    }
}

/**
 * A real loopback HTTP server with no framework: accepts one request at a time, records the path
 * and headers, optionally stalls, then answers with the configured status and body.
 *
 * `java.net.ServerSocket` rather than `com.sun.net.httpserver` because Android unit tests compile
 * against `android.jar` with the JDK's classes hidden, so the `jdk.httpserver` module is absent
 * (the same reason `GatewayProbeTest` uses a socket).
 */
private class FixtureServer(
    private val status: Int,
    private val body: String?,
    private val delayMillis: Long = 0,
) : Closeable {

    val requestedPaths = CopyOnWriteArrayList<String>()
    val requestHeaders = CopyOnWriteArrayList<Map<String, String>>()
    val requestCount: Int get() = requestedPaths.size

    private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port: Int = socket.localPort

    private val thread = Thread(::serve, "update-fixture-server").apply {
        isDaemon = true
        start()
    }

    private fun serve() {
        while (!socket.isClosed) {
            try {
                socket.accept().use { connection ->
                    connection.soTimeout = 5_000
                    val input = connection.getInputStream().bufferedReader()
                    val requestLine = input.readLine() ?: return@use
                    requestedPaths += requestLine.split(' ').getOrElse(1) { "" }
                    val headers = LinkedHashMap<String, String>()
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                        val colon = header.indexOf(':')
                        if (colon > 0) {
                            headers[header.substring(0, colon).trim().lowercase()] = header.substring(colon + 1).trim()
                        }
                    }
                    requestHeaders += headers
                    if (delayMillis > 0) Thread.sleep(delayMillis)
                    val payload = (body ?: "").toByteArray()
                    val head = "HTTP/1.1 $status ${reason(status)}\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Connection: close\r\n\r\n"
                    connection.getOutputStream().apply {
                        write(head.toByteArray())
                        write(payload)
                        flush()
                    }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: IOException) {
                if (socket.isClosed) return
            }
        }
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    override fun close() {
        runCatching { socket.close() }
        runCatching { thread.interrupt() }
        runCatching { thread.join(TimeUnit.SECONDS.toMillis(2)) }
    }
}
