package io.github.ignamiranda.hermesandroid.fakegateway

import java.util.concurrent.CopyOnWriteArrayList

/**
 * One request as the fake gateway saw it, captured before any guard runs.
 *
 * The shell proxy's job on the upstream leg is to present the gateway's own `Host` (its Host guard
 * is a `400` otherwise) and an `Origin` the gateway trusts, so a test asserts those two fields
 * rather than reaching into the proxy: [host] must be the fake's authority even though the page
 * called `127.0.0.1:<shell port>`.
 */
data class RecordedRequest(
    val method: String,
    val path: String,
    val query: String?,
    val host: String?,
    val origin: String?,
    val sessionToken: String?,
    val authorization: String?,
    val cookies: Map<String, String>,
    val atMillis: Long,
) {
    /** The `hermes_session_at` cookie, the gated-mode bearer. */
    val sessionCookie: String?
        get() = cookies["hermes_session_at"]
}

/** Every request the fake receives, in arrival order. Thread-safe: Ktor serves concurrently. */
class RequestRecorder {

    private val entries = CopyOnWriteArrayList<RecordedRequest>()

    val all: List<RecordedRequest>
        get() = entries.toList()

    val last: RecordedRequest?
        get() = entries.lastOrNull()

    fun clear() {
        entries.clear()
    }

    /** The last request whose path is [path], or `null`. */
    fun lastFor(path: String): RecordedRequest? = entries.lastOrNull { it.path == path }

    fun record(
        method: String,
        path: String,
        query: String?,
        host: String?,
        origin: String?,
        sessionToken: String?,
        authorization: String?,
        cookieHeader: String?,
        atMillis: Long,
    ) {
        entries.add(
            RecordedRequest(
                method = method,
                path = path,
                query = query,
                host = host,
                origin = origin,
                sessionToken = sessionToken,
                authorization = authorization,
                cookies = parseCookieHeader(cookieHeader),
                atMillis = atMillis,
            ),
        )
    }
}

/**
 * `a=1; b=2` → map. Duplicate names keep the first, as browsers order them.
 * Shared by the recorder and the credential check, so a test sees the same parse the guard used.
 */
internal fun parseCookieHeader(header: String?): Map<String, String> {
    if (header.isNullOrBlank()) return emptyMap()
    val cookies = LinkedHashMap<String, String>()
    header.split(';').forEach { part ->
        val trimmed = part.trim()
        if (trimmed.isEmpty()) return@forEach
        val separator = trimmed.indexOf('=')
        if (separator <= 0) return@forEach
        cookies.putIfAbsent(
            trimmed.substring(0, separator).trim(),
            trimmed.substring(separator + 1).trim(),
        )
    }
    return cookies
}
