package io.github.ignamiranda.hermesandroid.webview

import org.junit.Assert.assertEquals
import org.junit.Test

/** Back walks the WebView's history first and only then leaves the app. */
class BackPolicyTest {

    @Test
    fun `history left means navigate back`() {
        assertEquals(BackAction.NAVIGATE_BACK, BackPolicy.actionFor(canGoBack = true))
    }

    @Test
    fun `at the root back finishes the activity`() {
        assertEquals(BackAction.FINISH_ACTIVITY, BackPolicy.actionFor(canGoBack = false))
    }
}
