package io.github.ignamiranda.hermesandroid.fakegateway

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.URI

/**
 * The RFC 8252 native broker flow and the password provider, driven exactly as the app and the
 * webapp drive them.
 *
 * Sources: `dashboard_auth/routes.py:381-431` (authorize + loopback validation), `:195-209` and
 * `:456-500` (callback → one-time code on the loopback URL), `:708-721` (token), `:729-766`
 * (refresh), `dashboard_auth/native_flow.py:28-33`, `:145-158` (TTLs, redeem-then-verify).
 */
class NativeBrokerTest {

    private var nowMs: Long = 1_700_000_000_000L
    private lateinit var gateway: FakeGateway
    private lateinit var client: GatewayClient

    private val appRedirect = "http://127.0.0.1:47111/callback"
    private val appState = "app-state-xyz"
    private val verifier = "verifier-0123456789-abcdefghijklmnopqrstuvwxyz"
    private val challenge: String = GatewayCredentials.s256(verifier)

    @Before
    fun setUp() {
        gateway = FakeGateway(clock = { nowMs }).also { it.start() }
        client = GatewayClient(gateway)
    }

    @After
    fun tearDown() {
        gateway.stop()
    }

    @Test
    fun `authorize refuses a challenge method other than S256`() {
        val response = startAuthorize(method = "plain")

        assertEquals(400, response.status)
        assertEquals("code_challenge_method must be S256", response.json()["detail"])
    }

    @Test
    fun `authorize refuses every non-canonical loopback redirect`() {
        val rejected = listOf(
            "http://localhost:47111/callback", // RFC 8252 §8.3 wants the IP literal
            "https://127.0.0.1:47111/callback",
            "http://127.0.0.1:47111/callback#frag",
            "http://user:pw@127.0.0.1:47111/callback",
            "http://example.test:47111/callback",
            "",
        )
        rejected.forEach { redirect ->
            val response = startAuthorize(redirectUri = redirect)
            assertEquals("should refuse $redirect", 400, response.status)
        }
        // The accepted spellings, checked where the rule lives (an IPv6 literal needs no listener).
        assertNotNull(validateLoopbackRedirectUri("http://127.0.0.1:47111/callback"))
        assertEquals(
            "http://[::1]:47111/callback",
            validateLoopbackRedirectUri("http://[::1]:47111/callback"),
        )
        assertEquals(
            "http://127.0.0.1/callback",
            validateLoopbackRedirectUri("http://127.0.0.1/callback"),
        )
        assertEquals(
            "http://127.0.0.1:47111/callback?x=1",
            validateLoopbackRedirectUri("http://127.0.0.1:47111/callback?x=1"),
        )
    }

    @Test
    fun `the full broker round trip yields bearer tokens the api accepts`() {
        val tokens = completeNativeSignIn()

        assertEquals("Bearer", tokens["token_type"])
        assertEquals(gateway.nativeUserId, tokens["user_id"])
        assertEquals(gateway.defaultProvider.name, tokens["provider"])
        val access = tokens["access_token"] as String
        val refresh = tokens["refresh_token"] as String
        assertTrue(access.isNotEmpty() && refresh.isNotEmpty())
        assertTrue("expires_at is unix seconds", (tokens["expires_at"] as Long) > nowMs / 1000L)

        val echo = client.get("/api/echo", "Authorization" to "Bearer $access")
        assertEquals(200, echo.status)
    }

    @Test
    fun `a gateway code redeems exactly once`() {
        val (code, verifierUsed) = issueCode()

        val first = redeem(code, verifierUsed)
        assertEquals(200, first.status)

        val replay = redeem(code, verifierUsed)
        assertEquals(400, replay.status)
        assertEquals("Invalid or expired authorization code.", replay.json()["detail"])
    }

    @Test
    fun `a wrong verifier consumes the code so it cannot be retried`() {
        val (code, verifierUsed) = issueCode()

        val wrong = redeem(code, "not-the-verifier")
        assertEquals(400, wrong.status)

        // The code was popped before the PKCE comparison: the right verifier no longer works.
        val retry = redeem(code, verifierUsed)
        assertEquals(400, retry.status)
        assertEquals("Invalid or expired authorization code.", retry.json()["detail"])
    }

    @Test
    fun `a gateway code dies after 120 seconds`() {
        val (code, verifierUsed) = issueCode()
        nowMs += 119_000
        assertEquals("still inside the 120 s window", 200, redeem(code, verifierUsed).status)

        val (lateCode, lateVerifier) = issueCode()
        nowMs += 121_000
        assertEquals(400, redeem(lateCode, lateVerifier).status)
    }

    @Test
    fun `a pending authorization dies after 600 seconds`() {
        val pending = authorize()
        assertEquals(302, pending.status)
        val idpLocation = pending.header("location")!!
        assertTrue(idpLocation.startsWith("/fake-idp/authorize?state="))

        nowMs += 601_000
        // Re-entering the IdP page for a dead pending entry is refused up front...
        assertEquals(400, client.get(idpLocation).status)

        // ...and so is the form submit that would complete it.
        val idpSubmit = client.postForm(
            "/fake-idp/authorize",
            mapOf(
                "state" to brokerStateOf(pending),
                "username" to FakeGateway.DEFAULT_USER,
                "password" to FakeGateway.DEFAULT_PASSWORD,
            ),
        )
        assertEquals(400, idpSubmit.status)
        assertTrue(idpSubmit.body.contains(NATIVE_EXPIRED_DETAIL))
    }

    @Test
    fun `refresh rotates, and replaying the old refresh token kills the session`() {
        val tokens = completeNativeSignIn()
        val firstAccess = tokens["access_token"] as String
        val firstRefresh = tokens["refresh_token"] as String

        val rotated = client.postJson("/auth/native/refresh", Json.obj("refresh_token" to firstRefresh, "provider" to "nous"))
        assertEquals(200, rotated.status)
        val rotatedTokens = rotated.json()
        val secondAccess = rotatedTokens["access_token"] as String
        assertTrue("a new refresh token must come back", rotatedTokens["refresh_token"] != firstRefresh)

        // The new pair works; the old access token was retired with the rotation.
        assertEquals(200, client.get("/api/echo", "Authorization" to "Bearer $secondAccess").status)
        assertEquals(401, client.get("/api/echo", "Authorization" to "Bearer $firstAccess").status)

        // Replaying the spent refresh token is a 401 session_expired, and it revokes the family.
        val replay = client.postJson("/auth/native/refresh", Json.obj("refresh_token" to firstRefresh))
        assertEquals(401, replay.status)
        assertEquals("session_expired", replay.json()["error"])
        assertEquals(401, client.get("/api/echo", "Authorization" to "Bearer $secondAccess").status)
    }

    @Test
    fun `refresh without a token is a 400 and an unknown token is a 401`() {
        assertEquals(400, client.postJson("/auth/native/refresh", Json.obj()).status)

        val unknown = client.postJson("/auth/native/refresh", Json.obj("refresh_token" to "nope"))
        assertEquals(401, unknown.status)
        assertEquals("session_expired", unknown.json()["error"])
    }

    @Test
    fun `password login sets the session cookies and the cookie authenticates the api`() {
        val response = client.postJson(
            "/auth/password-login",
            Json.obj(
                "provider" to gateway.passwordProvider.name,
                "username" to FakeGateway.DEFAULT_USER,
                "password" to FakeGateway.DEFAULT_PASSWORD,
                "next" to "/settings",
            ),
        )
        assertEquals(200, response.status)
        assertEquals(true, response.json()["ok"])
        assertEquals("/settings", response.json()["next"])

        val sessionCookie = response.cookie(SESSION_COOKIE_AT)
        assertNotNull("hermes_session_at must be set", sessionCookie)
        assertNotNull(response.cookie(SESSION_COOKIE_RT))
        assertEquals(gateway.passwordProvider.name, response.cookie(SESSION_COOKIE_PROVIDER))
        assertTrue(
            "the cookie must be HttpOnly and Lax",
            response.headerValues("set-cookie").first().contains("HttpOnly") &&
                response.headerValues("set-cookie").first().contains("SameSite=Lax"),
        )

        assertEquals(200, client.get("/api/echo", "Cookie" to "$SESSION_COOKIE_AT=$sessionCookie").status)
        assertEquals(401, client.get("/api/echo", "Cookie" to "$SESSION_COOKIE_AT=bogus").status)
    }

    @Test
    fun `password login refuses bad credentials, unknown providers and the wrong shape`() {
        val badPassword = client.postJson(
            "/auth/password-login",
            Json.obj(
                "provider" to gateway.passwordProvider.name,
                "username" to FakeGateway.DEFAULT_USER,
                "password" to "wrong",
            ),
        )
        assertEquals(401, badPassword.status)
        assertEquals("Invalid username or password", badPassword.json()["detail"])

        val unknownUser = client.postJson(
            "/auth/password-login",
            Json.obj("provider" to gateway.passwordProvider.name, "username" to "nobody", "password" to "x"),
        )
        assertEquals("no username oracle", badPassword.json()["detail"], unknownUser.json()["detail"])

        val unknownProvider = client.postJson(
            "/auth/password-login",
            Json.obj("provider" to "nope", "username" to "a", "password" to "b"),
        )
        assertEquals(404, unknownProvider.status)

        val notPassword = client.postJson(
            "/auth/password-login",
            Json.obj("provider" to gateway.defaultProvider.name, "username" to "a", "password" to "b"),
        )
        assertEquals(400, notPassword.status)

        val malformed = client.postJson("/auth/password-login", "{not json")
        assertEquals(400, malformed.status)
    }

    @Test
    fun `a password provider can broker a native sign-in`() {
        val pending = authorize(provider = gateway.passwordProvider.name)
        assertEquals(302, pending.status)
        val loginLocation = pending.header("location")!!
        assertTrue("password providers land on /login, was $loginLocation", loginLocation.startsWith("/login?broker="))
        val broker = URI(loginLocation).query.substringAfter("broker=")

        val login = client.postForm(
            "/auth/password-login",
            mapOf(
                "provider" to gateway.passwordProvider.name,
                "username" to FakeGateway.DEFAULT_USER,
                "password" to FakeGateway.DEFAULT_PASSWORD,
                "broker" to broker,
            ),
        )
        assertEquals(302, login.status)
        val location = login.header("location")!!
        assertTrue(location.startsWith(appRedirect))
        assertEquals(appState, queryParam(location, "state"))

        val tokens = redeem(queryParam(location, "code"), verifier)
        assertEquals(200, tokens.status)
        assertEquals(gateway.passwordProvider.name, tokens.json()["provider"])
    }

    @Test
    fun `the callback refuses a state that is not the pending broker handle`() {
        val pending = authorize()
        val submit = client.postForm(
            "/fake-idp/authorize",
            mapOf(
                "state" to brokerStateOf(pending),
                "username" to FakeGateway.DEFAULT_USER,
                "password" to FakeGateway.DEFAULT_PASSWORD,
            ),
        )
        assertEquals(302, submit.status)
        val location = submit.header("location")!!
        val tampered = location.replace("state=", "state=evil-")

        val response = client.get(tampered)
        assertEquals(400, response.status)
        assertEquals("OAuth state mismatch (CSRF check failed)", response.json()["detail"])
    }

    @Test
    fun `the callback refuses an unknown identity-provider code`() {
        val response = client.get("/auth/callback?code=made-up&state=made-up")

        assertEquals(400, response.status)
        assertEquals("Invalid or expired authorization code.", response.json()["detail"])
    }

    @Test
    fun `the login page renders the password form`() {
        val page = client.get("/login")

        assertEquals(200, page.status)
        assertTrue(page.body.contains("action=\"/auth/password-login\""))
        assertTrue(page.body.contains("name=\"username\""))
        assertTrue(page.body.contains("name=\"password\""))
    }

    // --- flow helpers ----------------------------------------------------------------------

    private fun startAuthorize(
        method: String = "S256",
        redirectUri: String = appRedirect,
        provider: String? = null,
    ): GatewayClient.Response {
        val query = buildString {
            append("/auth/native/authorize?code_challenge=").append(challenge)
            append("&code_challenge_method=").append(method)
            append("&redirect_uri=").append(java.net.URLEncoder.encode(redirectUri, "UTF-8"))
            append("&state=").append(appState)
            if (provider != null) append("&provider=").append(provider)
        }
        return client.get(query)
    }

    private fun authorize(provider: String? = null) = startAuthorize(provider = provider)

    private fun brokerStateOf(authorizeResponse: GatewayClient.Response): String {
        val location = authorizeResponse.header("location")!!
        return URI(location).query.substringAfter("state=")
    }

    /** authorize → fake IdP page → form submit → callback; returns the code on the loopback URL. */
    private fun issueCode(): Pair<String, String> {
        val pending = authorize()
        assertEquals(302, pending.status)
        val idpPage = client.get(pending.header("location")!!)
        assertEquals(200, idpPage.status)
        assertTrue(idpPage.body.contains("name=\"password\""))

        val submit = client.postForm(
            "/fake-idp/authorize",
            mapOf(
                "state" to brokerStateOf(pending),
                "username" to FakeGateway.DEFAULT_USER,
                "password" to FakeGateway.DEFAULT_PASSWORD,
            ),
        )
        assertEquals("idp submit failed: ${submit.status} ${submit.body}", 302, submit.status)

        val callback = client.get(submit.header("location")!!)
        assertEquals(302, callback.status)
        val location = callback.header("location")!!
        assertTrue("must return to the app's loopback URL, was $location", location.startsWith(appRedirect))
        assertEquals(appState, queryParam(location, "state"))
        return queryParam(location, "code") to verifier
    }

    private fun completeNativeSignIn(): Map<String, Any?> {
        val (code, verifierUsed) = issueCode()
        val tokens = redeem(code, verifierUsed)
        assertEquals("token exchange failed: ${tokens.body}", 200, tokens.status)
        return tokens.json()
    }

    private fun redeem(code: String, verifierUsed: String): GatewayClient.Response =
        client.postJson("/auth/native/token", Json.obj("code" to code, "code_verifier" to verifierUsed))

    private fun queryParam(location: String, name: String): String {
        val query = URI(location).rawQuery ?: throw AssertionError("no query in $location")
        return query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it[0] == name }
            ?.getOrNull(1)
            ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            ?: throw AssertionError("no $name in $location")
    }
}
