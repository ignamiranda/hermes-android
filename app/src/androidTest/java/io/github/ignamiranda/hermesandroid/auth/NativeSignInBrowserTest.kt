package io.github.ignamiranda.hermesandroid.auth

import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.Intents.intended
import androidx.test.espresso.intent.Intents.intending
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import io.github.ignamiranda.hermesandroid.MainActivity
import io.github.ignamiranda.hermesandroid.R
import io.github.ignamiranda.hermesandroid.fakegateway.FakeGateway
import io.github.ignamiranda.hermesandroid.gateway.GatewayPrefs
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrlResult
import io.github.ignamiranda.hermesandroid.gateway.LauncherActivity
import io.github.ignamiranda.hermesandroid.shell.ShellRuntime
import org.hamcrest.Description
import org.hamcrest.TypeSafeMatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * The browser round trip on a device: tap Sign in, read the `ACTION_VIEW` intent the app fires,
 * then stand in for the browser against the fake gateway until the page is signed in.
 *
 * **This test has not been run.** Device runs are serialised by the orchestrator and no
 * `connectedDebugAndroidTest` was permitted for this ticket, so nothing here is claimed as passing.
 * It also cannot prove the *real* round trip by itself: that needs a browser app to follow the
 * gateway's `302` to `http://127.0.0.1:<shell port>/callback` and a real gateway whose provider
 * actually authenticates a password. Those two hops are the manual v1 gate on the reference phone
 * (issue #12); everything between them — the authorize URL the app builds, the state it issues,
 * the exchange, the session, and the reload that carries the credential into the page — is what
 * this test drives.
 *
 * Espresso-Intents, not a browser, receives the ACTION_VIEW: the intent is captured before the
 * system resolves it, which is exactly the seam the app owns.
 */
@RunWith(AndroidJUnit4::class)
class NativeSignInBrowserTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var gateway: FakeGateway

    @Before
    fun prepare() {
        GatewayPrefs.prefs(context).edit().clear().commit()
        ShellAuth.resetForTest()
        finishEverything()
        gateway = FakeGateway(
            // This test is the password-provider path. FakeGateway's default config advertises two
            // providers (nous + password), and an unnamed provider on a multi-provider gateway
            // legitimately reaches the chooser — upstream renders one rather than guessing. With a
            // single password provider, `/auth/native/authorize` must go straight to `/login` with
            // the broker handle (`dashboard_auth/routes.py:423-427`).
            providers = listOf(FakeGateway.Provider("password", "Password", supportsPassword = true)),
        ).also { it.start() }
        GatewayPrefs.store(context).save(
            (GatewayUrl.parse(gateway.origin) as GatewayUrlResult.Valid).url,
        )
        Intents.init()
    }

    @After
    fun tearDown() {
        Intents.release()
        finishEverything()
        ShellAuth.resetForTest()
        ShellRuntime.stop()
        gateway.stop()
        GatewayPrefs.prefs(context).edit().clear().commit()
    }

    @Test
    fun theSystemBrowserRoundTripSignsTheShellIn() {
        // No browser app is launched: Espresso-Intents captures the start, which is the seam the
        // app owns. A real browser following the gateway's redirect is the manual v1 gate.
        intending(hasAction(Intent.ACTION_VIEW)).respondWith(ActivityResult(Activity.RESULT_OK, null))

        startFromLauncher()
        awaitResumed(MainActivity::class.java, timeoutMillis = 30_000)

        // The page starts signed out, so the native panel is what the user sees.
        onView(withId(R.id.sign_in_button)).perform(click())

        val authorizeUrl = captureBrowserIntent()
        assertTrue(
            "sign-in must open the gateway's broker endpoint in the system browser, was $authorizeUrl",
            authorizeUrl.startsWith(gateway.url("/auth/native/authorize"))
        )
        assertTrue(
            "the challenge must be S256",
            authorizeUrl.contains("code_challenge_method=S256"),
        )
        val redirect = URLDecoder.decode(authorizeUrl.substringAfter("redirect_uri=").substringBefore('&'), "UTF-8")
        assertEquals(
            "the callback must be the app's own loopback origin",
            "http://127.0.0.1:${ShellRuntime.port}/callback",
            redirect,
        )

        // Stand in for the browser: the gateway's broker start, the password form, and the
        // redirect it produces — the app's own callback.
        val callback = drivePasswordFlow(authorizeUrl)
        val page = httpGet(callback)
        assertTrue(
            "the shell must tell the user to return to the app, was: ${page.take(120)}",
            page.contains("return to the Hermes app"),
        )

        val signedIn = awaitSignedIn(timeoutMillis = 30_000)
        assertTrue("the shell did not accept the callback: ${callback}", signedIn)
        assertNotNull("a token must follow the callback", ShellAuth.signIn().tokens.get())

        // The panel is gone, so the next page load is the signed-in one.
        val resumed = awaitResumed(MainActivity::class.java, timeoutMillis = 5_000)
        val panel = resumed.findViewById<android.view.View>(R.id.sign_in_panel)
        assertEquals(
            "the sign-in panel must be hidden once a session exists",
            android.view.View.GONE,
            panel.visibility,
        )
    }

    // --- the browser stand-in, on the device's own loopback --------------------------------

    /** GET the authorize URL, POST the password form, return the callback URL the gateway sends. */
    private fun drivePasswordFlow(authorizeUrl: String): String {
        val loginLocation = httpGet(authorizeUrl) { connection ->
            assertEquals(302, connection.responseCode)
            connection.getHeaderField("Location")!!
        }
        assertTrue(
            "a password provider lands on /login with the broker handle, was $loginLocation",
            loginLocation.startsWith("/login?broker="),
        )
        val broker = URLDecoder.decode(loginLocation.substringAfter("broker="), "UTF-8")

        val form = "provider=${gateway.passwordProvider.name}" +
            "&username=${FakeGateway.DEFAULT_USER}" +
            "&password=${FakeGateway.DEFAULT_PASSWORD}" +
            "&broker=${Uri.encode(broker)}"
        return httpPost(gateway.url("/auth/password-login"), form) { connection ->
            assertEquals(302, connection.responseCode)
            connection.getHeaderField("Location")!!
        }
    }

    private fun httpGet(url: String): String = httpGet(url) { connection ->
        assertEquals(200, connection.responseCode)
        connection.getInputStream().bufferedReader().readText()
    }

    private fun <T> httpGet(url: String, read: (HttpURLConnection) -> T): T =
        open(url).useConnection(read)

    private fun <T> httpPost(url: String, body: String, read: (HttpURLConnection) -> T): T =
        open(url).useConnection { connection ->
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.outputStream.use { it.write(body.toByteArray()) }
            read(connection)
        }

    private fun open(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 10_000
        }

    private inline fun <T> HttpURLConnection.useConnection(block: (HttpURLConnection) -> T): T =
        try {
            block(this)
        } finally {
            disconnect()
        }

    // --- activity and intent helpers ---------------------------------------------------------

    /** The URI of the ACTION_VIEW the app fired, captured through Espresso-Intents. */
    private fun captureBrowserIntent(): String {
        val captured = arrayOfNulls<String>(1)
        val recorder = object : TypeSafeMatcher<Intent>() {
            override fun describeTo(description: Description) {
                description.appendText("an ACTION_VIEW intent with a URL")
            }

            override fun matchesSafely(item: Intent): Boolean {
                if (item.action != Intent.ACTION_VIEW) return false
                captured[0] = item.dataString ?: return false
                return true
            }
        }
        intended(recorder)
        val url = captured[0]
        if (url == null) fail("the app never fired an ACTION_VIEW browser intent")
        return url!!
    }

    private fun awaitSignedIn(timeoutMillis: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (ShellAuth.signIn().isSignedIn) return true
            Thread.sleep(100)
        }
        return false
    }

    private fun startFromLauncher() {
        instrumentation.runOnMainSync {
            context.startActivity(
                Intent(context, LauncherActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
        }
    }

    private fun awaitResumed(expected: Class<out Activity>, timeoutMillis: Long): Activity {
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
