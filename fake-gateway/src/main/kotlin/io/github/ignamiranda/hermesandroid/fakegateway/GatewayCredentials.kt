package io.github.ignamiranda.hermesandroid.fakegateway

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The fake's credential state: pending native authorizations, one-time gateway codes, bearer
 * sessions with rotating refresh tokens, and single-use socket tickets.
 *
 * Time comes from the injected [clock], so a test moves a TTL past its edge by advancing a counter
 * instead of sleeping. Every TTL and single-use rule below is quoted from upstream in the class
 * that uses it (`GatewayRoutes`).
 */
internal class GatewayCredentials(
    private val clock: () -> Long,
    /** The loopback `X-Hermes-Session-Token` this gateway answers to. */
    val sessionToken: String,
    private val pendingTtlMillis: Long,
    private val codeTtlMillis: Long,
    private val ticketTtlMillis: Long,
    private val accessTtlMillis: Long = ACCESS_TTL_MILLIS,
) {

    data class PendingAuth(
        val codeChallenge: String,
        val redirectUri: String,
        val clientState: String,
        val provider: String,
        val expiresAtMillis: Long,
    )

    class IssuedCode(
        val codeChallenge: String,
        val provider: String,
        val userId: String,
        val expiresAtMillis: Long,
    )

    class Session(
        val accessToken: String,
        val refreshToken: String,
        val provider: String,
        val userId: String,
        val expiresAtMillis: Long,
        val family: String,
    )

    private val lock = Any()
    private val pending = mutableMapOf<String, PendingAuth>()
    private val issuedCodes = mutableMapOf<String, IssuedCode>()
    private val idpCodes = mutableMapOf<String, String>()
    private val accessTokens = mutableMapOf<String, Session>()
    private val refreshTokens = mutableMapOf<String, Session>()
    private val rotatedRefreshTokens = mutableMapOf<String, String>()
    private val revokedFamilies = mutableSetOf<String>()
    private val tickets = mutableMapOf<String, Long>()

    /** Registers a pending authorization; returns the opaque `broker_state`. */
    fun registerPending(
        codeChallenge: String,
        redirectUri: String,
        clientState: String,
        provider: String,
    ): String = synchronized(lock) {
        val brokerState = newSecret()
        pending[brokerState] = PendingAuth(
            codeChallenge = codeChallenge,
            redirectUri = redirectUri,
            clientState = clientState,
            provider = provider,
            expiresAtMillis = clock() + pendingTtlMillis,
        )
        brokerState
    }

    /** The live pending entry for [brokerState], without consuming it. */
    fun peekPending(brokerState: String): PendingAuth? = synchronized(lock) {
        val entry = pending[brokerState]
        when {
            entry == null -> null
            entry.expiresAtMillis <= clock() -> {
                pending.remove(brokerState)
                null
            }
            else -> entry
        }
    }

    /** The fake IdP's own authorization code, bound to the pending broker state it completes. */
    fun issueIdpCode(brokerState: String): String = synchronized(lock) {
        val code = newSecret()
        idpCodes[code] = brokerState
        code
    }

    /** Consumes the IdP code; returns the broker state it was minted for, or `null`. */
    fun consumeIdpCode(code: String): String? = synchronized(lock) { idpCodes.remove(code) }

    /**
     * Completes a pending authorization: consumes it (single use) and mints the one-time gateway
     * code the app redeems at `/auth/native/token`. `null` when the entry is unknown or expired.
     */
    fun completePending(brokerState: String, provider: String, userId: String): String? = synchronized(lock) {
        val entry = peekPendingLocked(brokerState) ?: return null
        pending.remove(brokerState)
        val code = newSecret()
        issuedCodes[code] = IssuedCode(
            codeChallenge = entry.codeChallenge,
            provider = provider,
            userId = userId,
            expiresAtMillis = clock() + codeTtlMillis,
        )
        code
    }

    /**
     * Redeems a gateway code. The entry is popped **before** the PKCE check, so a wrong verifier
     * cannot be retried and a code cannot be replayed (upstream `native_flow.redeem_code`).
     */
    fun redeemCode(code: String, codeVerifier: String): Session? = synchronized(lock) {
        val issued = issuedCodes.remove(code) ?: return null
        if (issued.expiresAtMillis <= clock()) return null
        if (!constantTimeEquals(issued.codeChallenge, s256(codeVerifier))) return null
        newSessionLocked(issued.provider, issued.userId)
    }

    /** A password sign-in's session, also usable as a cookie bearer. */
    fun issueSession(provider: String, userId: String): Session = synchronized(lock) {
        newSessionLocked(provider, userId)
    }

    /**
     * Rotates a refresh token: the old one is spent, a new pair is issued. Re-using a spent token
     * revokes the whole family (upstream: the rotated token must be persisted or the next refresh
     * revokes the session — `plugins/dashboard_auth/nous/__init__.py:6-8`).
     */
    fun refresh(refreshToken: String): Session? = synchronized(lock) {
        val session = refreshTokens.remove(refreshToken)
        if (session == null) {
            val family = rotatedRefreshTokens[refreshToken]
            if (family != null) revokeFamilyLocked(family)
            return null
        }
        if (session.expiresAtMillis <= clock()) return null
        rotatedRefreshTokens[refreshToken] = session.family
        accessTokens.remove(session.accessToken)
        newSessionLocked(session.provider, session.userId, session.family)
    }

    /** Is [token] a live access token (native or password sign-in)? */
    fun accessTokenValid(token: String): Boolean = synchronized(lock) {
        val session = accessTokens[token] ?: return false
        session.family !in revokedFamilies && session.expiresAtMillis > clock()
    }

    fun sessionFor(accessToken: String): Session? = synchronized(lock) {
        val session = accessTokens[accessToken] ?: return null
        if (session.family in revokedFamilies || session.expiresAtMillis <= clock()) null else session
    }

    /** Mints a one-use `/api/ws` ticket with a 30 s TTL. */
    fun mintTicket(): String = synchronized(lock) {
        val ticket = newSecret()
        tickets[ticket] = clock() + ticketTtlMillis
        ticket
    }

    /** Consumes a ticket. Expired and already-used are the same answer: refuse. */
    fun consumeTicket(ticket: String): Boolean = synchronized(lock) {
        val expiresAt = tickets.remove(ticket) ?: return false
        expiresAt > clock()
    }

    private fun peekPendingLocked(brokerState: String): PendingAuth? {
        val entry = pending[brokerState] ?: return null
        if (entry.expiresAtMillis <= clock()) {
            pending.remove(brokerState)
            return null
        }
        return entry
    }

    private fun newSessionLocked(provider: String, userId: String, family: String = newSecret()): Session {
        val session = Session(
            accessToken = newSecret(),
            refreshToken = newSecret(),
            provider = provider,
            userId = userId,
            expiresAtMillis = clock() + accessTtlMillis,
            family = family,
        )
        accessTokens[session.accessToken] = session
        refreshTokens[session.refreshToken] = session
        return session
    }

    private fun revokeFamilyLocked(family: String) {
        revokedFamilies.add(family)
        accessTokens.entries.removeAll { it.value.family == family }
        refreshTokens.entries.removeAll { it.value.family == family }
    }

    companion object {
        /** Bearer lifetime; upstream floors cookie Max-Age at 60 s, a fake needs only a bound. */
        const val ACCESS_TTL_MILLIS: Long = 3_600_000

        private val random = SecureRandom()

        fun newSecret(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(random::nextBytes))

        /** RFC 7636 `S256`: base64url(SHA-256(verifier)), no padding. */
        fun s256(codeVerifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
        }

        /** `MessageDigest.isEqual` is the constant-time comparison the JDK provides. */
        fun constantTimeEquals(left: String, right: String): Boolean =
            MessageDigest.isEqual(left.toByteArray(Charsets.UTF_8), right.toByteArray(Charsets.UTF_8))
    }
}
