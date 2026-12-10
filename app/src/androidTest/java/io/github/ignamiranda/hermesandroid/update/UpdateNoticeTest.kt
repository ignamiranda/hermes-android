package io.github.ignamiranda.hermesandroid.update

import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ignamiranda.hermesandroid.MainActivity
import io.github.ignamiranda.hermesandroid.R
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device test for the visible notice: the banner shows over the shell for a newer release and
 * dismiss removes it. Dismissal persistence and the version matrix are JVM tests; this one only
 * proves the view actually appears and disappears.
 *
 * Written but NOT run in this environment (device runs are serialised by the orchestrator). The
 * notice is injected with a fixed release so the assertion never depends on GitHub or on a real
 * published version; the app's own launch check is removed first, if it managed to show one.
 */
@RunWith(AndroidJUnit4::class)
class UpdateNoticeTest {

    private val release = LatestRelease(
        tag = "v1.0.0.11",
        version = AppVersion(1, 0, 0, 11),
        htmlUrl = "https://github.com/ignamiranda/hermes-android/releases/tag/v1.0.0.11",
        apkUrl = null,
    )

    @Test
    fun bannerShowsForANewerReleaseAndDismissRemovesIt() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val nag = UpdateNagPolicy(InMemoryUpdateStateStore())

            scenario.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(R.id.shell_root)
                // The launch check may already have shown a banner; this test injects its own.
                root.findViewById<View>(R.id.update_notice)?.let(root::removeView)
                UpdateNotice.present(activity, release, nag)
            }

            onView(withId(R.id.update_notice)).check(matches(isDisplayed()))
            onView(withId(R.id.update_notice_title)).check(
                matches(
                    withText(
                        InstrumentationRegistry.getInstrumentation().targetContext
                            .getString(R.string.update_available_title, "1.0.0.11"),
                    ),
                ),
            )
            onView(withId(R.id.update_notice_get)).check(matches(isDisplayed()))

            onView(withId(R.id.update_notice_dismiss)).perform(click())

            onView(withId(R.id.update_notice)).check(doesNotExist())
        }
    }
}
