package io.github.ignamiranda.hermesandroid.fakegateway

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.http.WebSocketHandshakeException
import java.util.concurrent.CompletionException

/**
 * `/api/ws`: the subprotocol ticket pair, its 30 s single-use lifetime, the `4403`/`4401` refusals,
 * and frames in both directions.
 *
 * Sources: `dashboard_auth/ws_tickets.py:20-21` (30 s, one use),
 * `web_server_boundary.py:182-203` (the pair, and the credential protocol never echoed),
 * `web_server_chat.py:448-481` (close codes).
 */
class WebSocketTicketTest {

    private var nowMs: Long = 1_700_000_000_000L
    private lateinit var gateway: FakeGateway
    private lateinit var client: GatewayClient

    @Before
    fun setUp() {
        gateway = FakeGateway(clock = { nowMs }).also { it.start() }
        client = GatewayClient(gateway)
    }

    @After
    fun tearDown() {
        gateway.stop()
    }

    @Test
    fun `minting a ticket requires the session credential`() {
        assertEquals(401, client.postJson("/api/webapp/socket-ticket", Json.obj("socket" to "gateway")).status)

        val minted = client.postJson(
            "/api/webapp/socket-ticket",
            Json.obj("socket" to "gateway"),
            client.sessionHeader(),
        )
        assertEquals(200, minted.status)
        assertEquals("no-store", minted.header("cache-control"))
    }

    @Test
    fun `tickets come back in the single and batch shapes`() {
        val single = client.postJson("/api/webapp/socket-ticket", "", client.sessionHeader())
        assertEquals(200, single.status)
        val singleJson = single.json()
        assertNotNull(singleJson["ticket"])
        assertEquals(FakeGateway.TICKET_TTL_SECONDS, (singleJson["ttl_seconds"] as Long).toInt())

        val batch = client.postJson(
            "/api/webapp/socket-ticket",
            Json.obj("sockets" to listOf("gateway", "gateway")),
            client.sessionHeader(),
        )
        assertEquals(200, batch.status)
        val batchJson = batch.json()
        @Suppress("UNCHECKED_CAST")
        val tickets = batchJson["tickets"] as List<Map<String, Any?>>
        assertEquals(2, tickets.size)
        assertEquals("gateway", tickets[0]["socket"])
        assertTrue(tickets[0]["ticket"] != tickets[1]["ticket"])

        val unknown = client.postJson(
            "/api/webapp/socket-ticket",
            Json.obj("socket" to "host-terminal"),
            client.sessionHeader(),
        )
        assertEquals(400, unknown.status)
        assertEquals("Unknown socket", unknown.json()["detail"])
    }

    @Test
    fun `a dial needs both protocols and a live ticket, and the ticket works once`() {
        val ticket = mintTicket()
        val session = connect(ticket)
        assertEquals(FakeGateway.WS_PROTOCOL, session.webSocket.subprotocol)
        val hello = session.nextText()
        assertTrue("expected a hello frame, was $hello", hello.contains("\"type\":\"hello\""))
        session.abort()

        // Same ticket again: consumed at the handshake, so the socket closes 4401.
        val replay = connect(ticket)
        assertEquals(4401, replay.awaitClose().code)
    }

    @Test
    fun `a connection without the ticket protocol is refused with 4401`() {
        // The base protocol alone matches the route and is echoed, then the handler refuses.
        val session = openSocket(gateway, listOf(FakeGateway.WS_PROTOCOL))
        assertEquals(4401, session.awaitClose().code)
    }

    @Test
    fun `a connection that never offers the base protocol fails the handshake`() {
        try {
            openSocket(gateway, listOf("hermes-gateway-ticket.whatever"))
            fail("the handshake should not have completed")
        } catch (expected: CompletionException) {
            assertTrue(
                "expected a handshake refusal, was $expected",
                expected.cause is WebSocketHandshakeException,
            )
        }
    }

    @Test
    fun `a ticket in the query string is not a credential`() {
        val ticket = mintTicket()

        val session = openSocket(gateway, listOf(FakeGateway.WS_PROTOCOL), path = "/api/ws?ticket=$ticket")
        assertEquals(4401, session.awaitClose().code)
    }

    @Test
    fun `a ticket dies after 30 seconds`() {
        val ticket = mintTicket()

        nowMs += 31_000
        assertEquals(4401, connect(ticket).awaitClose().code)
    }

    @Test
    fun `frames flow both ways, echo and stream`() {
        val session = connect(mintTicket())
        session.nextText() // hello

        session.send("""{"type":"echo","data":"ping-1"}""")
        val echo = session.nextText()
        assertTrue("expected the frame back, was $echo", echo.contains("\"type\":\"echo\""))
        assertTrue(echo.contains("ping-1"))

        session.send("""{"type":"stream","count":3,"payload":"tick"}""")
        repeat(3) { index ->
            val frame = session.nextText()
            assertTrue("frame $index was $frame", frame.contains("\"type\":\"stream\""))
            assertTrue(frame.contains("tick"))
        }
        session.abort()
    }

    @Test
    fun `a host mismatch on the upgrade closes 4403 before the credential is looked at`() {
        val socket = RawWebSocket.open(
            port = gateway.port,
            hostHeader = "evil.example",
            protocols = "${FakeGateway.WS_PROTOCOL}, hermes-gateway-ticket.deadbeef",
        )
        socket.use {
            assertTrue("expected 101 then a close, was ${it.handshake}", it.handshake.startsWith("HTTP/1.1 101"))
            val close = it.awaitClose()
            assertEquals(4403, close.closeCode)
            assertTrue("the reason should name the mismatch, was '${close.closeReason}'", close.closeReason.contains("host_mismatch"))
        }
    }

    @Test
    fun `an origin on another port closes 4403`() {
        val session = connect(mintTicket(), origin = "http://127.0.0.1:1")
        val close = session.awaitClose()
        assertEquals(4403, close.code)
        assertTrue("the reason should name the mismatch, was '${close.reason}'", close.reason.contains("origin_mismatch"))
    }

    @Test
    fun `the listener's own origin is accepted`() {
        val session = connect(mintTicket(), origin = gateway.origin)
        assertEquals(FakeGateway.WS_PROTOCOL, session.webSocket.subprotocol)
        assertTrue(session.nextText().contains("hello"))
        session.abort()
    }

    // --- helpers ---------------------------------------------------------------------------

    private fun mintTicket(): String {
        val response = client.postJson(
            "/api/webapp/socket-ticket",
            Json.obj("socket" to "gateway"),
            client.sessionHeader(),
        )
        assertEquals(200, response.status)
        return response.json()["ticket"] as String
    }

    private fun connect(ticket: String, origin: String? = null): WsSession = openSocket(
        gateway = gateway,
        protocols = listOf(
            FakeGateway.WS_PROTOCOL,
            FakeGateway.WS_TICKET_PROTOCOL_PREFIX + ticket,
        ),
        origin = origin,
    )
}
