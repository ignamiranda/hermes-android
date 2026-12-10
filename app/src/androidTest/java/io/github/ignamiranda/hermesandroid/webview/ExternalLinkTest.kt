package io.github.ignamiranda.hermesandroid.webview

import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Criterion: an outside link opens in the phone browser, not the WebView.
 *
 * The client is the glue around [LinkPolicy]; a recording launcher stands in for the phone so the
 * test asserts the intent the app actually builds (`ACTION_VIEW` with the link as data) and the
 * `true` return that stops the WebView from navigating.
 *
 * Written but NOT run in this environment (no emulator, no device attached).
 */
@RunWith(AndroidJUnit4::class)
class ExternalLinkTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val origin = "http://127.0.0.1:41234/"

    @Test
    fun outsideLinkOpensAnActionViewIntentAndStopsTheWebView() {
        val opened = AtomicReference<Intent?>(null)
        val client = ShellWebViewClient(
            context = context,
            shellOrigin = { origin },
            openExternally = { intent -> opened.set(intent); true },
        )

        val handled = client.shouldOverrideUrlLoading(null, request("https://example.com/docs"))

        assertTrue("the WebView must not navigate to an outside link", handled)
        val intent = opened.get()
        assertNotNull("no intent was launched", intent)
        assertEquals(Intent.ACTION_VIEW, intent!!.action)
        assertEquals(Uri.parse("https://example.com/docs"), intent.data)
    }

    @Test
    fun mailtoAndTelAlsoLeaveTheApp() {
        for (link in listOf("mailto:someone@example.com", "tel:+15551234567")) {
            val opened = AtomicReference<Intent?>(null)
            val client = ShellWebViewClient(
                context = context,
                shellOrigin = { origin },
                openExternally = { intent -> opened.set(intent); true },
            )

            assertTrue(link, client.shouldOverrideUrlLoading(null, request(link)))
            assertEquals(Intent.ACTION_VIEW, opened.get()!!.action)
        }
    }

    @Test
    fun theShellOriginStaysInTheWebView() {
        val opened = AtomicReference<Intent?>(null)
        val client = ShellWebViewClient(
            context = context,
            shellOrigin = { origin },
            openExternally = { intent -> opened.set(intent); true },
        )

        val handled = client.shouldOverrideUrlLoading(null, request("$origin/settings/machines"))

        assertFalse("the shell's own page must load in-app", handled)
        assertNull("nothing should have been launched", opened.get())
    }

    @Test
    fun aSubframeIsLeftToThePage() {
        val opened = AtomicReference<Intent?>(null)
        val client = ShellWebViewClient(
            context = context,
            shellOrigin = { origin },
            openExternally = { intent -> opened.set(intent); true },
        )

        val handled = client.shouldOverrideUrlLoading(
            null,
            request("https://example.com/embed", mainFrame = false),
        )

        assertFalse(handled)
        assertNull(opened.get())
    }

    @Test
    fun aFailedMainFrameAsksTheHostToDrawTheErrorPage() {
        val failedOn = AtomicReference<String?>(null)
        val client = ShellWebViewClient(
            context = context,
            shellOrigin = { origin },
            onUnreachable = { url -> failedOn.set(url) },
        )

        client.onMainFrameError(null, "$origin/", "net::ERR_CONNECTION_REFUSED")

        assertEquals("$origin/", failedOn.get())
    }

    private fun request(url: String, mainFrame: Boolean = true): WebResourceRequest =
        FakeRequest(Uri.parse(url), mainFrame)

    private class FakeRequest(
        private val uri: Uri,
        private val mainFrame: Boolean,
    ) : WebResourceRequest {
        override fun getUrl(): Uri = uri
        override fun isForMainFrame(): Boolean = mainFrame
        override fun isRedirect(): Boolean = false
        override fun hasGesture(): Boolean = true
        override fun getMethod(): String = "GET"
        override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
    }
}
