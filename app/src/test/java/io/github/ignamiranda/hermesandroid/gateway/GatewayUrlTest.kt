package io.github.ignamiranda.hermesandroid.gateway

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gateway address rules, JVM only: what a valid address normalises to, and the specific
 * reason each malformed one is refused. No Android, no network.
 */
class GatewayUrlTest {

    private fun valid(raw: String): GatewayUrl {
        val result = GatewayUrl.parse(raw)
        assertTrue("expected $raw to be accepted, got $result", result is GatewayUrlResult.Valid)
        return (result as GatewayUrlResult.Valid).url
    }

    private fun rejection(raw: String): GatewayRejection {
        val result = GatewayUrl.parse(raw)
        assertTrue("expected $raw to be refused, got $result", result is GatewayUrlResult.Invalid)
        return (result as GatewayUrlResult.Invalid).rejection
    }

    @Test
    fun `a bare host becomes a normalised http base url`() {
        val url = valid("http://192.168.1.10:8080")
        assertEquals("http", url.scheme)
        assertEquals("192.168.1.10", url.host)
        assertEquals(8080, url.port)
        assertEquals("", url.pathPrefix)
        assertEquals("http://192.168.1.10:8080", url.baseUrl)
    }

    @Test
    fun `trailing slashes are stripped so joining a path never doubles them`() {
        assertEquals("http://hermes.local", valid("http://hermes.local/").baseUrl)
        assertEquals("http://hermes.local", valid("http://hermes.local///").baseUrl)
        assertEquals("https://hermes.local", valid("https://hermes.local").baseUrl)
    }

    @Test
    fun `a path prefix is kept and its trailing slash is stripped`() {
        val url = valid("https://gateway.example.com/hermes/")
        assertEquals("/hermes", url.pathPrefix)
        assertEquals("https://gateway.example.com/hermes", url.baseUrl)
    }

    @Test
    fun `a nested path prefix is kept`() {
        val url = valid("http://gateway.example.com:9000/a/b/")
        assertEquals("/a/b", url.pathPrefix)
        assertEquals("http://gateway.example.com:9000/a/b", url.baseUrl)
    }

    @Test
    fun `scheme and host are lowercased`() {
        val url = valid("HTTPS://Hermes.Local:8443/Hermes")
        assertEquals("https", url.scheme)
        assertEquals("hermes.local", url.host)
        assertEquals("/Hermes", url.pathPrefix)
        assertEquals("https://hermes.local:8443/Hermes", url.baseUrl)
    }

    @Test
    fun `the scheme default port is dropped`() {
        assertEquals("http://hermes.local", valid("http://hermes.local:80").baseUrl)
        assertEquals("https://hermes.local", valid("https://hermes.local:443").baseUrl)
        assertNull(valid("https://hermes.local:443").port)
        assertEquals(8443, valid("https://hermes.local:8443").port)
    }

    @Test
    fun `an ipv6 literal keeps its brackets`() {
        val url = valid("http://[::1]:8080/hermes")
        assertEquals("[::1]", url.host)
        assertEquals(8080, url.port)
        assertEquals("http://[::1]:8080/hermes", url.baseUrl)
        assertEquals("http://[::1]:8080/hermes/api/health", url.url("/api/health"))
    }

    @Test
    fun `an ipv6 literal without a port is accepted`() {
        assertEquals("http://[fe80::1]", valid("http://[fe80::1]").baseUrl)
    }

    @Test
    fun `plain http is reported for the warning, https is not`() {
        assertTrue(valid("http://hermes.local").isPlainHttp)
        assertFalse(valid("https://hermes.local").isPlainHttp)
    }

    @Test
    fun `health and other paths join onto the prefix`() {
        val url = valid("http://gateway.local/hermes")
        assertEquals("http://gateway.local/hermes/api/health", url.url("/api/health"))
        assertEquals("http://gateway.local/hermes/api", url.url("api"))
        assertEquals("http://gateway.local/hermes/", url.url("/"))
        assertEquals("http://gateway.local/api", valid("http://gateway.local").url("/api"))
    }

    @Test
    fun `surrounding whitespace is tolerated, inner whitespace is not`() {
        assertEquals("http://hermes.local", valid("  http://hermes.local  ").baseUrl)
        assertEquals(GatewayRejection.WHITESPACE, rejection("http://her mes.local"))
    }

    @Test
    fun `a blank address is refused`() {
        assertEquals(GatewayRejection.EMPTY, rejection(""))
        assertEquals(GatewayRejection.EMPTY, rejection("   "))
    }

    @Test
    fun `an address without a scheme is refused, not guessed at`() {
        assertEquals(GatewayRejection.MISSING_SCHEME, rejection("hermes.local:8080"))
        assertEquals(GatewayRejection.MISSING_SCHEME, rejection("192.168.1.10"))
        assertEquals(GatewayRejection.MISSING_SCHEME, rejection("http:/hermes.local"))
    }

    @Test
    fun `non-http schemes are refused`() {
        assertEquals(GatewayRejection.UNSUPPORTED_SCHEME, rejection("ftp://hermes.local"))
        assertEquals(GatewayRejection.UNSUPPORTED_SCHEME, rejection("file:///sdcard/hermes"))
        assertEquals(GatewayRejection.UNSUPPORTED_SCHEME, rejection("ws://hermes.local:8080"))
    }

    @Test
    fun `userinfo is refused because the shell stores no credentials`() {
        assertEquals(GatewayRejection.CREDENTIALS, rejection("http://user:secret@hermes.local"))
        assertEquals(GatewayRejection.CREDENTIALS, rejection("https://token@hermes.local"))
    }

    @Test
    fun `a query or fragment is refused`() {
        assertEquals(GatewayRejection.QUERY, rejection("http://hermes.local/?token=1"))
        assertEquals(GatewayRejection.FRAGMENT, rejection("http://hermes.local/#setup"))
    }

    @Test
    fun `a missing host is refused`() {
        assertEquals(GatewayRejection.MISSING_HOST, rejection("http:///hermes"))
        assertEquals(GatewayRejection.MISSING_HOST, rejection("http://:8080"))
    }

    @Test
    fun `ports outside the valid range or not numeric are refused`() {
        assertEquals(GatewayRejection.INVALID_PORT, rejection("http://hermes.local:0"))
        assertEquals(GatewayRejection.INVALID_PORT, rejection("http://hermes.local:70000"))
        assertEquals(GatewayRejection.INVALID_PORT, rejection("http://hermes.local:http"))
        assertEquals(GatewayRejection.INVALID_PORT, rejection("http://hermes.local:"))
    }

    @Test
    fun `an unbracketed ipv6 literal is refused with a hint`() {
        assertEquals(GatewayRejection.AMBIGUOUS_HOST, rejection("http://::1:8080"))
    }

    @Test
    fun `dot segments and doubled slashes in the prefix are refused`() {
        assertEquals(GatewayRejection.INVALID_PATH, rejection("http://hermes.local/a/../b"))
        assertEquals(GatewayRejection.INVALID_PATH, rejection("http://hermes.local/./b"))
        assertEquals(GatewayRejection.INVALID_PATH, rejection("http://hermes.local//a"))
        assertEquals(GatewayRejection.INVALID_PATH, rejection("http://hermes.local/a%zz"))
    }

    @Test
    fun `a malformed host is refused`() {
        assertEquals(GatewayRejection.INVALID_HOST, rejection("http://-bad-.local"))
        assertEquals(GatewayRejection.INVALID_HOST, rejection("http://hermés.local"))
        assertEquals(GatewayRejection.MALFORMED, rejection("http://[::1"))
    }

    @Test
    fun `two parses of the same gateway are equal`() {
        assertEquals(valid("http://Hermes.Local:8080/"), valid("http://hermes.local:8080"))
        assertEquals(valid("https://h").hashCode(), valid("https://h/").hashCode())
        assertNotEquals(valid("http://hermes.local:8080"), valid("http://hermes.local:8081"))
    }

    @Test
    fun `each refusal carries a sentence the setup screen can show`() {
        for (rejection in GatewayRejection.entries) {
            assertTrue("${rejection.name} needs a message", rejection.message.isNotBlank())
        }
    }
}
