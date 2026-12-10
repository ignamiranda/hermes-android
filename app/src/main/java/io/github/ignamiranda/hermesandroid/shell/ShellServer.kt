package io.github.ignamiranda.hermesandroid.shell

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/**
 * The local-proxy shell's origin server: serves the bundled upstream webapp from 127.0.0.1 on an
 * ephemeral port, injects the `__HERMES_*` boot globals (see [BootGlobals]) into the index
 * document at serve time, and never patches the bundle itself.
 *
 * Route layout, in registration order (first match wins):
 *  1. `GET /`                  — injected index.html
 *  2. every [ShellRoute]       — later tickets add `/api`, `/api/ws`, auth routes here
 *  3. `GET /{path...}`         — a real bundle file if one exists, else SPA fallback to
 *                                index.html for client-side routes, 404 for static-asset paths
 *
 * Ticket 5/6 register their proxies via [extraRoutes] so they win over the catch-all. Do not
 * rewrite this file for a new route.
 */
class ShellServer(
    private val bundle: WebappBundle,
    private val bootGlobals: BootGlobals = BootGlobals(),
    private val extraRoutes: List<ShellRoute> = emptyList(),
    private val host: String = LOOPBACK,
    private val portChooser: () -> Int = ::chooseEphemeralPort,
    private val bindAttempts: Int = 8,
) {

    @Volatile
    private var engine: EmbeddedServer<*, *>? = null

    @Volatile
    var boundPort: Int = 0
        private set

    /** Starts the server and returns the bound port. Throws if every bind attempt failed. */
    @Synchronized
    fun start(): Int {
        check(engine == null) { "ShellServer is already running on $host:$boundPort" }
        var failure: Throwable? = null
        repeat(bindAttempts) { attempt ->
            val candidate = portChooser()
            require(candidate in 1..65535) { "portChooser returned $candidate" }
            val server = embeddedServer(
                factory = CIO,
                host = host,
                port = candidate,
                module = { installRoutes() },
            )
            try {
                server.start(wait = false)
                engine = server
                boundPort = candidate
                return candidate
            } catch (t: Throwable) {
                runCatching { server.stop(0, 0) }
                failure = t
                // The chosen port was taken between close and bind (or the engine failed to
                // start): pick another ephemeral port and try again.
                if (t !is IOException && t !is IllegalStateException && attempt == 0) {
                    throw IllegalStateException("ShellServer failed to start on $host", t)
                }
            }
        }
        throw IllegalStateException("ShellServer could not bind $host after $bindAttempts attempts", failure)
    }

    fun stop() {
        val running = engine ?: return
        engine = null
        boundPort = 0
        runCatching { running.stop(gracePeriodMillis = 500, timeoutMillis = 2_000) }
    }

    /** The loopback URL for a bundle-relative page path, e.g. `url("/")`. */
    fun url(path: String = "/"): String {
        check(boundPort != 0) { "ShellServer is not running" }
        val suffix = if (path.startsWith("/")) path else "/$path"
        return "http://$host:$boundPort$suffix"
    }

    private fun Application.installRoutes() {
        routing {
            get("/") { call.serveBundlePath("") }
            extraRoutes.forEach { it.install(this) }
            get("/{path...}") { call.serveBundlePath(call.segments()) }
        }
    }

    private fun ApplicationCall.segments(): String =
        parameters.getAll("path")?.joinToString("/") ?: ""

    private suspend fun ApplicationCall.serveBundlePath(raw: String) {
        val path = normalizePath(raw)
        if (path == null) {
            respondJson(HttpStatusCode.BadRequest, """{"error":"bad path"}""")
            return
        }
        // Upstream answers an unmatched /api/* with a real 404, not the SPA: a JSON client must
        // not receive index.html. The proxy routes of tickets 5-8 are registered before this.
        if (path == "api" || path.startsWith("api/")) {
            respondJson(HttpStatusCode.NotFound, """{"detail":"No such API endpoint: /$path"}""")
            return
        }
        val target = path.ifEmpty { INDEX }
        if (target == INDEX) {
            serveIndex()
            return
        }
        val bytes = bundle.open(target)?.use { it.readBytes() }
        if (bytes != null) {
            when {
                target in NO_STORE_FILES ->
                    response.header(HttpHeaders.CacheControl, NO_STORE)
                target.startsWith("assets/") || target.startsWith("ds-assets/") ->
                    response.header(HttpHeaders.CacheControl, IMMUTABLE)
            }
            respondBytes(bytes, ContentType.parse(MimeTypes.forPath(target)))
            return
        }
        // A miss under a static-asset prefix is a missing file, never a client-side route:
        // answering HTML to a script/font request breaks the page silently (upstream
        // web_server_static_assets.is_static_asset_path draws the same line).
        if (isStaticAssetPath(target)) {
            respondJson(HttpStatusCode.NotFound, """{"error":"not found"}""")
        } else {
            serveIndex()
        }
    }

    private suspend fun ApplicationCall.serveIndex() {
        val html = bundle.readText(INDEX)
        if (html == null) {
            respondJson(HttpStatusCode.NotFound, """{"error":"The bundled webapp is missing index.html"}""")
            return
        }
        response.header(HttpHeaders.CacheControl, NO_STORE)
        respondText(
            injectBootGlobals(html),
            ContentType.Text.Html.withCharset(Charsets.UTF_8),
        )
    }

    /** Splices the bootstrap script in before `</head>`, exactly where upstream puts it. */
    internal fun injectBootGlobals(html: String): String {
        val script = bootGlobals.bootstrapScript()
        val head = html.indexOf("</head>", ignoreCase = true)
        return if (head >= 0) {
            html.substring(0, head) + script + html.substring(head)
        } else {
            // The upstream bundle always has a head; a fixture without one still gets the globals.
            script + html
        }
    }

    private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: String) {
        response.header(HttpHeaders.CacheControl, NO_STORE)
        respondText(body, ContentType.Application.Json, status)
    }

    companion object {
        const val LOOPBACK: String = "127.0.0.1"
        private const val INDEX = "index.html"
        private const val NO_STORE = "no-store, no-cache, must-revalidate"
        private const val IMMUTABLE = "public, max-age=31536000, immutable"
        private val NO_STORE_FILES = setOf("notification-worker.js")
        private val STATIC_PREFIXES = listOf("assets/", "ds-assets/", "fonts/", "fonts-terminal/")
        private val STATIC_ROOT_FILES = setOf("apple-touch-icon.png", "favicon.ico", "notification-worker.js")

        /**
         * Picks a free loopback port by binding port 0 and closing again. There is an inherent
         * race between this close and Ktor's bind; [ShellServer.start] retries with a fresh port.
         */
        fun chooseEphemeralPort(): Int =
            ServerSocket(0, 50, InetAddress.getByName(LOOPBACK)).use { it.localPort }

        internal fun isStaticAssetPath(path: String): Boolean =
            path in STATIC_ROOT_FILES || STATIC_PREFIXES.any { path.startsWith(it) }

        /**
         * Bundle-relative, slash-separated path, or null when it tries to escape the bundle.
         * Ktor has already percent-decoded the segments, so `%2e%2e` arrives as `..` here.
         */
        internal fun normalizePath(raw: String): String? {
            if (raw.contains('\\') || raw.contains('\u0000')) return null
            val segments = raw.split('/').filter { it.isNotEmpty() && it != "." }
            if (segments.any { it == ".." }) return null
            val path = segments.joinToString("/")
            if (path.length > 4096) return null
            return path
        }
    }
}
