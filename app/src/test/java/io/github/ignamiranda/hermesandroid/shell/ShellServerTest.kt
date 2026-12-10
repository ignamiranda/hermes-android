package io.github.ignamiranda.hermesandroid.shell

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/**
 * Behaviour of the shell's origin server against a small fixture bundle: the index document
 * carries the upstream `__HERMES_*` bootstrap script, a nested asset resolves with its content
 * type, and unknown client-side routes fall back to the SPA shell. No Android, no emulator.
 *
 * Uses [HttpURLConnection] and plain `Files.write`, not `java.net.http`/`Files.writeString`:
 * Android unit tests compile against `android.jar`, which has neither.
 */
class ShellServerTest {

    private lateinit var fixture: Path
    private lateinit var server: ShellServer
    private lateinit var base: String

    @Before
    fun setUp() {
        fixture = Files.createTempDirectory("hermes-webapp-fixture")
        Files.createDirectories(fixture.resolve("assets"))
        Files.createDirectories(fixture.resolve("nested/deep"))
        write(
            "index.html",
            """
            <!doctype html>
            <html lang="en">
              <head>
                <meta charset="UTF-8" />
                <title>Fixture Hermes</title>
                <script type="module" src="./assets/app.js"></script>
              </head>
              <body><div id="root"></div></body>
            </html>
            """.trimIndent(),
        )
        write("assets/app.js", "window.fixture = 'served';")
        write("nested/deep/style.css", "body { color: #111; }")
        write("hermes-build.json", "{\"product\":\"webapp\"}")

        server = ShellServer(DirectoryWebappBundle(fixture))
        val port = server.start()
        base = "http://127.0.0.1:$port"
    }

    @After
    fun tearDown() {
        server.stop()
        fixture.toFile().deleteRecursively()
    }

    @Test
    fun `root serves index html with injected boot globals`() {
        val response = get("/")

        assertEquals(200, response.status)
        assertTrue(
            "content type was ${response.contentType}",
            response.contentType.startsWith("text/html"),
        )
        val body = response.body
        assertTrue("fixture index should be served", body.contains("<title>Fixture Hermes</title>"))
        // The globals upstream's webapp host injects (web_server_dashboard._serve_index).
        assertTrue(body.contains("window.__HERMES_UI_SURFACE__=\"webapp\";"))
        assertTrue(body.contains("window.__HERMES_AUTH_REQUIRED__=false;"))
        assertTrue(body.contains("window.__HERMES_BASE_PATH__=\"\";"))
        assertTrue(body.contains("window.__HERMES_DASHBOARD_EMBEDDED_CHAT__=false;"))
        assertTrue(body.contains("window.__HERMES_DASHBOARD_PROFILE__=\"\";"))
        assertTrue(body.contains("window.__HERMES_INITIAL_PROFILE__=\"\";"))
        // The webapp surface withholds the session token; it is never published in the page.
        assertFalse(body.contains("__HERMES_SESSION_TOKEN__"))
        // Injected immediately before </head>, as upstream does; module scripts defer past it.
        assertTrue(body.indexOf("__HERMES_UI_SURFACE__") < body.indexOf("</head>"))
        assertTrue(body.contains("</script></head>"))
    }

    @Test
    fun `nested asset resolves from the bundle with its content type`() {
        val response = get("/nested/deep/style.css")

        assertEquals(200, response.status)
        assertEquals("body { color: #111; }", response.body)
        assertTrue(response.contentType.startsWith("text/css"))
    }

    @Test
    fun `hashed bundle asset is served as javascript and cached immutably`() {
        val response = get("/assets/app.js")

        assertEquals(200, response.status)
        assertEquals("window.fixture = 'served';", response.body)
        assertTrue(response.contentType.contains("javascript"))
        assertTrue(response.header("cache-control").contains("immutable"))
    }

    @Test
    fun `unknown client-side route falls back to index html`() {
        val response = get("/settings/machines/abc")

        assertEquals(200, response.status)
        assertTrue(response.body.contains("<title>Fixture Hermes</title>"))
        assertTrue(response.body.contains("window.__HERMES_UI_SURFACE__=\"webapp\";"))
    }

    @Test
    fun `unmatched api path is a json 404 not the spa`() {
        val response = get("/api/does-not-exist")

        assertEquals(404, response.status)
        assertTrue(response.contentType.contains("json"))
        assertFalse(response.body.contains("<html"))
    }

    @Test
    fun `missing static asset is a 404 not the spa`() {
        val response = get("/assets/missing.js")

        assertEquals(404, response.status)
        assertFalse(response.body.contains("<html"))
    }

    private fun write(relative: String, text: String) {
        Files.write(fixture.resolve(relative), text.toByteArray(Charsets.UTF_8))
    }

    private fun get(path: String): Response {
        val connection = URI.create(base + path).toURL().openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = 10_000
        connection.readTimeout = 10_000
        return try {
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            Response(
                status = status,
                contentType = connection.contentType.orEmpty(),
                cacheControl = connection.getHeaderField("cache-control").orEmpty(),
                body = stream.use { it.readBytes().toString(Charsets.UTF_8) },
            )
        } finally {
            connection.disconnect()
        }
    }

    private data class Response(
        val status: Int,
        val contentType: String,
        val cacheControl: String,
        val body: String,
    ) {
        fun header(name: String): String = if (name == "cache-control") cacheControl else ""
    }
}
