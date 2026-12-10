package io.github.ignamiranda.hermesandroid.proxy

import android.content.Context
import io.github.ignamiranda.hermesandroid.gateway.GatewayPrefs
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.shell.ShellRoute
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.request.uri
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.application
import io.ktor.server.routing.route
import io.ktor.server.websocket.WebSocketUpgrade
import io.ktor.server.websocket.WebSockets
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * The WebSocket proxy: the bundled UI dials its own origin, the shell relays every frame to the home
 * gateway, and the gateway stays the only thing that authenticates, streams and reconnects.
 *
 * The page cannot dial the gateway directly. Its socket URL is built from `window.location.origin`
 * (`apps/desktop/src/api/canonical-protocol.ts:12-22`), the gateway's Host guard rejects a foreign
 * `Host` and closes `4403` on a foreign `Origin` (`hermes_cli/web_server_boundary.py:108-134`,
 * `:288-324`), and its tickets are single-use and minted per dial
 * (`dashboard_auth/ws_tickets.py:20-21`). So `/api/ws` is answered here and re-dialled upstream:
 *
 *  - **`Sec-WebSocket-Protocol` is relayed verbatim, never rebuilt.** The webapp puts its one-use
 *    ticket in the subprotocol pair `hermes-gateway-v1` + `hermes-gateway-ticket.<ticket>`
 *    (`canonical-protocol.ts:12-22`), and a stock gateway refuses a handshake that does not offer
 *    both or that names the ticket twice (`web_server_boundary.py:182-203`). The raw request header
 *    is read and copied as one string, so a client that used `?ticket=`/`?token=` instead keeps
 *    working too. On the way back the browser is told `hermes-gateway-v1` when it offered it —
 *    the only protocol a stock gateway ever echoes (`web_server_chat.py:415-420`).
 *  - **Only the handshake headers the gateway needs are rewritten**: `Host` becomes the gateway's
 *    authority and `Origin` its origin, exactly as [HttpProxy] does; `Cookie`, `Authorization`,
 *    `X-Hermes-Session-Token` and the query string go through untouched. The shell holds no
 *    credential and makes no decision about one: a `4401`, `4403` or `4408` from the gateway is
 *    relayed as a close code and the page's own sign-in flow takes it from there.
 *  - **Frames are copied, not decoded.** A text frame is relayed as text, a binary frame as the same
 *    bytes; nothing here parses JSON, re-encodes a payload or knows what a session is.
 *  - **Teardown is symmetric and one-way**. Whichever leg ends first, the other ends too, and the
 *    gateway's close code is the one the browser sees. There is deliberately **no retry, no
 *    reconnect and no replay** in the shell: the webapp owns reconnection (it mints a fresh ticket
 *    before every dial), and a second reconnect loop here would multiply every outage.
 *  - **Buffering is bounded.** The browser leg caps a frame at [MAX_FRAME_BYTES]; frames waiting for
 *    the browser sit in a [QUEUE_MESSAGES]-message channel (a full queue closes the socket with
 *    `1013` instead of growing); the gateway leg is bounded by OkHttp's own 16 MiB write queue,
 *    which fails the socket rather than buffering without limit.
 */
class WebSocketProxy(
    private val client: GatewayClient,
) : ShellRoute {

    /**
     * Installs `GET /api/ws`. The path is constant, so it outranks [HttpProxy]'s `/api/{path...}`
     * node regardless of registration order and a socket never reaches the REST forwarder.
     *
     * [WebSockets] is installed for the one thing [WebSocketUpgrade] gets from it: the frame-size
     * limit and masking flag for the session. The route is a plain handler rather than Ktor's
     * `webSocket()` DSL because that DSL only matches — and only echoes — protocols it declares,
     * and this proxy must accept whatever set the page offered.
     */
    override fun install(routing: Routing) {
        routing.application.install(WebSockets) { maxFrameSize = MAX_FRAME_BYTES }
        routing.route(SOCKET_PATH) { handle { serve(call) } }
    }

    private suspend fun serve(call: ApplicationCall) {
        // Same order as HttpProxy: no gateway is a JSON answer the page can show, never index.html.
        val gateway = client.gateway()
        if (gateway == null) {
            respondError(
                call, HttpStatusCode.ServiceUnavailable, ProxyError.GATEWAY_NOT_CONFIGURED,
                "No home gateway is saved yet. Set your gateway address in the app, then try again.",
            )
            return
        }

        if (!isUpgrade(call)) {
            respondError(
                call, HttpStatusCode.BadRequest, ProxyError.BAD_REQUEST,
                "/api/ws is a WebSocket endpoint; this request did not ask to upgrade.",
            )
            return
        }

        val uri = call.request.uri
        if (!uri.startsWith("/")) {
            respondError(
                call, HttpStatusCode.BadRequest, ProxyError.BAD_REQUEST,
                "The socket URI could not be forwarded: it is not an origin-relative path.",
            )
            return
        }

        val request = try {
            upstreamRequest(call, gateway, uri)
        } catch (e: IllegalArgumentException) {
            respondError(
                call, HttpStatusCode.BadRequest, ProxyError.BAD_REQUEST,
                "The socket URL could not be built: " + (e.message ?: "malformed path or query."),
            )
            return
        }

        // The browser is answered before the gateway leg is up: a bad ticket or a host refusal must
        // reach the page as a *close code*, which is only possible once its own socket is open.
        val echo = GATEWAY_PROTOCOL.takeIf { offeredProtocols(call).contains(it) }
        val relay: suspend WebSocketSession.() -> Unit = { bridge(this, request) }
        call.respond(WebSocketUpgrade(call, echo, installExtensions = false, handle = relay))
    }

    // --- upstream leg -------------------------------------------------------------------------------

    /**
     * The handshake the gateway receives. `Host` and `Origin` are the gateway's own — the only two
     * values a stock gateway judges (`HttpProxy` explains both) — and the handshake's credential
     * headers are copied byte for byte.
     *
     * Deliberately an allowlist: a browser also sends `Sec-WebSocket-Key`, `-Version` and
     * `-Extensions`, and OkHttp generates its own for each dial (it refuses a caller-supplied
     * `Sec-WebSocket-Extensions` outright), so forwarding them would corrupt or fail the handshake.
     */
    private fun upstreamRequest(call: ApplicationCall, gateway: GatewayUrl, uri: String): Request {
        val builder = Request.Builder().url(gateway.baseUrl + uri)
        builder.header(HttpHeaders.Host, client.hostHeader(gateway))
        call.request.headers[ORIGIN]?.let { builder.header(ORIGIN, client.originOf(gateway)) }
        for ((name, values) in call.request.headers.entries()) {
            if (name.lowercase() !in FORWARDED_REQUEST_HEADERS) continue
            for (value in values) builder.header(name, value)
        }
        return builder.build()
    }

    // --- relaying -----------------------------------------------------------------------------------

    /**
     * Relays until either leg ends, then ends the other. Exactly two pumps run per socket and
     * nothing here redials: when the gateway closes, [finished] completes with its close code and
     * this function returns, which is the whole of the shell's "reconnect" story.
     */
    private suspend fun bridge(browser: WebSocketSession, request: Request) {
        val inbound = Channel<FromGateway>(capacity = QUEUE_MESSAGES)
        val finished = CompletableDeferred<CloseReason?>()
        val upstream = client.http.newWebSocket(request, GatewayListener(inbound, finished))
        try {
            coroutineScope {
                val toBrowser = launch { pumpToBrowser(browser, inbound, finished) }
                val toGateway = launch { pumpToGateway(browser, upstream, finished) }
                val reason = finished.await()
                toBrowser.cancel()
                toGateway.cancel()
                closeBrowser(browser, reason)
                closeGateway(upstream, reason)
                toBrowser.join()
                toGateway.join()
            }
        } catch (t: Throwable) {
            // A cancelled call or a broken browser frame must not leave the gateway leg open.
            upstream.cancel()
            throw t
        } finally {
            inbound.close()
        }
    }

    /** Browser → gateway until the page closes, the gateway refuses a send, or the socket dies. */
    private suspend fun pumpToGateway(
        browser: WebSocketSession,
        upstream: WebSocket,
        finished: CompletableDeferred<CloseReason?>,
    ) {
        try {
            for (frame in browser.incoming) {
                when (frame) {
                    is Frame.Text -> if (!upstream.send(frame.readText())) break
                    is Frame.Binary -> if (!upstream.send(frame.readBytes().toByteString())) break
                    // The raw session does not answer pings for us, and a browser may probe.
                    is Frame.Ping -> browser.send(Frame.Pong(frame.data))
                    is Frame.Close -> {
                        finished.complete(frame.readReason())
                        break
                    }
                    is Frame.Pong -> Unit
                }
            }
        } finally {
            finished.complete(null)
        }
    }

    /**
     * Gateway → browser. Frames are written in arrival order, and a gateway close is the last thing
     * in that order — a close never overtakes data the gateway already sent. A full queue is a slow
     * page, not a reason to buffer without limit.
     */
    private suspend fun pumpToBrowser(
        browser: WebSocketSession,
        inbound: Channel<FromGateway>,
        finished: CompletableDeferred<CloseReason?>,
    ) {
        try {
            for (message in inbound) {
                when (message) {
                    is FromGateway.Text -> browser.send(Frame.Text(message.text))
                    is FromGateway.Binary -> browser.send(Frame.Binary(true, message.bytes.toByteArray()))
                    is FromGateway.Closed -> {
                        finished.complete(closeReasonFor(message.code, message.reason))
                        break
                    }
                }
            }
        } finally {
            finished.complete(null)
        }
    }

    private suspend fun closeBrowser(browser: WebSocketSession, reason: CloseReason?) {
        // Best effort: the page may already be gone, and the close frame may be unsendable.
        runCatching { browser.close(reason ?: CloseReason(CloseReason.Codes.NORMAL, "")) }
    }

    private fun closeGateway(upstream: WebSocket, reason: CloseReason?) {
        runCatching { upstream.close(wireCode(reason?.code), reason?.message?.takeIf { it.isNotEmpty() }) }
    }

    // --- errors -------------------------------------------------------------------------------------

    private suspend fun respondError(
        call: ApplicationCall,
        status: HttpStatusCode,
        error: String,
        detail: String,
    ) {
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        call.respondText(ProxyJson.error(error, detail), ContentType.Application.Json, status)
    }

    private fun isUpgrade(call: ApplicationCall): Boolean =
        call.request.headers[HttpHeaders.Upgrade]?.equals("websocket", ignoreCase = true) == true ||
            call.request.headers[HttpHeaders.Connection]?.contains("upgrade", ignoreCase = true) == true

    /** The offered protocols, in the order sent; a malformed list simply matches nothing. */
    private fun offeredProtocols(call: ApplicationCall): List<String> =
        call.request.headers[HttpHeaders.SecWebSocketProtocol]
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /**
     * The gateway's `onClosing`/`onMessage` callbacks run on an OkHttp thread, so they hand frames
     * to a bounded channel and let the coroutine that owns the browser leg do the writing.
     */
    private class GatewayListener(
        private val inbound: Channel<FromGateway>,
        private val finished: CompletableDeferred<CloseReason?>,
    ) : WebSocketListener() {

        override fun onMessage(webSocket: WebSocket, text: String) =
            deliver(FromGateway.Text(text))

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) =
            deliver(FromGateway.Binary(bytes))

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // Finish the gateway's handshake, then let the code travel *behind* any frames already
            // queued for the page, so a close never overtakes data the gateway sent first.
            webSocket.close(NORMAL_CLOSURE, null)
            if (inbound.trySend(FromGateway.Closed(code, reason)).isFailure) {
                // The page is too far behind to even take the close: close it on the spot.
                finished.complete(closeReasonFor(code, reason))
                inbound.close()
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val detail = buildString {
                append(t.message ?: t.javaClass.simpleName)
                if (response != null) append(" (HTTP ").append(response.code).append(')')
            }
            finished.complete(closeReasonFor(INTERNAL_ERROR, detail))
            inbound.close()
        }

        private fun deliver(message: FromGateway) {
            if (inbound.trySend(message).isFailure) {
                finished.complete(closeReasonFor(TRY_AGAIN_LATER, BACKPRESSURE_REASON))
                inbound.close()
            }
        }
    }

    /** One thing the gateway leg produced, in the order OkHttp produced it. */
    private sealed interface FromGateway {
        class Text(val text: String) : FromGateway
        class Binary(val bytes: ByteString) : FromGateway
        data class Closed(val code: Int, val reason: String) : FromGateway
    }

    companion object {
        /** The one socket the bundled webapp dials (`web_routers/chat_ws.py:669-683`). */
        const val SOCKET_PATH: String = "/api/ws"

        /** The protocol a stock gateway echoes; the ticket protocol never is (`web_server_chat.py:415-420`). */
        const val GATEWAY_PROTOCOL: String = "hermes-gateway-v1"

        /** Bound on one frame off the browser leg; a larger frame is refused by Ktor. */
        const val MAX_FRAME_BYTES: Long = 1L shl 20

        /** Frames buffered for a browser that is not keeping up before the socket is closed. */
        const val QUEUE_MESSAGES: Int = 16

        private const val ORIGIN = "Origin"

        /** 1013 "try again later": the page is too slow to keep the socket within its buffer. */
        private const val TRY_AGAIN_LATER = 1013

        /** 1011 "internal error": the gateway leg failed without a close code of its own. */
        private const val INTERNAL_ERROR = 1011

        private const val NORMAL_CLOSURE = 1000

        private const val BACKPRESSURE_REASON = "the page is not reading the socket fast enough"

        /** RFC 6455 §7.4: reserved codes that may never be put on the wire. */
        private val RESERVED_CLOSE_CODES = setOf(1004, 1005, 1006, 1015)

        /** A close reason is at most 123 bytes of UTF-8 (RFC 6455 §5.5.1). */
        private const val MAX_CLOSE_REASON_BYTES = 123

        /**
         * Handshake headers copied to the gateway. Each is either a credential the gateway reads
         * or the protocol set it refuses to reparse; everything else belongs to the browser's hop.
         */
        private val FORWARDED_REQUEST_HEADERS = setOf(
            "cookie",
            "authorization",
            "x-hermes-session-token",
            "sec-websocket-protocol",
        )

        /**
         * The gateway's close code as a [CloseReason]. Reserved codes (`1005` "no status", `1006`
         * "abnormal") are Ktor's way of saying "the peer sent none", and are not legal on the wire,
         * so they become a normal closure; the reason text is cut to what a close frame can carry.
         */
        private fun closeReasonFor(code: Int, reason: String): CloseReason {
            val wire = wireCode(code.toShort())
            val bytes = reason.toByteArray(Charsets.UTF_8)
            val text = if (bytes.size <= MAX_CLOSE_REASON_BYTES) {
                reason
            } else {
                String(bytes, 0, MAX_CLOSE_REASON_BYTES, Charsets.UTF_8).trimEnd('\uFFFD')
            }
            return CloseReason(wire.toShort(), text)
        }

        private fun wireCode(code: Short?): Int {
            val value = code?.toInt() ?: NORMAL_CLOSURE
            return if (value in 1000..4999 && value !in RESERVED_CLOSE_CODES) value else NORMAL_CLOSURE
        }

        /** The app's socket proxy: the saved gateway from `hermes_gateway`, the shared OkHttp client. */
        fun forApp(context: Context): WebSocketProxy =
            WebSocketProxy(GatewayClient(GatewayPrefs.store(context)))
    }
}
