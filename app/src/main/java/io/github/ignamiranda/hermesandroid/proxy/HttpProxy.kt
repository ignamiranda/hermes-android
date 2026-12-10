package io.github.ignamiranda.hermesandroid.proxy

import android.content.Context
import android.content.res.AssetManager
import io.github.ignamiranda.hermesandroid.gateway.GatewayPrefs
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.shell.ShellRoute
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.request.uri
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.route
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/**
 * The REST proxy: the bundled UI talks to its own origin, the shell answers, the home gateway
 * does the work.
 *
 * The upstream webapp builds every REST URL as `window.location.origin + basePath + "/api/…"` and
 * throws for anything that leaves that origin (`apps/desktop/src/lib/browser-transport.ts:265-283`),
 * so the *only* way a page served from `http://127.0.0.1:<shell port>` can reach the user's gateway
 * is for that origin to answer the API surface itself. This route does exactly that, transparently:
 *
 *  - **Path and query are forwarded untouched** (`/api/fs/download?path=…` stays that path), so the
 *    page's own routing, `?profile=` scoping and path-bound download tickets keep working.
 *  - **`Host` and `Origin` are rewritten to the gateway's own.** A stock gateway answers `400` to
 *    any other `Host` (`hermes_cli/web_server.py:395-413`) and trusts only its own loopback origin,
 *    port included, for CORS (`:589-603`). `Referer` is re-rooted for the same reason: it is another
 *    "where did this come from" value the gateway may look at.
 *  - **Credentials go both ways untouched.** `X-Hermes-Session-Token`, `Authorization`, `Cookie`
 *    are ordinary forwarded headers; every `Set-Cookie` on the way back is relayed verbatim,
 *    because sign-in (ticket 7) is the gateway's own flow and the shell stores no credentials.
 *  - **Status codes are preserved exactly.** A `401`/`403` must reach the page as itself: the
 *    webapp's auth handling branches on them (`browser-transport.ts:359-362`).
 *  - **Bodies stream.** Requests are written from the incoming channel as they arrive; responses
 *    are copied to the page in [COPY_BUFFER_BYTES] chunks and flushed, so a 20 MB file download does
 *    not become a 20 MB byte array on a phone.
 *  - **Redirects are relayed, never followed** ([GatewayClient] explains why).
 *  - **`no-store` on everything proxied.** These payloads are per-session; the immutable cache
 *    belongs to the bundled assets, not here.
 *
 * Non-`/api` paths: the webapp also builds `/login`, `/auth/...` and `/webapp/...` origin-relative, and
 * they are deliberately outside `/api` upstream (`hermes_cli/web_routers/webapp.py:391-398`). They
 * are installed here for the same reason — without a route they would fall through to the shell's
 * SPA fallback and the page would receive `index.html` for a sign-in or handoff endpoint.
 *
 * When there is no saved gateway, or the gateway cannot be reached, the answer is a JSON error the
 * page can show ([ProxyError]); never `index.html`, because a JSON client parsing HTML is the
 * failure that looks like a gateway bug.
 */
class HttpProxy(
    private val client: GatewayClient,
    private val versionMismatch: VersionMismatch? = null,
    private val onVersionNotice: ((VersionNotice) -> Unit)? = null,
    /**
     * The shell's gateway credential (ticket 7): swaps the page's `X-Hermes-Session-Token` for the
     * bearer a gated gateway verifies. Null leaves the page's headers untouched.
     */
    private val credential: GatewayCredential? = null,
) : ShellRoute {

    /** Gateways whose bundle/gateway version has already been checked in this process. */
    private val versionChecked = CopyOnWriteArraySet<String>()

    /**
     * Installs the proxy in front of [io.github.ignamiranda.hermesandroid.shell.ShellServer]'s SPA
     * fallback. Constant first segments outrank that fallback, and `/api/ws` (a constant path) still
     * outranks `/api/{path...}`, so ticket 6's socket route keeps its own node.
     */
    override fun install(routing: Routing) {
        for (prefix in PROXIED_PREFIXES) {
            routing.route("$prefix/{path...}") { handle { forward(call) } }
            routing.route(prefix) { handle { forward(call) } }
        }
        routing.route(LOGIN_PATH) { handle { forward(call) } }
    }

    private suspend fun forward(call: ApplicationCall) {
        // A socket upgrade is ticket 6's route; reaching here means it is not installed. Answer a
        // JSON error instead of half-forwarding a handshake that OkHttp cannot complete.
        if (isUpgrade(call)) {
            respondError(
                call, HttpStatusCode.NotImplemented, ProxyError.WEBSOCKET_UNAVAILABLE,
                "The WebSocket proxy is not installed in this build; open the app's socket support.",
            )
            return
        }

        val gateway = client.gateway()
        if (gateway == null) {
            respondError(
                call, HttpStatusCode.ServiceUnavailable, ProxyError.GATEWAY_NOT_CONFIGURED,
                "No home gateway is saved yet. Set your gateway address in the app, then try again.",
            )
            return
        }

        val uri = call.request.uri
        if (!uri.startsWith("/")) {
            respondError(
                call, HttpStatusCode.BadRequest, ProxyError.BAD_REQUEST,
                "The request URI could not be forwarded: it is not an origin-relative path.",
            )
            return
        }

        val request = try {
            // Off the event loop: the credential may refresh a token, which is a network call.
            withContext(Dispatchers.IO) { buildRequest(call, gateway, uri) }
        } catch (e: IllegalArgumentException) {
            // OkHttp refuses a URL it cannot parse; that is the page's request, not the gateway's.
            respondError(
                call, HttpStatusCode.BadRequest, ProxyError.BAD_REQUEST,
                "The request URL could not be built: " + (e.message ?: "malformed path or query."),
            )
            return
        }

        val response = try {
            // The gateway leg blocks; keep it off the server's event loop. The response body stays
            // bound to the connection and is streamed by [relay] afterwards.
            withContext(Dispatchers.IO) { client.http.newCall(request).execute() }
        } catch (e: IOException) {
            respondError(
                call, HttpStatusCode.BadGateway, ProxyError.GATEWAY_UNREACHABLE,
                "Could not reach your home gateway at " + gateway.baseUrl + ": " +
                    (e.message ?: e.javaClass.simpleName),
            )
            return
        }

        response.use { relay(call, it) }
        checkVersionLater(gateway)
    }

    // --- upstream leg -----------------------------------------------------------------------------

    private fun buildRequest(call: ApplicationCall, gateway: GatewayUrl, uri: String): Request {
        val builder = Request.Builder().url(gateway.baseUrl + uri)

        // The two headers the gateway judges. Its Host guard rejects anything but its own bound
        // hostname, and its CORS layer trusts only its own origin — neither is what the page sent.
        builder.header(HttpHeaders.Host, client.hostHeader(gateway))
        call.request.headers[ORIGIN]?.let { builder.header(ORIGIN, client.originOf(gateway)) }
        call.request.headers[REFERER]?.let { builder.header(REFERER, rerootReferer(it, gateway)) }

        for ((name, values) in call.request.headers.entries()) {
            if (name.lowercase() in DROPPED_REQUEST_HEADERS) continue
            for (value in values) builder.addHeader(name, value)
        }

        // The page's credential header belongs to its origin, not the gateway's token namespace;
        // the shell's own bearer replaces it (or nothing does, and the gateway answers 401).
        credential?.applyTo(builder)

        attachBody(call, builder)
        return builder.build()
    }

    /**
     * Streams the incoming body to the gateway as it arrives, keeping the length when the page sent
     * one and falling back to chunked when it did not. `GET`/`HEAD` carry no body: OkHttp refuses
     * one, and inventing it would change the request the webapp made.
     */
    private fun attachBody(call: ApplicationCall, builder: Request.Builder) {
        val method = call.request.httpMethod
        if (method == HttpMethod.Get || method == HttpMethod.Head) return

        val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: -1L
        val chunked = call.request.headers[HttpHeaders.TransferEncoding]
            ?.contains("chunked", ignoreCase = true) == true
        val mediaType = call.request.headers[HttpHeaders.ContentType]?.toMediaTypeOrNull()

        if (contentLength <= 0L && !chunked) {
            builder.method(method.value, ByteArray(0).toRequestBody(mediaType))
            return
        }
        builder.method(
            method.value,
            StreamingRequestBody(call.request.receiveChannel().toInputStream(), contentLength, mediaType),
        )
    }

    private fun rerootReferer(value: String, gateway: GatewayUrl): String {
        val origin = client.originOf(gateway)
        val parsed = runCatching { java.net.URI(value) }.getOrNull() ?: return "$origin/"
        val path = parsed.rawPath?.ifEmpty { "/" } ?: "/"
        val query = parsed.rawQuery?.let { "?$it" }.orEmpty()
        return origin + path + query
    }

    // --- page leg ---------------------------------------------------------------------------------

    private suspend fun relay(call: ApplicationCall, response: Response) {
        val status = HttpStatusCode.fromValue(response.code)
        copyResponseHeaders(call, response)

        val body = response.body
        if (call.request.httpMethod == HttpMethod.Head || response.code == 204 ||
            response.code == 304 || body == null
        ) {
            call.respondOutputStream(status = status) { }
            return
        }
        // No Content-Type argument: the gateway's own header was copied above and stays the one the
        // page sees, while Ktor's chunked framing replaces the (now meaningless) Content-Length.
        call.respondOutputStream(status = status) { copyStreaming(body) }
    }

    private fun copyResponseHeaders(call: ApplicationCall, response: Response) {
        call.response.headers.append(HttpHeaders.CacheControl, NO_STORE)
        for (name in response.headers.names()) {
            if (name.lowercase() in DROPPED_RESPONSE_HEADERS) continue
            // values(): a response may carry several Set-Cookie lines and the page needs all of them.
            for (value in response.headers.values(name)) call.response.headers.append(name, value)
        }
    }

    private suspend fun OutputStream.copyStreaming(body: ResponseBody) {
        body.byteStream().use { input ->
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                write(buffer, 0, read)
                // Flush per chunk: a download should start appearing before it has finished.
                flush()
            }
        }
    }

    // --- errors and the version notice ------------------------------------------------------------

    private suspend fun respondError(
        call: ApplicationCall,
        status: HttpStatusCode,
        error: String,
        detail: String,
    ) {
        call.response.headers.append(HttpHeaders.CacheControl, NO_STORE)
        call.respondText(ProxyJson.error(error, detail), ContentType.Application.Json, status)
    }

    private fun isUpgrade(call: ApplicationCall): Boolean =
        call.request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true ||
            call.request.headers[HttpHeaders.Connection]?.contains("upgrade", ignoreCase = true) == true

    /**
     * Fires the bundle/gateway version comparison once per gateway, **after** the response the page
     * asked for has been written, on its own thread. Nothing waits on it and nothing reads its
     * result to decide an answer: a mismatch is a notice, not a gate.
     */
    private fun checkVersionLater(gateway: GatewayUrl) {
        val check = versionMismatch ?: return
        if (!versionChecked.add(gateway.baseUrl)) return
        VERSION_CHECKS.execute {
            val outcome = runCatching { check.check(gateway) }.getOrNull() ?: return@execute
            if (outcome is VersionOutcome.Warned) {
                runCatching { onVersionNotice?.invoke(outcome.notice) }
            }
        }
    }

    companion object {
        /** The REST surface the webapp builds against its own origin. */
        val PROXIED_PREFIXES: List<String> = listOf("/api", "/auth", "/webapp")

        /** The one origin-relative path outside those prefixes (`dashboard_auth/routes.py:273-280`). */
        const val LOGIN_PATH: String = "/login"

        private const val ORIGIN = "Origin"
        private const val REFERER = "Referer"
        private const val NO_STORE = "no-store"

        /** Copy size for both directions; large enough to be cheap, small enough to stay bounded. */
        const val COPY_BUFFER_BYTES: Int = 64 * 1024

        /**
         * Dropped on the upstream leg. Framing and connection headers belong to each hop (the body
         * is re-framed here), `Accept-Encoding` is dropped so OkHttp negotiates gzip and hands back a
         * decoded stream instead of a compressed one we would have to relay byte-for-byte.
         */
        private val DROPPED_REQUEST_HEADERS = setOf(
            "host", "origin", "referer",
            "content-length", "content-type", "transfer-encoding",
            "connection", "keep-alive", "proxy-connection", "proxy-authorization", "proxy-authenticate",
            "te", "trailer", "upgrade", "accept-encoding", "expect", "http2-settings",
        )

        /**
         * Dropped on the way back. `Set-Cookie` is not in this set and neither is anything else the
         * page may read; only the hop's own framing and the gateway's cache directive (replaced by
         * [NO_STORE]) go.
         */
        private val DROPPED_RESPONSE_HEADERS = setOf(
            "content-length", "transfer-encoding",
            "connection", "keep-alive", "proxy-connection", "proxy-authenticate", "te", "trailer",
            "upgrade", "cache-control",
        )

        /** One background thread for the once-per-gateway version check; daemon, shared. */
        private val VERSION_CHECKS = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "hermes-version-check").apply { isDaemon = true }
        }

        /**
         * The app's proxy: the saved gateway from `hermes_gateway`, the version notice from
         * `hermes_version_notice`, and the bundled release resolved from the staged bundle's
         * `release-info.json` (else the app's own version name).
         */
        fun forApp(
            context: Context,
            assets: AssetManager,
            onVersionNotice: (VersionNotice) -> Unit,
            credential: GatewayCredential? = null,
        ): HttpProxy {
            val client = GatewayClient(GatewayPrefs.store(context))
            val bundled = BundledVersionReader.read(
                openAsset = { name -> runCatching { assets.open(name) }.getOrNull() },
                versionName = installedVersionName(context),
            )
            return HttpProxy(
                client = client,
                versionMismatch = VersionMismatch(client, bundled, VersionNoticeFlags.store(context)),
                onVersionNotice = onVersionNotice,
                credential = credential,
            )
        }

        /**
         * The installed `versionName`, which by `docs/release.md` is `<bundled Hermes version>.<shell
         * revision>`. This is the string `BuildConfig.VERSION_NAME` would carry; AGP 8.13 does not
         * generate `BuildConfig` unless a build asks for it, and the package manager reports the very
         * same value at runtime, so no build-file switch is needed for it.
         */
        private fun installedVersionName(context: Context): String? = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull()
    }
}

/** The `error` codes of a proxied failure: stable strings a page may branch on. */
object ProxyError {
    const val GATEWAY_NOT_CONFIGURED: String = "gateway_not_configured"
    const val GATEWAY_UNREACHABLE: String = "gateway_unreachable"
    const val WEBSOCKET_UNAVAILABLE: String = "websocket_proxy_unavailable"
    const val BAD_REQUEST: String = "bad_request"
}

/**
 * A request body that is written to OkHttp's sink as it is read from the page, not buffered first.
 *
 * `isOneShot` is the honest answer — the source is a live channel and cannot be replayed — so OkHttp
 * will not silently retry a half-sent upload. `contentLength()` of `-1` makes it chunked, which is
 * what a page request without a length turns into.
 */
private class StreamingRequestBody(
    private val input: InputStream,
    private val length: Long,
    private val mediaType: okhttp3.MediaType?,
) : RequestBody() {

    override fun contentType(): okhttp3.MediaType? = mediaType

    override fun contentLength(): Long = length

    override fun isOneShot(): Boolean = true

    override fun writeTo(sink: BufferedSink) {
        input.use { stream ->
            val buffer = ByteArray(HttpProxy.COPY_BUFFER_BYTES)
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                sink.write(buffer, 0, read)
            }
        }
    }
}

/**
 * The little JSON this package needs: reading one string field from a gateway payload, and writing
 * the small error bodies. No serializer is on the classpath for the JVM tests, and these payloads
 * are two keys wide by construction — a hand-rolled scanner that fails closed is smaller than a
 * dependency.
 */
internal object ProxyJson {

    /** The string value of [key] in [json], or `null` when it is absent, `null`, or not a string. */
    fun string(json: String, key: String): String? {
        val marker = "\"" + key + "\""
        var from = json.indexOf(marker)
        while (from >= 0) {
            var index = from + marker.length
            while (index < json.length && json[index].isWhitespace()) index++
            if (index < json.length && json[index] == ':') {
                index++
                while (index < json.length && json[index].isWhitespace()) index++
                if (index < json.length && json[index] == '"') return readString(json, index + 1)
                return null
            }
            from = json.indexOf(marker, from + marker.length)
        }
        return null
    }

    private fun readString(json: String, start: Int): String? {
        val out = StringBuilder()
        var index = start
        while (index < json.length) {
            when (val ch = json[index]) {
                '"' -> return out.toString()
                '\\' -> {
                    index++
                    if (index >= json.length) return null
                    when (val escape = json[index]) {
                        '"', '\\', '/' -> out.append(escape)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (index + 4 >= json.length) return null
                            val code = json.substring(index + 1, index + 5).toIntOrNull(16) ?: return null
                            out.append(code.toChar())
                            index += 4
                        }
                        else -> return null
                    }
                }
                else -> out.append(ch)
            }
            index++
        }
        return null
    }

    /** `{"error": "...", "detail": "..."}` with both values escaped. */
    fun error(error: String, detail: String): String =
        "{\"error\":" + quote(error) + ",\"detail\":" + quote(detail) + "}"

    fun quote(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch < ' ' -> append("\\u").append(String.format("%04x", ch.code))
                else -> append(ch)
            }
        }
        append('"')
    }
}
