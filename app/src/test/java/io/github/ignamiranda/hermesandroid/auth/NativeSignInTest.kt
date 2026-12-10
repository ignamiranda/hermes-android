package io.github.ignamiranda.hermesandroid.auth

import io.github.ignamiranda.hermesandroid.fakegateway.FakeGateway
import io.github.ignamiranda.hermesandroid.gateway.GatewayStore
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrlResult
import io.github.ignamiranda.hermesandroid.gateway.InMemoryKeyValueStore
import io.github.ignamiranda.hermesandroid.proxy.GatewayClient
import io.github.ignamiranda.hermesandroid.proxy.HttpProxy
import io.github.ignamiranda.hermesandroid.shell.BootGlobals
import io.github.ignamiranda.hermesandroid.shell.ShellServer
import io.github.ignamiranda.hermesandroid.shell.WebappBundle
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Ticket 7 at the spec's one seam: a password-provider sign-in through the gateway's own RFC 8252
 * broker flow, against the fake gateway, with the app's real `/callback` route and the real REST
 * proxy in the path.
 *
 * What a browser would do is done by this test with a plain HTTP client — GET the authorize URL,
 * POST the password form, follow the gateway's `302` to `http://127.0.0.1:<shell port>/callback` —
 * because that is exactly the sequence the system browser performs. Everything the app adds on
 * top (state validation, the token exchange, the in-memory session, the bearer the proxy sends
 * upstream) is the code under test, not a stub.
 *
 * The clock is shared: advancing [nowMs] moves both the fake gateway's TTLs and the flow's, so
 * refresh and expiry are exercised without sleeping.
 */
class NativeSignInTest {

    private var nowMs: Long = 1_700_000_000_000L

    private lateinit var gateway: FakeGateway
    private lateinit var preferences: InMemoryKeyValueStore
    private lateinit var store: GatewayStore
    private lateinit var shell: ShellServer
    private lateinit var signIn: NativeSignIn
    private lateinit var page: OkHttpClient
    private val outcomes = CopyOnWriteArrayList<SignInOutcome>()

    @Before
    fun setUp() {
        gateway = FakeGateway(clock = { nowMs }).also { it.start() }
        preferences = InMemoryKeyValueStore()
        store = GatewayStore(preferences).also { it.save(valid(gateway.origin)) }

        signIn = NativeSignIn(
            gateway = { store.read() },
            redirectBase = { "http://127.0.0.1:${shell.boundPort}" },
            clock = { nowMs },
        )
        signIn.onOutcome = { outcomes.add(it) }

        val credential = SessionCredential(signIn)
        shell = ShellServer(
            bundle = FIXTURE_BUNDLE,
            bootGlobals = BootGlobals(sessionScript = { basePath -> credential.injectedScript(basePath) }),
            extraRoutes = listOf(
                HttpProxy(GatewayClient(store), credential = credential),
                CallbackRoute { signIn },
            ),
        ).also { it.start() }

        page = OkHttpClient.Builder()
            .followRedirects(false)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        runCatching { shell.stop() }
        runCatching { gateway.stop() }
    }

    // --- the round trip ----------------------------------------------------------------------

    @Test
    fun `password sign-in through the shell callback yields a token the proxy sends as a bearer`() {
        // Before any sign-in there is no credential, so a protected route is a 401 the page can show.
        page.newCall(Request.Builder().url(shell.url("/api/echo")).build()).execute().use {
            assertEquals("an unauthenticated /api call must be a 401", 401, it.code)
        }

        // What the system browser does, up to the app's own loopback callback.
        val callbackUrl = passwordLoginCode()

        page.newCall(Request.Builder().url(callbackUrl).build()).execute().use {
            assertEquals("the shell must answer its own callback: ${it.code}", 200, it.code)
            assertTrue(
                "the browser page must tell the user to return to the app",
                it.body!!.string().contains("return to the Hermes app"),
            )
        }

        assertTrue("no session was kept after the exchange", signIn.isSignedIn)
        val token = signIn.currentAccessToken()
        assertNotNull("the flow must hold an access token", token)
        val bearer = token!!

        // ...and the token the flow minted is what the proxy puts on the wire, so the same route
        // now answers 200 — with or without the page's own copy of the header.
        page.newCall(
            Request.Builder().url(shell.url("/api/echo"))
                .header(SessionCredential.SESSION_HEADER, bearer)
                .build(),
        ).execute().use {
            assertEquals("a signed-in request must be a 200, was ${it.code}", 200, it.code)
            assertTrue(it.body!!.string().contains("\"path\":\"/api/echo\""))
        }

        val recorded = gateway.recorder.lastFor("/api/echo")
            ?: throw AssertionError("the fake gateway saw no /api/echo")
        assertEquals("the proxy must present the session as a bearer", "Bearer $bearer", recorded.authorization)
        assertNull("the page's own header must not reach the gateway", recorded.sessionToken)

        // The authorize leg really was the RFC 8252 one: S256, and the app's own loopback callback.
        val authorize = gateway.recorder.all.first { it.path == "/auth/native/authorize" }
        val query = authorize.query.orEmpty()
        assertTrue("the challenge method must be S256: $query", query.contains("code_challenge_method=S256"))
        assertTrue(
            "the redirect must be the shell's own callback: $query",
            URLDecoder.decode(query, "UTF-8").contains("redirect_uri=http://127.0.0.1:${shell.boundPort}/callback"),
        )
    }

    @Test
    fun `the proxy forwards the native token endpoints to the gateway`() {
        // "/auth/**" is in HttpProxy.PROXIED_PREFIXES; a page (or a future OAuth ticket) can use it
        // instead of the flow's direct leg. Prove it, rather than trusting the prefix list.
        page.newCall(
            Request.Builder().url(shell.url("/auth/native/token"))
                .post(
                    """{"code":"made-up","code_verifier":"made-up"}"""
                        .toRequestBody("application/json".toMediaType()),
                )
                .build(),
        ).execute().use { response ->
            assertEquals("the gateway's own refusal must reach the caller", 400, response.code)
            assertTrue(response.body!!.string().contains("Invalid or expired authorization code."))
        }
        assertEquals(
            "the request must have gone upstream",
            "/auth/native/token",
            gateway.recorder.lastFor("/auth/native/token")?.path,
        )
    }

    // --- state and code failures -------------------------------------------------------------

    @Test
    fun `a callback with a foreign state is refused and changes nothing`() {
        signIn.start(openBrowser = {}, provider = "password")

        page.newCall(
            Request.Builder().url(shell.url("/callback?code=made-up&state=not-this-flows-state")).build(),
        ).execute().use {
            assertEquals("a foreign state must be a 400", 400, it.code)
            assertTrue(it.body!!.string().contains("not a sign-in return"))
        }
        assertFalse(signIn.isSignedIn)
        assertNull(gateway.recorder.lastFor("/auth/native/token"))
    }

    @Test
    fun `a callback with no sign-in pending is refused`() {
        page.newCall(Request.Builder().url(shell.url("/callback?code=made-up&state=whatever")).build())
            .execute().use {
                assertEquals(400, it.code)
            }
        assertFalse(signIn.isSignedIn)
    }

    @Test
    fun `a replayed callback is refused because the state was consumed`() {
        // The first callback is accepted inside the helper.
        val callbackUrl = completePasswordSignIn()
        val token = signIn.currentAccessToken()
        assertNotNull("the accepted callback must have produced a session", token)

        page.newCall(Request.Builder().url(callbackUrl).build()).execute().use {
            assertEquals("a replayed callback must be a 400", 400, it.code)
            assertTrue(it.body!!.string().contains("not a sign-in return"))
        }
        assertEquals("the session must not change on a replay", token, signIn.currentAccessToken())
    }

    @Test
    fun `a wrong verifier consumes the code, and the right one cannot retry it`() {
        val code = passwordLoginCode()
        val startedAt = System.nanoTime()

        val wrong = signIn.redeem(code, "not-the-verifier")
        assertTrue("a wrong verifier must fail, was $wrong", wrong is SignInOutcome.Failed)
        assertEquals(SignInFailure.EXPIRED_CODE, (wrong as SignInOutcome.Failed).reason)

        // The gateway popped the code before comparing PKCE, so this is the same generic 400.
        val retry = signIn.redeem(code, signIn.pendingVerifierForTest() ?: "missing")
        assertTrue("a spent code must fail, was $retry", retry is SignInOutcome.Failed)
        assertEquals(SignInFailure.EXPIRED_CODE, (retry as SignInOutcome.Failed).reason)

        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("the refusal must be prompt, took ${elapsedMs}ms", elapsedMs < 5_000)
        assertFalse(signIn.isSignedIn)
    }

    @Test
    fun `a code past its 120 second window is refused through the callback route`() {
        val callbackUrl = completePasswordSignIn(acceptedAtCallback = false)
        nowMs += FakeGateway.CODE_TTL_MILLIS + 1_000

        page.newCall(Request.Builder().url(callbackUrl).build()).execute().use {
            assertEquals("the state is still this flow's, so the page is served", 200, it.code)
            assertTrue(
                "the page must say the sign-in did not complete",
                it.body!!.string().contains("could not be completed"),
            )
        }
        assertFalse(signIn.isSignedIn)
        assertTrue(
            "the app must be told the code expired, was $outcomes",
            outcomes.any { it is SignInOutcome.Failed && it.reason == SignInFailure.EXPIRED_CODE },
        )
    }

    @Test
    fun `a pending sign-in older than the gateway's window is refused without an exchange`() {
        val callbackUrl = completePasswordSignIn(acceptedAtCallback = false)
        nowMs += NativeSignIn.PENDING_TTL_MILLIS + 1_000

        page.newCall(Request.Builder().url(callbackUrl).build()).execute().use {
            assertEquals(400, it.code)
        }
        assertFalse(signIn.isSignedIn)
        assertNull(gateway.recorder.lastFor("/auth/native/token"))
    }

    // --- refresh ------------------------------------------------------------------------------

    @Test
    fun `refresh rotates the pair, retires the old access token, and stores the new refresh token`() {
        completePasswordSignIn()

        val first = signIn.currentAccessToken()!!
        assertEquals("the first token must work", 200, callGateway("/api/echo", first))

        // Just inside the one-hour access TTL but past the refresh skew: a refresh is due, and the
        // refresh token is still alive (the fake retires both with the same expiry).
        nowMs += 3_600_000 - 30_000
        val second = signIn.currentAccessToken()!!
        assertNotEquals("a refresh must mint a new access token", first, second)
        assertEquals("the rotated token must work", 200, callGateway("/api/echo", second))
        assertEquals("the old access token must be retired", 401, callGateway("/api/echo", first))

        // Another cycle: this only works if the *rotated* refresh token was persisted. Replaying
        // the spent one would revoke the whole session (fake GatewayCredentials.refresh).
        nowMs += 3_600_000 - 30_000
        val third = signIn.currentAccessToken()!!
        assertNotEquals(second, third)
        assertEquals("the twice-rotated token must work", 200, callGateway("/api/echo", third))
        assertEquals(401, callGateway("/api/echo", second))
    }

    @Test
    fun `a refresh the gateway refuses clears the session and tells the ui why`() {
        signIn.tokens.set(
            SessionTokens.Session(
                accessToken = "expired-access",
                refreshToken = "spent-refresh",
                expiresAtMillis = nowMs - 1,
                provider = "password",
                userId = null,
            ),
        )

        assertNull("an expired session with a dead refresh token is signed out", signIn.currentAccessToken())
        assertFalse(signIn.isSignedIn)
        assertTrue(
            "the ui must be told the session expired, was $outcomes",
            outcomes.any { it is SignInOutcome.Failed && it.reason == SignInFailure.SESSION_EXPIRED },
        )
    }

    // --- no persistence ----------------------------------------------------------------------

    @Test
    fun `a session never follows the saved gateway to another one`() {
        completePasswordSignIn()
        assertTrue(signIn.isSignedIn)

        // The user changes the gateway: the old bearer must not ride the new upstream leg.
        store.save((GatewayUrl.parse("http://127.0.0.1:1") as GatewayUrlResult.Valid).url)

        assertFalse("a session belongs to the gateway that minted it", signIn.isSignedIn)
        assertNull(signIn.currentAccessToken())
        assertNull("the served page must not carry another gateway's token", signIn.accessTokenInMemory())
    }

    @Test
    fun `the token never touches the shell's preferences, and a restart has no session`() {
        val before = preferences.snapshot()
        completePasswordSignIn()

        val session = signIn.tokens.get()
        assertNotNull("the exchange must have produced a session", session)
        val held = session!!
        val after = preferences.snapshot()

        assertEquals(
            "the sign-in must not add a preference key",
            setOf(GatewayStore.KEY_HOME_GATEWAY_URL),
            after.keys,
        )
        assertEquals("the sign-in must not change any stored value", before, after)
        assertFalse(
            "no stored value may contain the access token",
            after.values.any { it.contains(held.accessToken) },
        )
        val refresh = held.refreshToken
        if (refresh != null) {
            assertFalse(
                "no stored value may contain the refresh token",
                after.values.any { it.contains(refresh) },
            )
        }

        // The next process starts empty: a fresh flow over the same store has nothing to show.
        val restarted = NativeSignIn(
            gateway = { store.read() },
            redirectBase = { "http://127.0.0.1:4711" },
            clock = { nowMs },
        )
        assertNull("a restart must be a fresh sign-in", restarted.currentAccessToken())
        assertFalse(restarted.isSignedIn)
    }

    // --- the served page ---------------------------------------------------------------------

    @Test
    fun `the index injects the webapp's sessionStorage key inside the head`() {
        completePasswordSignIn()
        val token = signIn.currentAccessToken()!!

        page.newCall(Request.Builder().url(shell.url("/")).build()).execute().use { response ->
            assertEquals(200, response.code)
            val html = response.body!!.string()

            // The exact key expression the bundle evaluates (browser-launch-session.ts:17).
            assertTrue(
                "the sessionStorage key must be the webapp's own: $html",
                html.contains("'hermes.webapp.session.v1:'+JSON.stringify([location.origin,\"\"])"),
            )
            assertTrue("the token must be the stored value", html.contains("\"$token\""))
            // The bundle's module is deferred, so an inline classic script anywhere in the head
            // runs before it — the same ordering upstream's boot globals rely on.
            assertTrue(
                "the write must be inside the head, before the document ends",
                html.indexOf("sessionStorage.setItem") < html.indexOf("</head>"),
            )
            assertTrue(
                "the write must follow the globals that make the page a private webapp",
                html.indexOf("__HERMES_UI_SURFACE__") < html.indexOf("sessionStorage.setItem"),
            )
        }
    }

    /**
     * The same injection against the **real** `dist-webapp` index, when this machine has one.
     * Guarded rather than required: the suite must pass on a checkout without the bundle, and the
     * bundle is never committed. Its value is the one thing a fixture cannot prove — that the
     * shell's write lands inside the real document's head at all.
     */
    @Test
    fun `the real bundled index gets the write inside its head`() {
        val dist = System.getenv("HERMES_WEBAPP_DIST")?.let { java.io.File(it) }
        org.junit.Assume.assumeTrue(
            "HERMES_WEBAPP_DIST does not point at a built bundle",
            dist != null && java.io.File(dist, "index.html").isFile,
        )
        signIn.tokens.set(
            SessionTokens.Session("real-bundle-token", null, nowMs + 3_600_000, "password", null),
        )

        val realShell = ShellServer(
            bundle = io.github.ignamiranda.hermesandroid.shell.DirectoryWebappBundle(dist!!.toPath()),
            bootGlobals = BootGlobals(
                sessionScript = { basePath -> SessionCredential(signIn).injectedScript(basePath) },
            ),
        )
        realShell.start()
        try {
            page.newCall(Request.Builder().url(realShell.url("/")).build()).execute().use { response ->
                assertEquals(200, response.code)
                val html = response.body!!.string()
                assertTrue(
                    "the real bundle's head must carry the sessionStorage write",
                    html.contains("'hermes.webapp.session.v1:'+JSON.stringify([location.origin,\"\"])"),
                )
                assertTrue(html.contains("\"real-bundle-token\""))
                assertTrue(
                    "the write must be before </head>",
                    html.indexOf("sessionStorage.setItem") < html.indexOf("</head>"),
                )
            }
        } finally {
            realShell.stop()
        }
    }

    @Test
    fun `a signed-out index carries no credential`() {
        page.newCall(Request.Builder().url(shell.url("/")).build()).execute().use { response ->
            val html = response.body!!.string()
            assertFalse(
                "a signed-out page must not write a credential: $html",
                html.contains("sessionStorage.setItem"),
            )
            assertTrue("the boot globals still ship", html.contains("__HERMES_UI_SURFACE__"))
        }
    }

    @Test
    fun `the token is escaped so it cannot leave the script element`() {
        signIn.tokens.set(
            SessionTokens.Session(
                accessToken = "a\"b</script><script>alert(1)</script>",
                refreshToken = null,
                expiresAtMillis = nowMs + 3_600_000,
                provider = null,
                userId = null,
            ),
        )

        // The fragment the shell emits: it must contain no `<` and no raw quote, so the value can
        // neither close the script element nor break out of the storage call.
        val script = SessionCredential(signIn).injectedScript()
        assertFalse("the fragment must not carry a tag: $script", script.contains("<"))
        assertFalse("the fragment must not carry a closing tag: $script", script.contains("</script>"))
        assertTrue("the quote must be escaped: $script", script.contains("a\\\"b"))
        assertTrue("the angle bracket must be escaped: $script", script.contains("\\u003c/script>"))

        page.newCall(Request.Builder().url(shell.url("/")).build()).execute().use { response ->
            val html = response.body!!.string()
            assertFalse(
                "the page must not contain the token's script break-out",
                html.contains("alert(1)</script>"),
            )
        }
    }

    // --- browser stand-in --------------------------------------------------------------------

    /**
     * What the system browser does, in order: GET the authorize URL, submit the password form the
     * gateway sends back, and return the `302` it produces — the app's own loopback callback with
     * the one-time gateway code. [acceptedAtCallback] false stops before that last hop, so a test
     * can move the clock and then hand the callback to the shell itself.
     */
    private fun completePasswordSignIn(acceptedAtCallback: Boolean = true): String {
        val callbackUrl = passwordLoginCode()
        if (acceptedAtCallback) {
            page.newCall(Request.Builder().url(callbackUrl).build()).execute().use {
                assertEquals("the shell callback must accept this flow's state: ${it.code}", 200, it.code)
            }
        }
        return callbackUrl
    }

    /** authorize → `/login?broker=…` → password form → the gateway's `302` to the shell callback. */
    private fun passwordLoginCode(): String {
        var authorizeUrl: String? = null
        val started = signIn.start(openBrowser = { authorizeUrl = it }, provider = "password")
        assertTrue("sign-in did not start: $started", started is StartResult.Started)

        val location = page.newCall(Request.Builder().url(authorizeUrl!!).build()).execute().use { response ->
            assertEquals("the broker start must redirect to the password form: ${response.code}", 302, response.code)
            response.header("Location")!!
        }
        assertTrue("a password provider lands on /login: $location", location.startsWith("/login?broker="))
        val broker = URLDecoder.decode(location.substringAfter("broker="), "UTF-8")

        val form = FormBody.Builder()
            .add("provider", gateway.passwordProvider.name)
            .add("username", FakeGateway.DEFAULT_USER)
            .add("password", FakeGateway.DEFAULT_PASSWORD)
            .add("broker", broker)
            .build()
        return page.newCall(
            Request.Builder().url(gateway.url("/auth/password-login")).post(form).build(),
        ).execute().use { login ->
            assertEquals("the password form must be accepted: ${login.code}", 302, login.code)
            login.header("Location")!!
        }
    }

    /** A direct call to the gateway, bypassing the shell, to see what a bearer alone is worth. */
    private fun callGateway(path: String, accessToken: String): Int =
        page.newCall(
            Request.Builder().url(gateway.url(path))
                .header("Authorization", "Bearer $accessToken")
                .build(),
        ).execute().use { it.code }

    private fun valid(origin: String): GatewayUrl =
        (GatewayUrl.parse(origin) as GatewayUrlResult.Valid).url

    private companion object {
        /** Mirrors the real bundle: the module entry sits inside the head, before `</head>`. */
        const val BUNDLE_SCRIPT = "<script type=\"module\" crossorigin src=\"./assets/index-abc.js\"></script>"

        val FIXTURE_BUNDLE: WebappBundle = object : WebappBundle {
            override fun open(path: String): InputStream? = when (path) {
                "index.html" -> (
                    "<!doctype html><html><head><meta charset=\"utf-8\"><title>fixture</title>" +
                        BUNDLE_SCRIPT + "</head><body><div id=\"root\"></div></body></html>"
                    ).byteInputStream(Charsets.UTF_8)
                else -> null
            }
        }
    }
}
