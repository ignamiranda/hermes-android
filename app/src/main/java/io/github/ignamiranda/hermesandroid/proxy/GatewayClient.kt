package io.github.ignamiranda.hermesandroid.proxy

import io.github.ignamiranda.hermesandroid.gateway.GatewayStore
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * The gateway leg of the proxy: one OkHttp client, and the one saved gateway the shell talks to.
 *
 * Two things live here because every proxying ticket needs the same answers:
 *
 *  - **The base address.** [gateway] is [GatewayStore.read]; nothing here parses preferences or
 *    invents a default, and `null` means "setup has not completed" rather than an error.
 *  - **The two header values the gateway demands.** A stock gateway answers `400` to any `Host`
 *    that is not its own bound hostname (`hermes_cli/web_server.py:395-413`), and trusts only its
 *    own loopback origin, port included, for CORS (`:589-603`). [hostHeader] and [originOf] are
 *    those two values, derived from the saved URL rather than from anything the page sent.
 *
 * The client is deliberately conservative about what it will do on its own:
 *
 *  - **No redirect following, in either direction.** A `302` from `/auth/login` or
 *    `/webapp/window-session` carries the flow (an OAuth bounce, a one-use launch ticket) that the
 *    *page* must take; following it here would swallow the `Set-Cookie` that came with it and could
 *    walk off the gateway entirely. Redirects are relayed, never performed.
 *  - **No call timeout.** `/api/files/stream` and the event streams may legitimately run longer
 *    than any fixed budget; connect/read/write timeouts still bound a dead socket.
 *  - **A real connection pool**, so the many small REST calls a page makes reuse a handful of
 *    sockets to the one host instead of paying a handshake each.
 *
 * Pure Kotlin plus OkHttp, no Android imports: the JVM tests drive it against the fake gateway.
 */
class GatewayClient(
    private val store: GatewayStore,
    val http: OkHttpClient = defaultClient(),
) {

    /** The saved home gateway, or `null` when the shell has none (settings never completed). */
    fun gateway(): GatewayUrl? = store.read()

    /** `host[:port]` — exactly what the gateway's Host guard compares against its bound host. */
    fun hostHeader(gateway: GatewayUrl): String = authority(gateway)

    /** `scheme://host[:port]` — the origin the gateway's CORS layer trusts, and no other. */
    fun originOf(gateway: GatewayUrl): String = gateway.scheme + "://" + authority(gateway)

    companion object {
        const val CONNECT_TIMEOUT_SECONDS: Long = 10L
        const val READ_TIMEOUT_SECONDS: Long = 60L
        const val WRITE_TIMEOUT_SECONDS: Long = 60L
        const val POOL_MAX_IDLE: Int = 8
        const val POOL_KEEP_ALIVE_MINUTES: Long = 5L

        /** `host[:port]`, brackets kept on an IPv6 literal, no default port invented. */
        fun authority(gateway: GatewayUrl): String =
            if (gateway.port == null) gateway.host else gateway.host + ":" + gateway.port

        /**
         * The one client for the gateway leg. [DEFAULT_CLIENT] is shared by the proxy, the version
         * check and (from ticket 6) the socket proxy so they all use the same pool.
         */
        fun defaultClient(): OkHttpClient = DEFAULT_CLIENT

        private val DEFAULT_CLIENT: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(POOL_MAX_IDLE, POOL_KEEP_ALIVE_MINUTES, TimeUnit.MINUTES))
            .build()
    }
}
