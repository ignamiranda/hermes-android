package io.github.ignamiranda.hermesandroid.webview

import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.ignamiranda.hermesandroid.MainActivity
import io.github.ignamiranda.hermesandroid.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Criterion: back navigates the app's history and exits the standard way at the root.
 *
 * Two presses against the real activity: the first walks the WebView back (the activity stays),
 * the second finds it at the root and finishes it — no double-tap-to-exit, matching Android 10.
 *
 * Written but NOT run in this environment (no emulator, no device attached).
 */
@RunWith(AndroidJUnit4::class)
class BackNavigationTest {

    @Test
    fun backWalksTheHistoryThenFinishesTheActivity() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            await(scenario, "the shell never loaded") { activity ->
                urlOf(activity)?.startsWith("http://127.0.0.1:") == true
            }
            // Wait for the first page to be *committed*, not just requested. The WebView
            // replaces a still-pending entry rather than stacking on it, so a second load issued
            // while `url` is already set but the back-forward list is still empty leaves no
            // history at all (measured on Android 15: entries=0 at 10–70% progress).
            await(scenario, "the shell page never committed") { activity ->
                activity.findViewById<WebView>(R.id.webview).copyBackForwardList().size >= 1
            }

            scenario.onActivity { activity ->
                val webView = activity.findViewById<WebView>(R.id.webview)
                assertTrue(
                    "MainActivity must install the shell's WebViewClient",
                    webView.webViewClient is ShellWebViewClient,
                )
                // A second history entry the webapp's router cannot rewrite. Loading another SPA
                // path is not reliable here: the bundle normalises the URL on boot (replaceState),
                // which leaves no back entry — so use a document that is unambiguously a second
                // page in WebView history.
                webView.loadUrl("about:blank")
            }

            await(scenario, "the second page never became history") { canGoBackOf(it) }

            val finishingAfterFirstPress = AtomicBoolean(true)
            scenario.onActivity { activity ->
                activity.onBackPressed()
                finishingAfterFirstPress.set(activity.isFinishing)
            }
            assertFalse("the first back must not exit the app", finishingAfterFirstPress.get())

            await(scenario, "back did not walk the history") { !canGoBackOf(it) }

            val finishingAfterSecondPress = AtomicBoolean(false)
            scenario.onActivity { activity ->
                activity.onBackPressed()
                finishingAfterSecondPress.set(activity.isFinishing)
            }
            assertTrue("back at the root must finish the activity", finishingAfterSecondPress.get())
        }
    }

    private fun await(
        scenario: ActivityScenario<MainActivity>,
        message: String,
        probe: (MainActivity) -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            var satisfied = false
            scenario.onActivity { satisfied = probe(it) }
            if (satisfied) return
            Thread.sleep(250)
        }
        throw AssertionError(message)
    }

    private fun urlOf(activity: MainActivity): String? =
        activity.findViewById<WebView>(R.id.webview).url

    private fun canGoBackOf(activity: MainActivity): Boolean =
        activity.findViewById<WebView>(R.id.webview).canGoBack()

    /** `document.readyState` of the shell page, read synchronously enough for a poll loop. */
    private fun documentReadyState(activity: MainActivity): String? {
        val webView = activity.findViewById<WebView>(R.id.webview)
        val result = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val latch = java.util.concurrent.CountDownLatch(1)
        webView.evaluateJavascript("document.readyState") { value ->
            result.set(value?.trim('"'))
            latch.countDown()
        }
        return if (latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) result.get() else null
    }
}
