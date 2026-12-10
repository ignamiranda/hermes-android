package io.github.ignamiranda.hermesandroid.gateway

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * One reachability check against the home gateway's health endpoint: a single GET to
 * `{baseUrl}/api/health` with a short, total timeout. There is no retry loop here or anywhere
 * above it — the unreachable screen calls this again only when the user taps Retry.
 *
 * A gateway that answers is reachable even when it refuses the request: 2xx means healthy,
 * 401/403 means the gateway is up and wants auth (the shell has no credentials to send), and an
 * unhealthy 3xx/4xx/5xx is reported as unreachable with the status attached so the user sees
 * what the gateway actually said.
 *
 * Pure Kotlin plus OkHttp, no Android imports: the JVM tests drive it against a real local
 * `com.sun.net.httpserver` socket.
 */
class GatewayProbe(
    private val client: OkHttpClient = defaultClient(),
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
) {

    /** Blocking probe; call it off the main thread (or use [probe]). */
    fun probeBlocking(gateway: GatewayUrl): ProbeResult {
        val request = Request.Builder()
            .url(gateway.url(HEALTH_PATH))
            .header("Accept", "application/json")
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (isHealthyStatus(code)) ProbeResult.reachable(code) else ProbeResult.unreachable(ProbeFailure.HTTP_STATUS, code)
            }
        } catch (e: SocketTimeoutException) {
            ProbeResult.unreachable(ProbeFailure.TIMEOUT)
        } catch (e: InterruptedIOException) {
            // OkHttp reports its whole-call timeout as an InterruptedIOException, not a socket one.
            ProbeResult.unreachable(ProbeFailure.TIMEOUT)
        } catch (e: UnknownHostException) {
            ProbeResult.unreachable(ProbeFailure.HOST_NOT_FOUND)
        } catch (e: ConnectException) {
            ProbeResult.unreachable(ProbeFailure.REFUSED)
        } catch (e: SSLException) {
            ProbeResult.unreachable(ProbeFailure.TLS)
        } catch (e: IOException) {
            ProbeResult.unreachable(ProbeFailure.NETWORK)
        }
    }

    /** Suspending form for an activity/coroutine caller; runs on the IO dispatcher. */
    suspend fun probe(gateway: GatewayUrl): ProbeResult = withContext(Dispatchers.IO) { probeBlocking(gateway) }

    companion object {
        const val HEALTH_PATH = "/api/health"
        const val DEFAULT_TIMEOUT_MILLIS = 5_000L

        /** 2xx is healthy; 401/403 proves a gateway is listening and asking for auth. */
        fun isHealthyStatus(code: Int): Boolean = code in 200..299 || code == 401 || code == 403

        /**
         * One client for the probe: short connect/read timeouts, a total call timeout so a slow
         * trickle cannot hold the screen, and OkHttp's own connection retry disabled — the ticket
         * allows exactly one request per tap.
         */
        fun defaultClient(timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
    }
}

/** What the probe saw, enough for the unreachable screen to explain itself. */
data class ProbeResult(
    val reachable: Boolean,
    val httpStatus: Int?,
    val failure: ProbeFailure?,
) {
    /** The sentence to show the user; null when reachable. */
    val failureMessage: String?
        get() = failure?.message

    companion object {
        fun reachable(status: Int): ProbeResult =
            ProbeResult(reachable = true, httpStatus = status, failure = null)

        fun unreachable(failure: ProbeFailure, status: Int? = null): ProbeResult =
            ProbeResult(reachable = false, httpStatus = status, failure = failure)
    }
}

/** Why a gateway did not answer usefully. */
enum class ProbeFailure(val message: String) {
    TIMEOUT("The gateway did not answer in time."),
    REFUSED("Nothing is listening at that address."),
    HOST_NOT_FOUND("That host name could not be found."),
    TLS("The secure connection to the gateway failed."),
    HTTP_STATUS("The gateway answered with an error instead of a health response."),
    NETWORK("The gateway could not be reached."),
}
