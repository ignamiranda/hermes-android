package io.github.ignamiranda.hermesandroid.gateway

/**
 * One validated home gateway address, in the shape the rest of the shell needs: an `http`/`https`
 * scheme, a host, an optional port and an optional path prefix, always rendered **without** a
 * trailing slash so `baseUrl + "/api/health"` is a well-formed URL.
 *
 * Plain Kotlin on purpose (no Android imports): the rules are JVM-tested in `GatewayUrlTest`.
 * The only way to obtain an instance is [parse], which either normalises the text or says exactly
 * why it cannot. Deliberately not a data class: `copy()` would hand out a way past that.
 */
class GatewayUrl private constructor(
    val scheme: String,
    val host: String,
    val port: Int?,
    val pathPrefix: String,
) {

    /** True for `http://`: the setup screen warns that this traffic is unencrypted. */
    val isPlainHttp: Boolean
        get() = scheme == "http"

    /** `scheme://host[:port][/prefix]`, no trailing slash. This is what gets persisted. */
    val baseUrl: String
        get() = buildString {
            append(scheme).append("://").append(host)
            if (port != null) append(':').append(port)
            append(pathPrefix)
        }

    /** Joins a bundle-relative path onto the base, e.g. `url("/api/health")`. */
    fun url(path: String): String {
        val suffix = when {
            path.isEmpty() -> "/"
            path.startsWith("/") -> path
            else -> "/$path"
        }
        return baseUrl + suffix
    }

    override fun toString(): String = baseUrl

    /** The canonical text is the identity: two parses of the same gateway are the same gateway. */
    override fun equals(other: Any?): Boolean = other is GatewayUrl && other.baseUrl == baseUrl

    override fun hashCode(): Int = baseUrl.hashCode()

    companion object {

        /**
         * Parses and normalises one gateway address.
         *
         * Accepted: `http`/`https`, a DNS name or IPv4 literal, or an IPv6 literal in brackets,
         * an optional port, and an optional path prefix. Normalisation lowercases scheme and host,
         * drops the scheme's default port (80/443) and strips trailing slashes.
         *
         * Rejected with a reason: anything without `http(s)://`, any other scheme, userinfo,
         * query, fragment, dot segments, an empty or malformed host, or a port outside 1..65535.
         */
        fun parse(raw: String): GatewayUrlResult {
            val text = raw.trim()
            if (text.isEmpty()) return GatewayUrlResult.Invalid(GatewayRejection.EMPTY)
            if (text.any { it.isWhitespace() }) return GatewayUrlResult.Invalid(GatewayRejection.WHITESPACE)

            val schemeEnd = text.indexOf("://")
            if (schemeEnd <= 0) return GatewayUrlResult.Invalid(GatewayRejection.MISSING_SCHEME)
            val scheme = text.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") {
                return GatewayUrlResult.Invalid(GatewayRejection.UNSUPPORTED_SCHEME)
            }

            val rest = text.substring(schemeEnd + 3)
            // The authority ends at the first '/', '?' or '#'. Nothing after it may reintroduce one.
            val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
                .let { if (it < 0) rest.length else it }
            val authority = rest.substring(0, authorityEnd)
            val tail = rest.substring(authorityEnd)

            if (authority.isEmpty()) return GatewayUrlResult.Invalid(GatewayRejection.MISSING_HOST)
            if (authority.contains('@')) return GatewayUrlResult.Invalid(GatewayRejection.CREDENTIALS)

            // Query and fragment are checked before the path: a gateway URL carries neither, and
            // reporting "?query" is more useful than a complaint about the path it pollutes.
            if (tail.contains('#')) return GatewayUrlResult.Invalid(GatewayRejection.FRAGMENT)
            if (tail.contains('?')) return GatewayUrlResult.Invalid(GatewayRejection.QUERY)

            val hostAndPort = splitHostAndPort(authority)
            if (hostAndPort is HostPort.Rejected) return GatewayUrlResult.Invalid(hostAndPort.rejection)

            val (host, parsedPort) = hostAndPort as HostPort.Parsed
            if (parsedPort != null && parsedPort !in 1..65535) {
                return GatewayUrlResult.Invalid(GatewayRejection.INVALID_PORT)
            }

            if (!isValidHost(host)) return GatewayUrlResult.Invalid(GatewayRejection.INVALID_HOST)

            val prefix = try {
                normalisePath(tail)
            } catch (e: IllegalArgumentException) {
                return GatewayUrlResult.Invalid(GatewayRejection.INVALID_PATH)
            }

            val defaultPort = if (scheme == "http") 80 else 443
            return GatewayUrlResult.Valid(
                GatewayUrl(
                    scheme = scheme,
                    host = host.lowercase(),
                    port = parsedPort?.takeUnless { it == defaultPort },
                    pathPrefix = prefix,
                ),
            )
        }

        private sealed interface HostPort {
            data class Parsed(val host: String, val port: Int?) : HostPort
            data class Rejected(val rejection: GatewayRejection) : HostPort
        }

        private fun splitHostAndPort(authority: String): HostPort {
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return HostPort.Rejected(GatewayRejection.MALFORMED)
                val literal = authority.substring(0, close + 1)
                val remainder = authority.substring(close + 1)
                return when {
                    remainder.isEmpty() -> HostPort.Parsed(literal, null)
                    remainder.startsWith(":") -> withPort(literal, remainder.substring(1))
                    else -> HostPort.Rejected(GatewayRejection.MALFORMED)
                }
            }

            val colon = authority.lastIndexOf(':')
            if (colon < 0) return HostPort.Parsed(authority, null)
            // Two or more colons without brackets is an unbracketed IPv6 literal: "::1" would
            // otherwise be read as host "" and port "1".
            if (authority.indexOf(':') != colon) {
                return HostPort.Rejected(GatewayRejection.AMBIGUOUS_HOST)
            }
            val host = authority.substring(0, colon)
            if (host.isEmpty()) return HostPort.Rejected(GatewayRejection.MISSING_HOST)
            return withPort(host, authority.substring(colon + 1))
        }

        private fun withPort(host: String, text: String): HostPort {
            val value = text.toIntOrNull()
                ?: return HostPort.Rejected(GatewayRejection.INVALID_PORT)
            return HostPort.Parsed(host, value)
        }

        private fun isValidHost(host: String): Boolean {
            if (host.startsWith("[")) {
                if (!host.endsWith("]") || host.length < 4) return false
                val inner = host.substring(1, host.length - 1)
                return inner.contains(':') && inner.all { it.isDigit() || it.isHexLetter() || it == ':' || it == '.' }
            }
            if (host.length > 253 || host.startsWith('.') || host.endsWith('.')) return false
            return host.split('.').all { label ->
                label.isNotEmpty() &&
                    label.length <= 63 &&
                    label.all { it.isAsciiAlnum() || it == '-' || it == '_' } &&
                    !label.startsWith('-') &&
                    !label.endsWith('-')
            }
        }

        private fun Char.isAsciiAlnum(): Boolean =
            this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

        private fun Char.isHexLetter(): Boolean = this in 'a'..'f' || this in 'A'..'F'

        /**
         * Returns "" for no path or "/", otherwise "/a/b" with trailing slashes removed. Rejects
         * empty inner segments, dot segments and characters a path prefix should never carry.
         */
        private fun normalisePath(tail: String): String {
            if (tail.isEmpty()) return ""
            val trimmed = tail.trimEnd('/')
            if (trimmed.isEmpty()) return ""
            if (!trimmed.startsWith('/')) throw IllegalArgumentException("path must start with /")
            val segments = trimmed.substring(1).split('/')
            for (segment in segments) {
                require(segment.isNotEmpty()) { "empty path segment" }
                require(segment != "." && segment != "..") { "dot segment" }
                require(segment.none { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
                    "illegal path character"
                }
                require(isWellFormedPercentEncoding(segment)) { "bad percent escape" }
            }
            return trimmed
        }

        private fun isWellFormedPercentEncoding(segment: String): Boolean {
            var i = 0
            while (i < segment.length) {
                if (segment[i] == '%') {
                    if (i + 2 >= segment.length) return false
                    if (!segment[i + 1].isHexLetter() && !segment[i + 1].isDigit()) return false
                    if (!segment[i + 2].isHexLetter() && !segment[i + 2].isDigit()) return false
                    i += 3
                } else {
                    i++
                }
            }
            return true
        }
    }
}

/** Why a gateway address was refused, with the sentence the setup screen shows. */
enum class GatewayRejection(val message: String) {
    EMPTY("Enter your gateway address, for example http://192.168.1.10:8080"),
    WHITESPACE("The address cannot contain spaces"),
    MISSING_SCHEME("Start the address with http:// or https://"),
    UNSUPPORTED_SCHEME("Only http:// and https:// gateway addresses are supported"),
    CREDENTIALS("Remove the username and password from the address; the app stores no credentials"),
    MISSING_HOST("The address has no host name or IP address"),
    INVALID_HOST("That host name is not valid; use a name, an IP address, or a bracketed IPv6 address"),
    AMBIGUOUS_HOST("Bracket an IPv6 address, for example http://[::1]:8080"),
    INVALID_PORT("The port must be a number between 1 and 65535"),
    QUERY("Remove the ?query from the address"),
    FRAGMENT("Remove the #fragment from the address"),
    INVALID_PATH("The path prefix must be plain path segments, such as /hermes"),
    MALFORMED("That is not a gateway address the app can read"),
}

/** The outcome of [GatewayUrl.parse]: one normalised address, or one specific refusal. */
sealed interface GatewayUrlResult {
    data class Valid(val url: GatewayUrl) : GatewayUrlResult
    data class Invalid(val rejection: GatewayRejection) : GatewayUrlResult
}
