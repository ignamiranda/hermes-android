package io.github.ignamiranda.hermesandroid

import android.webkit.WebView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Device test for the shell's one promise in ticket 2: the WebView renders the document served
 * from the in-process Ktor server on 127.0.0.1, not a remote gateway.
 *
 * Written but NOT run in this environment (no emulator, no device attached); CI runs it on an
 * emulator. Requires the staged bundle, so `:app:assembleDebugAndroidTest` depends on
 * `:app:stageWebapp`.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityTest {

    @Test
    fun webViewLoadsTheLocallyServedDocument() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val deadline = System.currentTimeMillis() + 30_000
            var currentUrl: String? = null
            while (System.currentTimeMillis() < deadline) {
                scenario.onActivity { activity ->
                    currentUrl = activity.findViewById<WebView>(R.id.webview).url
                }
                if (currentUrl?.startsWith("http://127.0.0.1:") == true) break
                Thread.sleep(250)
            }
            assertTrue(
                "WebView should load the local shell, was: $currentUrl",
                currentUrl?.startsWith("http://127.0.0.1:") == true,
            )

            // The served document must be the bundle's index with the boot globals injected.
            // `url` starts changing before the document is parsed, so poll for the global rather
            // than reading it once — an immediate read legitimately sees an empty document.
            val surface = pollJavascript(
                scenario,
                "String(window.__HERMES_UI_SURFACE__)",
                deadlineMillis = 30_000,
            ) { value -> value?.contains("webapp") == true }
            assertTrue("expected the webapp boot globals, got: $surface", surface?.contains("webapp") == true)

            val origin = evaluateJavascript(scenario, "window.location.origin")
            assertTrue("document origin should be loopback, was: $origin", origin?.contains("127.0.0.1") == true)
        }
    }

    /** Evaluates [script] until [accept] says the value is right, or the deadline passes. */
    private fun pollJavascript(
        scenario: ActivityScenario<MainActivity>,
        script: String,
        deadlineMillis: Long,
        accept: (String?) -> Boolean,
    ): String? {
        val deadline = System.currentTimeMillis() + deadlineMillis
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            last = evaluateJavascript(scenario, script)
            if (accept(last)) return last
            Thread.sleep(200)
        }
        return last
    }

    private fun evaluateJavascript(scenario: ActivityScenario<MainActivity>, script: String): String? {
        val result = AtomicReference<String?>(null)
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            activity.findViewById<WebView>(R.id.webview).evaluateJavascript(script) { value ->
                result.set(value)
                latch.countDown()
            }
        }
        assertTrue("timed out evaluating: $script", latch.await(10, TimeUnit.SECONDS))
        return result.get()
    }
}
