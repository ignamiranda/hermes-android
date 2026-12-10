package io.github.ignamiranda.hermesandroid.fakegateway

import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket

/**
 * A fake Hermes gateway: the one testing seam of the v1 spec.
 *
 * It is a real HTTP server on `127.0.0.1` (an ephemeral port) that answers the part of a stock
 * gateway the webapp and the shell's proxies actually touch, with the guards, TTLs and one-use
 * rules of the real thing — see [GatewayGuards] for Host/Origin/CORS, [GatewayCredentials] for the
 * auth state, and [installFakeGateway] for every endpoint with the upstream `file:line` it copies.
 *
 * Start it in a test, hand its origin to the shell, drive requests, then [stop]:
 *
 * ```
 * val gateway = FakeGateway().also { it.start() }
 * try {
 *     val shell = ShellServer(bundle, extraRoutes = listOf(ShellRoute { ... gateway.origin ... }))
 * } finally { gateway.stop() }
 * ```
 *
 * It is in-process and stateless across instances: nothing is on disk, no port is fixed, and
 * [clock] is injectable so a TTL test advances a counter instead of sleeping.
 */
class FakeGateway(
    /** The bind address. Loopback only: the Host/Origin rules below are written for it. */
    val host: String = LOOPBACK,
    /** `version` in `/api/health` and `/api/status` — what a bundle↔gateway check compares. */
    val version: String = HERMES_VERSION,
    /** `commit` in the same payloads; upstream reports the commit the process booted from. */
    val commit: String = "none",
    /** Milliseconds since the epoch. Tests replace this to move TTLs past their edges. */
    private val clock: () -> Long = { System.currentTimeMillis() },
    /** Password provider's users: username → password. */
    val users: Map<String, String> = mapOf(DEFAULT_USER to DEFAULT_PASSWORD),
    /** The `user_id` a native (broker) sign-in reports. */
    val nativeUserId: String = "usr_fake_pilot",
    /**
     * The providers `/api/status` advertises. `nous` is the native broker path (a fake IdP page);
     * `password` is the form flow, and also brokers natively by way of `/login`.
     *
     * Configurable because the provider mix is what decides the shape of `/auth/native/authorize`:
     * an unnamed provider on a multi-provider gateway legitimately reaches the chooser, while a
     * single provider goes straight to its own start.
     */
    val providers: List<Provider> = DEFAULT_PROVIDERS,
    private val bindAttempts: Int = 8,
) : AutoCloseable {

    /** Every request that reaches the server, guards included. */
    val recorder: RequestRecorder = RequestRecorder()

    /** The loopback credential: `X-Hermes-Session-Token` (or legacy `Authorization: Bearer`). */
    val sessionToken: String = GatewayCredentials.newSecret()

    internal val credentials: GatewayCredentials = GatewayCredentials(
        clock = clock,
        sessionToken = sessionToken,
        pendingTtlMillis = PENDING_TTL_MILLIS,
        codeTtlMillis = CODE_TTL_MILLIS,
        ticketTtlMillis = TICKET_TTL_MILLIS,
    )

    /** The provider `/auth/native/authorize` picks when the app names none. */
    val defaultProvider: Provider = providers.first()

    val passwordProvider: Provider = providers.first { it.supportsPassword }

    @Volatile
    private var engine: EmbeddedServer<*, *>? = null

    /** The bound port, or 0 while stopped. */
    @Volatile
    var port: Int = 0
        private set

    /** `http://127.0.0.1:<port>` — the origin a page or a proxy must present as `Host`/`Origin`. */
    val origin: String
        get() {
            check(port != 0) { "FakeGateway is not running" }
            return "http://$host:$port"
        }

    fun now(): Long = clock()

    /** Starts the server and returns the bound port. */
    @Synchronized
    fun start(): Int {
        check(engine == null) { "FakeGateway is already running on $host:$port" }
        var failure: Throwable? = null
        repeat(bindAttempts) { attempt ->
            val candidate = chooseEphemeralPort()
            val server = embeddedServer(
                factory = CIO,
                host = host,
                port = candidate,
                module = { installFakeGateway(this@FakeGateway) },
            )
            try {
                server.start(wait = false)
                engine = server
                port = candidate
                return candidate
            } catch (t: Throwable) {
                runCatching { server.stop(0, 0) }
                failure = t
                // Port taken between close and bind: take another one. Anything else is real.
                if (t !is IOException && t !is IllegalStateException && attempt == 0) {
                    throw IllegalStateException("FakeGateway failed to start on $host", t)
                }
            }
        }
        throw IllegalStateException("FakeGateway could not bind $host after $bindAttempts attempts", failure)
    }

    fun stop() {
        val running = engine ?: return
        engine = null
        port = 0
        runCatching { running.stop(gracePeriodMillis = 500, timeoutMillis = 2_000) }
    }

    override fun close() = stop()

    /** An absolute URL on this gateway, e.g. `url("/api/health")`. */
    fun url(path: String = "/"): String {
        val suffix = if (path.startsWith("/")) path else "/$path"
        return origin + suffix
    }

    /** A provider as `/api/status` and `/login` describe it (upstream `routes.py:283-297`). */
    data class Provider(
        val name: String,
        val displayName: String,
        val supportsPassword: Boolean,
    ) {
        fun toJson(): Map<String, Any?> = mapOf(
            "name" to name,
            "display_name" to displayName,
            "supports_password" to supportsPassword,
        )
    }

    companion object {
        const val LOOPBACK: String = "127.0.0.1"

        /** The upstream release this fake speaks for (`hermes_cli/__init__.py` version). */
        const val HERMES_VERSION: String = "1.0.0"

        /** WS subprotocol a ticket rides beside (`web_server_boundary.py:182-183`). */
        const val WS_PROTOCOL: String = "hermes-gateway-v1"
        const val WS_TICKET_PROTOCOL_PREFIX: String = "hermes-gateway-ticket."

        /** The one socket name the fake mints tickets for (`webapp.py:240-247`). */
        const val GATEWAY_SOCKET: String = "gateway"

        /** `X-Hermes-Session-Token`, the loopback credential (`browser-transport.ts:18`). */
        const val SESSION_TOKEN_HEADER: String = "X-Hermes-Session-Token"

        /** `native_flow.py:28-33`: pending 600 s, issued code 120 s. */
        const val PENDING_TTL_SECONDS: Int = 600
        const val CODE_TTL_SECONDS: Int = 120

        /** `dashboard_auth/ws_tickets.py:20-21`. */
        const val TICKET_TTL_SECONDS: Int = 30

        const val PENDING_TTL_MILLIS: Long = PENDING_TTL_SECONDS * 1_000L
        const val CODE_TTL_MILLIS: Long = CODE_TTL_SECONDS * 1_000L
        const val TICKET_TTL_MILLIS: Long = TICKET_TTL_SECONDS * 1_000L

        const val DEFAULT_USER: String = "pilot"
        const val DEFAULT_PASSWORD: String = "hermes-fake-gateway"

        /** The default provider mix: one native-broker provider and one password provider. */
        val DEFAULT_PROVIDERS: List<Provider> = listOf(
            Provider(name = "nous", displayName = "Nous Portal", supportsPassword = false),
            Provider(name = "password", displayName = "Password", supportsPassword = true),
        )

        /**
         * The public (credential-free) `/api` paths, matched **exactly** as upstream matches them
         * (`dashboard_auth/public_paths.py:10-33`; `/api/status/x` is not public). The fake serves
         * `health` and `status`; the rest answer their own 404 rather than the SPA.
         */
        val PUBLIC_API_PATHS: Set<String> = setOf(
            "/api/health",
            "/api/status",
            "/api/config/defaults",
            "/api/config/schema",
            "/api/model/info",
            "/api/dashboard/themes",
            "/api/dashboard/plugins",
            "/api/cron/fire",
        )

        /**
         * Picks a free loopback port by binding 0 and closing again. There is a race between that
         * close and Ktor's bind, which [start] retries with a fresh port.
         */
        fun chooseEphemeralPort(): Int =
            ServerSocket(0, 50, InetAddress.getByName(LOOPBACK)).use { it.localPort }
    }
}
