package io.github.ignamiranda.hermesandroid.fakegateway

/**
 * The host/origin rules a stock gateway enforces, reduced to what a listener on `127.0.0.1` can
 * express. Each rule cites the upstream code it comes from; the exploration notes
 * (`exploration/gateway-contract.md` §4, §5) quote the same lines.
 *
 *  - Host: the exact bound authority with the port ignored, plus a loopback alias when the bind is
 *    loopback. Malformed authorities fail closed. `hermes_cli/web_server_boundary.py:108-134`.
 *  - Origin on a WS upgrade: absent is legal; a non-http scheme is legal; anything else must be the
 *    listener's own origin (`netloc` equal to the `Host` header) — a different port is a different
 *    origin, and a loopback origin on another port is refused. `web_server_boundary.py:272-285`,
 *    `:288-324`.
 *  - HTTP rejections: mismatch is `400` JSON (`hermes_cli/web_server.py:395-413`), a WS upgrade
 *    closes `4403` (`hermes_cli/web_server_chat.py:470-474`).
 *  - CORS: only the listener's own loopback origin, never `*`, never "any local port"
 *    (`web_server.py:589-603`).
 */
internal object GatewayGuards {

    /** RFC 8252 loopback spellings, plus `localhost` (which upstream accepts for HTTP Host). */
    val LOOPBACK_ALIASES: Set<String> = setOf("127.0.0.1", "localhost", "[::1]", "::1")

    /** Host header accepted for a listener bound to [boundHost]? Port is ignored. */
    fun isAcceptedHost(hostHeader: String, boundHost: String): Boolean {
        val (hostname, _) = parseAuthority(hostHeader) ?: return false
        if (hostname == boundHost.lowercase()) return true
        return hostname in LOOPBACK_ALIASES && boundHost.lowercase() in LOOPBACK_ALIASES
    }

    fun hostRejectionDetail(hostHeader: String, boundHost: String): String =
        "Invalid Host header '" + hostHeader + "'. Dashboard requests must use the bound hostname " +
            "(" + boundHost + ") or the configured public hostname."

    /**
     * `host[:port]`, brackets kept on an IPv6 literal, or `null` when the authority is malformed
     * (scheme, spaces, path, userinfo, unbracketed IPv6, non-numeric port). Fail closed, as
     * upstream does.
     */
    fun parseAuthority(raw: String): Pair<String, Int?>? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.contains("://")) return null
        if (value.any { it.isWhitespace() }) return null
        if (value.any { it == '/' || it == '\\' || it == '?' || it == '#' || it == '@' }) return null

        val hostPart: String
        val portPart: String
        if (value.startsWith("[")) {
            val close = value.indexOf(']')
            if (close < 0) return null
            hostPart = value.substring(0, close + 1)
            val rest = value.substring(close + 1)
            portPart = when {
                rest.isEmpty() -> ""
                rest.startsWith(":") -> rest.substring(1)
                else -> return null
            }
        } else {
            val colon = value.indexOf(':')
            if (colon < 0) {
                hostPart = value
                portPart = ""
            } else {
                if (value.indexOf(':', colon + 1) >= 0) return null // unbracketed IPv6
                hostPart = value.substring(0, colon)
                portPart = value.substring(colon + 1)
            }
        }
        if (hostPart.isEmpty()) return null
        val port = when {
            portPart.isEmpty() -> null
            else -> portPart.toIntOrNull()?.takeIf { it in 0..65535 } ?: return null
        }
        return hostPart.lowercase() to port
    }

    /** `scheme://host[:port]`, no path beyond a trailing `/`, or `null`. */
    fun parseOrigin(raw: String): ParsedOrigin? {
        val value = raw.trim()
        val separator = value.indexOf("://")
        if (separator <= 0) return null
        val scheme = value.substring(0, separator).lowercase()
        val rest = value.substring(separator + 3)
        val slash = rest.indexOf('/')
        if (slash >= 0 && rest.substring(slash) != "/") return null
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val (hostname, port) = parseAuthority(authority) ?: return null
        return ParsedOrigin(scheme, hostname, port)
    }

    /**
     * Is [origin] the listener's own loopback origin — same host family and the bound [port]?
     * This is what CORS trusts (`web_server.py:589-603`).
     */
    fun isTrustedLocalOrigin(origin: String, port: Int): Boolean {
        val parsed = parseOrigin(origin) ?: return false
        if (parsed.scheme != "http" && parsed.scheme != "https") return false
        if (parsed.hostname !in LOOPBACK_ALIASES) return false
        return parsed.port == port
    }

    /**
     * Rejection reason token for a WebSocket upgrade, or `null` when the upgrade is allowed.
     * Absent `Origin` and non-http schemes are accepted (`web_server_boundary.py:288-324`).
     */
    fun wsHostOriginReason(
        hostHeader: String?,
        originHeader: String?,
        boundHost: String,
        boundPort: Int,
    ): String? {
        val host = hostHeader.orEmpty()
        if (!isAcceptedHost(host, boundHost)) {
            return "host_mismatch host=" + (hostHeader ?: "?") + " bound=" + boundHost
        }
        val origin = originHeader?.trim().orEmpty()
        if (origin.isEmpty()) return null
        val parsed = parseOrigin(origin) ?: return null
        if (parsed.scheme != "http" && parsed.scheme != "https") return null
        val originAuthority = parsed.hostname to parsed.port
        val hostAuthority = parseAuthority(host)
        if (hostAuthority != null && originAuthority == hostAuthority) return null
        if (parsed.port == boundPort && parsed.hostname in LOOPBACK_ALIASES) return null
        return "origin_mismatch origin=$origin bound=$boundHost"
    }

    data class ParsedOrigin(val scheme: String, val hostname: String, val port: Int?)
}
