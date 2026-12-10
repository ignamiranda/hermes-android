package io.github.ignamiranda.hermesandroid.auth

import com.google.gson.JsonParser
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.proxy.GatewayClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * Sign-in through the gateway's own RFC 8252 native broker flow, driven from the shell.
 *
 * The shell is **not** an OAuth client of the Portal: the gateway is. The app only does what the
 * desktop reference implementation does (`apps/desktop/electron/native-oauth-login.ts:241-257`,
 * `native-oauth.ts:61-71`, `:120-139`, `:141-155`):
 *
 *  1. mint a PKCE pair (32 random bytes, base64url) and an app `state`;
 *  2. open `{gateway}/auth/native/authorize?code_challenge=…&code_challenge_method=S256
 *     &redirect_uri=http://127.0.0.1:<shellPort>/callback&state=…` in the **system browser**;
 *  3. the gateway authenticates the user (password form, Portal, whatever it is configured with)
 *     and `302`s the browser to the app's own loopback `/callback` with a one-time gateway code
 *     (`dashboard_auth/routes.py:195-209`);
 *  4. redeem that code at `POST {gateway}/auth/native/token {code, code_verifier}` and keep the
 *     bearer pair **in memory only** (`routes.py:708-721`).
 *
 * Why this flow and not the browser cookie flow: a loopback Webapp refuses cookie sign-in with
 * `403` by design (`routes.py:79-90`), and cookies are host-scoped but not port-scoped, so a
 * cookie flow cannot be made to land on the shell's origin (exploration `oauth.md` §2, §5, §6).
 * The broker path never asks the Portal to accept a `127.0.0.1` redirect because the gateway,
 * not the app, is the OAuth client.
 *
 * The tokens below live in a [SessionTokens] held by the process and nowhere else: nothing is
 * written to SharedPreferences, the filesystem or a keystore, so a process restart is a fresh
 * sign-in. That is the shell's reading of "stores no credentials" — see `SessionCredential` for
 * the one place the token leaves this object, and `HttpProxy` for the only consumer of it.
 *
 * Pure Kotlin plus OkHttp: the JVM tests drive the whole flow against the fake gateway. The
 * browser is a lambda, so the flow itself never touches Android.
 */
class NativeSignIn(
    /** The saved home gateway, or null before setup completed. */
    private val gateway: () -> GatewayUrl?,
    /** `http://127.0.0.1:<shell port>`, the origin the app's own callback lives on; null while the shell is down. */
    private val redirectBase: () -> String?,
    private val http: OkHttpClient = defaultHttp(),
    /** Milliseconds since the epoch; a test advances it across the token TTL. */
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: SecureRandom = SecureRandom(),
    /** The session this flow mints, rotates and clears. In memory only, by construction. */
    val tokens: SessionTokens = SessionTokens(),
) {

    /** A started sign-in's pending PKCE verifier and state, waiting for the browser to come back. */
    private data class Pending(
        val verifier: String,
        val state: String,
        val provider: String?,
        val createdAtMillis: Long,
    )

    @Volatile
    private var pending: Pending? = null

    /** Where the UI hears about a completed or failed sign-in (and a refresh that expired it). */
    @Volatile
    var onOutcome: ((SignInOutcome) -> Unit)? = null

    private val lock = Any()

    /** True when the process holds a bearer for the gateways this shell talks to. */
    val isSignedIn: Boolean
        get() = tokens.get()?.let { belongsTo(it, gateway()) } == true

    /**
     * Starts a sign-in: mints the PKCE pair and `state`, records the pending verifier, and hands
     * [openBrowser] the authorize URL. The browser must be the **system browser**, never a WebView
     * — the reference implementation uses the system browser, and an embedded WebView may be
     * blocked by the identity provider (`oauth.md` §8, item 3).
     */
    fun start(openBrowser: (String) -> Unit, provider: String? = null): StartResult {
        val target = gateway() ?: return StartResult.Failed(SignInFailure.GATEWAY_NOT_CONFIGURED)
        val base = redirectBase() ?: return StartResult.Failed(SignInFailure.SHELL_NOT_RUNNING)

        val verifier = randomToken(PKCE_VERIFIER_BYTES)
        val state = randomToken(STATE_BYTES)
        synchronized(lock) { pending = Pending(verifier, state, provider, clock()) }

        val redirectUri = base.trimEnd('/') + CALLBACK_PATH
        val url = authorizeUrl(target, redirectUri, state, s256(verifier), provider)
        openBrowser(url)
        return StartResult.Started(url)
    }

    /**
     * The browser has landed on the app's loopback `/callback`. Only the `state` this flow issued
     * is accepted; anything else is refused and changes nothing. A matching state consumes the
     * pending entry (so a replayed callback is a `state` it no longer has) and the one-time code
     * is redeemed. [code] null with [error] set is how the gateway reports a refused sign-in.
     */
    fun onCallback(code: String?, state: String?, error: String?): CallbackResult {
        val next = when (val claim = claimPending(state)) {
            is PendingClaim.Refused -> return CallbackResult.Rejected(claim.reason)
            is PendingClaim.Claimed -> claim.pending
        }

        val outcome = when {
            error != null -> SignInOutcome.Failed(SignInFailure.GATEWAY_ERROR, error)
            code.isNullOrEmpty() -> SignInOutcome.Failed(SignInFailure.EXPIRED_CODE)
            else -> redeem(code, next.verifier)
        }
        notify(outcome)
        return CallbackResult.Accepted(outcome)
    }

    private sealed interface PendingClaim {
        class Claimed(val pending: Pending) : PendingClaim
        class Refused(val reason: SignInFailure) : PendingClaim
    }

    /** Takes the pending entry under the lock; the exchange itself runs outside it. */
    private fun claimPending(state: String?): PendingClaim = synchronized(lock) {
        val next = pending ?: return@synchronized PendingClaim.Refused(SignInFailure.EXPIRED_STATE)
        if (clock() - next.createdAtMillis > PENDING_TTL_MILLIS) {
            pending = null
            return@synchronized PendingClaim.Refused(SignInFailure.EXPIRED_STATE)
        }
        if (state == null || !constantTimeEquals(state, next.state)) {
            // Do not consume: a stray request must not cancel the sign-in the user is finishing.
            return@synchronized PendingClaim.Refused(SignInFailure.STATE_MISMATCH)
        }
        pending = null
        PendingClaim.Claimed(next)
    }

    /**
     * Redeems a one-time gateway code at `POST /auth/native/token`. The gateway consumes the code
     * **before** it compares the PKCE challenge (`dashboard_auth/native_flow.py:145-158`), so a
     * wrong verifier and a replayed code are the same generic `400` and neither can be retried.
     * [verifier] is a parameter so the test can prove exactly that.
     */
    internal fun redeem(code: String, verifier: String): SignInOutcome {
        val target = gateway() ?: return SignInOutcome.Failed(SignInFailure.GATEWAY_NOT_CONFIGURED)
        val payload = """{"code":${jsonString(code)},"code_verifier":${jsonString(verifier)}}"""
        val request = Request.Builder()
            .url(target.url(TOKEN_PATH))
            .post(payload.toRequestBody(JSON))
            .build()

        val response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            return SignInOutcome.Failed(SignInFailure.GATEWAY_UNREACHABLE, e.message)
        }
        response.use {
            val body = it.body?.string().orEmpty()
            if (it.code in TOKEN_REFUSAL_CODES) {
                return SignInOutcome.Failed(SignInFailure.EXPIRED_CODE, detailOf(body))
            }
            if (!it.isSuccessful) {
                return SignInOutcome.Failed(SignInFailure.BAD_RESPONSE, "HTTP ${it.code}")
            }
            val session = parseTokens(body, target.baseUrl)
                ?: return SignInOutcome.Failed(SignInFailure.BAD_RESPONSE, body.take(200))
            tokens.set(session)
            return SignInOutcome.SignedIn
        }
    }

    /**
     * The bearer to put on the gateway leg, refreshing first when the token is about to expire.
     *
     * Refresh rotates: the gateway spends the old refresh token and issues a new pair, and a
     * replay of a spent one revokes the whole session (`plugins/dashboard_auth/nous/__init__.py:6-8`;
     * `routes.py:729-766`). The returned pair is therefore always stored before it is used, and
     * this method is serialised so two proxied requests cannot race into a double rotation.
     *
     * On `401 session_expired` the session is cleared and the UI is told to sign in again; a
     * network failure keeps the token and lets the gateway be the judge (it may still be valid).
     */
    fun currentAccessToken(): String? = synchronized(lock) {
        val session = tokens.get() ?: return null
        if (!belongsTo(session, gateway())) return null
        if (session.expiresAtMillis - clock() > REFRESH_SKEW_MILLIS) return session.accessToken
        when (val refreshed = refreshLocked(session)) {
            is RefreshResult.Rotated -> refreshed.accessToken
            RefreshResult.SessionExpired -> null
            RefreshResult.Unreachable -> session.accessToken
            RefreshResult.NoSession -> null
        }
    }

    /** `POST /auth/native/refresh` on demand; the same rotation [currentAccessToken] performs. */
    fun refreshNow(): RefreshResult = synchronized(lock) {
        val session = tokens.get() ?: return RefreshResult.NoSession
        refreshLocked(session)
    }

    /** The token as held right now, without refreshing. Used to write the served page. */
    fun accessTokenInMemory(): String? {
        val session = tokens.get() ?: return null
        return if (belongsTo(session, gateway())) session.accessToken else null
    }

    /**
     * A session belongs to the gateway that minted it. Changing the saved gateway must not leave
     * the shell sending another gateway's bearer, so a mismatch reads as signed out.
     */
    private fun belongsTo(session: SessionTokens.Session, target: GatewayUrl?): Boolean =
        session.gatewayBase == null || session.gatewayBase == target?.baseUrl

    /** The PKCE verifier of the pending sign-in, for the test that proves a wrong one burns it. */
    internal fun pendingVerifierForTest(): String? = pending?.verifier

    /** Drops the session and any pending sign-in. The next request has no credential. */
    fun signOut() {
        pending = null
        tokens.clear()
    }

    private fun refreshLocked(session: SessionTokens.Session): RefreshResult {
        val refreshToken = session.refreshToken ?: return RefreshResult.NoSession
        val target = gateway() ?: return RefreshResult.Unreachable
        val payload = buildString {
            append('{').append("\"refresh_token\":").append(jsonString(refreshToken))
            session.provider?.let { append(",\"provider\":").append(jsonString(it)) }
            append('}')
        }
        val request = Request.Builder()
            .url(target.url(REFRESH_PATH))
            .post(payload.toRequestBody(JSON))
            .build()

        val response = try {
            http.newCall(request).execute()
        } catch (e: IOException) {
            return RefreshResult.Unreachable
        }
        response.use {
            val body = it.body?.string().orEmpty()
            if (it.code == 401) {
                // `{"error":"session_expired"}`: refresh cannot save this session.
                tokens.clear()
                notify(SignInOutcome.Failed(SignInFailure.SESSION_EXPIRED, detailOf(body)))
                return RefreshResult.SessionExpired
            }
            if (!it.isSuccessful) return RefreshResult.Unreachable
            val rotated = parseTokens(body, target.baseUrl) ?: return RefreshResult.Unreachable
            tokens.set(rotated)
            return RefreshResult.Rotated(rotated.accessToken)
        }
    }

    private fun notify(outcome: SignInOutcome) {
        runCatching { onOutcome?.invoke(outcome) }
    }

    private fun parseTokens(body: String, gatewayBase: String): SessionTokens.Session? {
        val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return null
        val access = json.get("access_token")?.takeIf { it.isJsonPrimitive }?.asString ?: return null
        if (access.isBlank()) return null
        val refresh = json.get("refresh_token")?.takeIf { it.isJsonPrimitive }?.asString
        val expiresAtSeconds = json.get("expires_at")?.takeIf { it.isJsonPrimitive }?.asLong
        return SessionTokens.Session(
            accessToken = access,
            refreshToken = refresh,
            expiresAtMillis = if (expiresAtSeconds != null && expiresAtSeconds > 0) {
                expiresAtSeconds * 1_000L
            } else {
                // No expiry is a payload the shell cannot plan around; assume one hour.
                clock() + DEFAULT_TTL_MILLIS
            },
            provider = json.get("provider")?.takeIf { it.isJsonPrimitive }?.asString,
            userId = json.get("user_id")?.takeIf { it.isJsonPrimitive }?.asString,
            gatewayBase = gatewayBase,
        )
    }

    private fun randomToken(bytes: Int): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(bytes).also(random::nextBytes))

    companion object {
        const val CALLBACK_PATH: String = "/callback"
        const val TOKEN_PATH: String = "/auth/native/token"
        const val REFRESH_PATH: String = "/auth/native/refresh"

        /** `native-oauth.ts:61-71`: 32 random bytes for the verifier; RFC 7636 bounds it at 43-128 chars. */
        const val PKCE_VERIFIER_BYTES: Int = 32

        /** The app's own `state`; 24 bytes is as opaque as the broker's handle and still short. */
        const val STATE_BYTES: Int = 24

        /** Pending authorizations live 600 s upstream (`dashboard_auth/native_flow.py:28-33`). */
        const val PENDING_TTL_MILLIS: Long = 600_000

        /** Refresh this long before the token expires, so a request never rides a dying bearer. */
        const val REFRESH_SKEW_MILLIS: Long = 60_000

        /** Used only when a gateway omits `expires_at`, which the real one always sends. */
        const val DEFAULT_TTL_MILLIS: Long = 3_600_000

        /** A token exchange that hangs is a sign-in that never ends; bound the whole call. */
        const val CALL_TIMEOUT_SECONDS: Long = 20

        /** The `400` family the token endpoint answers for an expired, spent or unknown code. */
        private val TOKEN_REFUSAL_CODES = setOf(400, 401, 404)

        private val JSON = "application/json".toMediaType()

        /** The shared gateway pool, with a call timeout the proxy's streaming client must not have. */
        fun defaultHttp(): OkHttpClient =
            GatewayClient.defaultClient().newBuilder()
                .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build()

        /** RFC 7636 `S256`: base64url(SHA-256(verifier)), unpadded. */
        fun s256(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /**
         * The authorize URL, exactly the parameter set `native-oauth.ts:120-139` builds. The
         * `redirect_uri` is the app's own loopback callback and is percent-encoded once; the
         * gateway compares only its shape (`routes.py:334-368`) but the **browser** must be able to
         * reach that exact port, so nothing about it may be rewritten later.
         */
        fun authorizeUrl(
            gateway: GatewayUrl,
            redirectUri: String,
            state: String,
            challenge: String,
            provider: String? = null,
        ): String = buildString {
            append(gateway.url("/auth/native/authorize"))
            append("?code_challenge=").append(percentEncode(challenge))
            append("&code_challenge_method=S256")
            append("&redirect_uri=").append(percentEncode(redirectUri))
            append("&state=").append(percentEncode(state))
            if (provider != null) append("&provider=").append(percentEncode(provider))
        }

        internal fun constantTimeEquals(left: String, right: String): Boolean =
            MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))

        private fun percentEncode(value: String): String =
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun detailOf(body: String): String? = runCatching {
            JsonParser.parseString(body).asJsonObject.get("detail")?.asString
        }.getOrNull()

        internal fun jsonString(value: String): String = JsLiteral.string(value)
    }
}

/**
 * The signed-in session, **in memory only**.
 *
 * No storage dependency exists on this class: the only way a token can be persisted is if some
 * future caller hands it a `KeyValueStore`, and nothing here does. That is deliberate — the shell
 * stores exactly one thing on disk (the gateway URL, `GatewayStore`), and a process restart is a
 * fresh sign-in.
 */
class SessionTokens {

    data class Session(
        val accessToken: String,
        val refreshToken: String?,
        val expiresAtMillis: Long,
        val provider: String?,
        val userId: String?,
        /** The gateway this pair was minted by; a session never travels to another one. */
        val gatewayBase: String? = null,
    )

    @Volatile
    private var current: Session? = null

    fun get(): Session? = current

    fun set(session: Session) {
        current = session
    }

    fun clear() {
        current = null
    }

    fun accessToken(): String? = current?.accessToken
}

/** Why a sign-in could not be started, accepted, or kept alive; the UI maps each to copy. */
enum class SignInFailure {
    GATEWAY_NOT_CONFIGURED,
    SHELL_NOT_RUNNING,
    STATE_MISMATCH,
    EXPIRED_STATE,
    EXPIRED_CODE,
    SESSION_EXPIRED,
    GATEWAY_UNREACHABLE,
    BAD_RESPONSE,
    GATEWAY_ERROR,
}

sealed interface StartResult {
    /** The authorize URL handed to the system browser. */
    data class Started(val authorizeUrl: String) : StartResult
    data class Failed(val reason: SignInFailure) : StartResult
}

sealed interface SignInOutcome {
    data object SignedIn : SignInOutcome
    data class Failed(val reason: SignInFailure, val detail: String? = null) : SignInOutcome
}

sealed interface CallbackResult {
    /** The callback carried this flow's state; [outcome] is the exchange's verdict. */
    data class Accepted(val outcome: SignInOutcome) : CallbackResult

    /** The callback was not this flow's; it was ignored and nothing changed. */
    data class Rejected(val reason: SignInFailure) : CallbackResult
}

sealed interface RefreshResult {
    data class Rotated(val accessToken: String) : RefreshResult
    data object SessionExpired : RefreshResult
    data object NoSession : RefreshResult
    data object Unreachable : RefreshResult
}
