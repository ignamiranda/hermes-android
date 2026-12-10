package io.github.ignamiranda.hermesandroid.gateway

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ignamiranda.hermesandroid.MainActivity
import io.github.ignamiranda.hermesandroid.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Device test for ticket 4's whole flow: first launch lands on the shell's own gateway screen
 * before any Hermes UI, a plain-HTTP gateway is accepted after the unencrypted-traffic warning,
 * exactly one URL is saved, and a relaunch goes straight to MainActivity.
 *
 * Written and compiled, NOT run here: there is no emulator and no device attached. CI runs it on
 * an emulator with the staged bundle.
 */
@RunWith(AndroidJUnit4::class)
class GatewaySetupFlowTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var prefs: SharedPreferences

    @Before
    fun clearSavedGateway() {
        prefs = GatewayPrefs.prefs(context)
        prefs.edit().clear().commit()
        finishEverything()
    }

    @After
    fun tearDown() {
        finishEverything()
        prefs.edit().clear().commit()
    }

    @Test
    fun firstLaunchCollectsOneGatewayAndRelaunchSkipsSetup() {
        LocalHealthGateway(status = 200).use { gateway ->
            startFromHomeScreen()
            awaitResumed(GatewaySetupActivity::class.java)

            onView(withId(R.id.gateway_url)).perform(replaceText(gateway.baseUrl))
            onView(withId(R.id.gateway_save)).perform(click())

            // Plain HTTP is allowed only after the shell's own unencrypted-traffic warning.
            onView(withText(R.string.gateway_plain_http_continue)).perform(click())

            awaitResumed(MainActivity::class.java, timeoutMillis = 30_000)

            assertEquals("the probe must not retry", 1, gateway.requestCount)
            assertEquals(
                "exactly one key may be written",
                setOf(GatewayPrefs.KEY_URL),
                prefs.all.keys,
            )
            assertEquals(gateway.baseUrl, GatewayPrefs.store(context).read()?.baseUrl)
        }

        // Relaunch without the setup screen: a saved gateway goes straight to the shell UI.
        finishEverything()
        startFromHomeScreen()
        val resumed = awaitResumed(MainActivity::class.java, timeoutMillis = 30_000)
        assertEquals(MainActivity::class.java, resumed.javaClass)
    }

    private fun startFromHomeScreen() {
        instrumentation.runOnMainSync {
            context.startActivity(
                Intent(context, LauncherActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }

    private fun awaitResumed(expected: Class<out Activity>, timeoutMillis: Long = 15_000): Activity {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last: Activity? = null
        while (System.currentTimeMillis() < deadline) {
            val resumed = resumedActivity()
            if (resumed != null) {
                last = resumed
                if (expected.isInstance(resumed)) return resumed
            }
            Thread.sleep(100)
        }
        fail("expected ${expected.simpleName}, last resumed: ${last?.javaClass?.name}")
        throw AssertionError("unreachable")
    }

    private fun resumedActivity(): Activity? {
        var resumed: Activity? = null
        instrumentation.runOnMainSync {
            resumed = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .firstOrNull()
        }
        return resumed
    }

    private fun finishEverything() {
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED)
                .forEach { it.finish() }
        }
        Thread.sleep(200)
    }
}
