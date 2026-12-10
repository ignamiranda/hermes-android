package io.github.ignamiranda.hermesandroid.webview

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The link rule, pinned per branch: the shell's own origin stays in the WebView, everything else
 * leaves for the phone. No WebView, no Android — the decision is a pure function.
 */
class LinkPolicyTest {

    private val origin = "http://127.0.0.1:41234/"

    @Test
    fun `the shell origin loads in the webview`() {
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide(origin, origin))
        assertEquals(
            LinkDecision.LOAD_IN_WEBVIEW,
            LinkPolicy.decide("http://127.0.0.1:41234/settings/machines", origin),
        )
    }

    @Test
    fun `localhost and 127_0_0_1 are the same shell`() {
        assertEquals(
            LinkDecision.LOAD_IN_WEBVIEW,
            LinkPolicy.decide("http://localhost:41234/chats/1", origin),
        )
    }

    @Test
    fun `a different loopback port is not the shell`() {
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("http://127.0.0.1:41235/", origin),
        )
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("https://127.0.0.1:41234/", origin),
        )
    }

    @Test
    fun `an outside https link opens in the browser`() {
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("https://github.com/NousResearch/hermes-agent", origin),
        )
    }

    @Test
    fun `an outside http link opens in the browser`() {
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("http://example.com/docs", origin),
        )
    }

    @Test
    fun `mailto tel and intent leave for the phone`() {
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("mailto:someone@example.com", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("tel:+15551234567", origin))
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide(
                "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end",
                origin,
            ),
        )
    }

    @Test
    fun `other non-http schemes leave for the phone`() {
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("sms:+15551234567", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("smsto:+15551234567", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("market://details?id=x", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("file:///sdcard/secret.txt", origin))
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("data:text/html,<p>hi</p>", origin),
        )
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("blob:http://127.0.0.1:41234/abc", origin),
        )
    }

    @Test
    fun `about blank loads in the webview`() {
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("about:blank", origin))
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("about:blank#top", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("about:config", origin))
    }

    @Test
    fun `a relative link resolves against the shell and loads in the webview`() {
        assertEquals(
            "http://127.0.0.1:41234/settings/machines",
            LinkPolicy.resolve("settings/machines", origin),
        )
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("settings/machines", origin))
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("#top", origin))
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("?q=1", origin))
    }

    @Test
    fun `a protocol-relative link resolves and then leaves`() {
        // Protocol-relative inherits the base scheme, so this is http://example.com/x — still
        // not the shell, so it leaves.
        assertEquals("http://example.com/x", LinkPolicy.resolve("//example.com/x", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("//example.com/x", origin))
    }

    @Test
    fun `scheme case does not matter`() {
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("HTTPS://EXAMPLE.COM/x", origin))
        assertEquals(LinkDecision.OPEN_EXTERNALLY, LinkPolicy.decide("MailTo:a@b.example", origin))
    }

    @Test
    fun `without a known origin nothing is the shell`() {
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("http://127.0.0.1:41234/", null),
        )
        assertEquals(
            LinkDecision.OPEN_EXTERNALLY,
            LinkPolicy.decide("https://example.com/", null),
        )
    }

    @Test
    fun `blank input never leaves the app`() {
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("", origin))
        assertEquals(LinkDecision.LOAD_IN_WEBVIEW, LinkPolicy.decide("   ", origin))
    }
}
