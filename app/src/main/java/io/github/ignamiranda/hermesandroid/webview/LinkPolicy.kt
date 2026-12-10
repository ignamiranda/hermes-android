package io.github.ignamiranda.hermesandroid.webview

import java.net.URI
import java.net.URISyntaxException

/** Where a navigation the WebView wants to make should actually happen. */
enum class LinkDecision {
    /** The shell's own page: let the WebView navigate. */
    LOAD_IN_WEBVIEW,

    /** Anything else: hand it to the phone (browser, mail app, dialer, Play Store). */
    OPEN_EXTERNALLY,
}

/**
 * Decides whether a URL belongs in the shell's WebView or in another app.
 *
 * The rule is the one a browser shell needs and nothing more:
 *
 *  - the shell's own loopback origin loads in-app — that is the bundled webapp talking to
 *    itself, and bouncing it to Chrome would lose the injected session;
 *  - `http`/`https` anywhere else opens in the phone's browser;
 *  - every other scheme (`mailto:`, `tel:`, `intent:`, and whatever a link claims) opens there
 *    too: the WebView cannot service those, and silently dropping them is the bug;
 *  - `about:blank` loads in-app, because code that clears a page uses it.
 *
 * The decision is a pure function of the URL and the origin, so the JVM suite can pin every
 * branch without a WebView.
 */
object LinkPolicy {

    private const val HTTP = "http"
    private const val HTTPS = "https"
    private const val ABOUT = "about"
    private const val BLANK = "about:blank"

    /**
     * The decision for [url] when the shell serves from [shellOrigin] (e.g.
     * `http://127.0.0.1:41234/`). A null origin means the shell is not up yet, so nothing can be
     * recognised as its own page and every `http`/`https` link goes out.
     */
    fun decide(url: String, shellOrigin: String?): LinkDecision {
        val resolved = resolve(url, shellOrigin) ?: return LinkDecision.LOAD_IN_WEBVIEW
        val scheme = schemeOf(resolved) ?: return LinkDecision.LOAD_IN_WEBVIEW
        return when (scheme) {
            ABOUT -> if (isAboutBlank(resolved)) LinkDecision.LOAD_IN_WEBVIEW else LinkDecision.OPEN_EXTERNALLY
            HTTP, HTTPS ->
                if (sameOrigin(resolved, shellOrigin)) LinkDecision.LOAD_IN_WEBVIEW
                else LinkDecision.OPEN_EXTERNALLY
            // javascript:, data:, blob:, file:, content:, chrome:, mailto:, tel:, intent: —
            // the WebView either cannot render these or must not, so the phone decides.
            else -> LinkDecision.OPEN_EXTERNALLY
        }
    }

    /**
     * Resolves [url] against [baseUrl] the way a document would: `#top`, `settings/machines` and
     * `//example.com/x` all become absolute. Returns null when [url] is blank, and leaves an
     * unparseable URL untouched so the caller still gets a decision rather than a crash.
     */
    fun resolve(url: String, baseUrl: String?): String? {
        val raw = url.trim()
        if (raw.isEmpty()) return null
        if (baseUrl.isNullOrBlank()) return raw
        return try {
            val base = URI(baseUrl)
            if (base.isAbsolute) base.resolve(raw).toString() else raw
        } catch (e: URISyntaxException) {
            raw
        } catch (e: IllegalArgumentException) {
            raw
        }
    }

    /**
     * `http://host:port` comparison on scheme, host and effective port. `localhost` and
     * `127.0.0.1` are the same server on this device (the shell binds 127.0.0.1, but upstream
     * code or a redirect can spell it either way), so they compare equal.
     */
    fun sameOrigin(url: String, shellOrigin: String?): Boolean {
        if (shellOrigin.isNullOrBlank()) return false
        val candidate = host(url) ?: return false
        val shell = host(shellOrigin) ?: return false
        return candidate.scheme == shell.scheme &&
            sameHost(candidate.host, shell.host) &&
            effectivePort(candidate) == effectivePort(shell)
    }

    /** The lowercased RFC 3986 scheme, or null when [url] is relative (no scheme). */
    internal fun schemeOf(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        val scheme = url.substring(0, colon)
        // `notes/a:b` is a relative path, not a scheme: a scheme is ALPHA *( ALPHA / DIGIT /
        // "+" / "-" / "." ), so anything containing '/' or starting with a digit is not one.
        if (!scheme.first().isLetter()) return null
        if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) return null
        return scheme.lowercase()
    }

    private fun isAboutBlank(url: String): Boolean =
        url.substringAfter(':', "").substringBefore('#').trim().equals("blank", ignoreCase = true)

    private fun host(url: String): Host? = try {
        val uri = URI(url)
        uri.host?.let { Host(uri.scheme?.lowercase() ?: "", it, uri.port) }
    } catch (e: URISyntaxException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    private fun sameHost(a: String, b: String): Boolean {
        val left = normalizeHost(a)
        val right = normalizeHost(b)
        if (left == right) return true
        return left in LOOPBACK_NAMES && right in LOOPBACK_NAMES
    }

    private fun normalizeHost(host: String): String =
        host.trim().removePrefix("[").removeSuffix("]").removeSuffix(".").lowercase()

    private fun effectivePort(host: Host): Int = when {
        host.port >= 0 -> host.port
        host.scheme == HTTPS -> 443
        else -> 80
    }

    private val LOOPBACK_NAMES = setOf("127.0.0.1", "localhost", "::1")

    private data class Host(val scheme: String, val host: String, val port: Int)
}
