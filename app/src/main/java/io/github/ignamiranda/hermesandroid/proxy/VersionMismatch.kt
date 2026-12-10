package io.github.ignamiranda.hermesandroid.proxy

import android.content.Context
import io.github.ignamiranda.hermesandroid.gateway.GatewayUrl
import io.github.ignamiranda.hermesandroid.gateway.KeyValueStore
import io.github.ignamiranda.hermesandroid.gateway.SharedPreferencesKeyValueStore
import okhttp3.Request
import java.io.IOException
import java.io.InputStream

/**
 * The bundled-UI ↔ gateway version check: warn once per gateway, never block anything.
 *
 * A stock Hermes does not pin its UI to its backend, so a slightly older or newer gateway simply
 * works — issue #1 makes that a user promise ("warns me once and never blocks me"). This class is
 * the whole policy:
 *
 *  1. **What to compare.** The gateway answers `version` (its base release, e.g. `1.0.0`) on
 *     `GET /api/health`, which is unauthenticated (`hermes_cli/web_routers/status.py:157-168`;
 *     `dashboard_auth/public_paths.py:10-33`). The bundle itself carries **no** release version —
 *     `apps/desktop/package.json` is `0.0.0` and no renderer code reads a build constant — so the
 *     app's own knowledge of what it bundled is the only honest other side of the comparison
 *     ([BundledVersion]). When neither source names a release, the check says so and skips rather
 *     than guessing.
 *  2. **Once per gateway.** The result is remembered in a [KeyValueStore] under one key per
 *     gateway, holding the version pair that was already reported. Same gateway, same versions →
 *     no second warning. A changed version pair on the same gateway warns again, because that is a
 *     new fact the user has not been told.
 *  3. **Never blocks.** [check] is a blocking network call and its outcome is advice: nothing in
 *     the proxy consults it before answering a request, and every failure mode (no version, gateway
 *     unreachable, unreadable asset) is a quiet non-warning.
 */
class VersionMismatch(
    private val client: GatewayClient,
    private val bundled: BundledVersion,
    private val flags: KeyValueStore,
) {

    /** Checks the gateway once; safe to call off the request path. Never throws. */
    fun check(gateway: GatewayUrl): VersionOutcome {
        val bundledVersion = when (bundled) {
            is BundledVersion.Known -> bundled.version
            is BundledVersion.Unknown -> return VersionOutcome.Skipped(bundled.reason)
        }

        val health = when (val answer = health(gateway)) {
            is Health.Failed -> return VersionOutcome.Unreachable(answer.detail)
            is Health.Answered -> answer
        }
        val gatewayVersion = health.version?.let(BundledVersionReader::upstreamVersion)
            ?: return VersionOutcome.Skipped(NO_GATEWAY_VERSION)

        if (gatewayVersion == bundledVersion) return VersionOutcome.SameVersion

        val key = KEY_PREFIX + gateway.baseUrl
        val pair = bundledVersion + "|" + gatewayVersion
        if (flags.getString(key) == pair) return VersionOutcome.AlreadyWarned
        // Recorded before the notice is returned: a warning shown twice is worse than one lost to a
        // crash between the two lines, and the value is re-checked on the next launch either way.
        flags.putString(key, pair)
        return VersionOutcome.Warned(
            VersionNotice(
                gateway = gateway.baseUrl,
                bundledVersion = bundledVersion,
                gatewayVersion = gatewayVersion,
            ),
        )
    }

    private sealed interface Health {
        data class Answered(val version: String?) : Health
        data class Failed(val detail: String) : Health
    }

    /**
     * `GET /api/health` on the gateway leg, with the gateway's own `Host` (its Host guard covers
     * every `/api` request, and a health check is no exception: `hermes_cli/web_server.py:395-413`).
     */
    private fun health(gateway: GatewayUrl): Health {
        val request = Request.Builder()
            .url(gateway.url(HEALTH_PATH))
            .header("Host", client.hostHeader(gateway))
            .header("Accept", "application/json")
            .get()
            .build()
        return try {
            client.http.newCall(request).execute().use { response ->
                if (response.code / 100 != 2) return Health.Failed("the gateway answered ${response.code} to $HEALTH_PATH")
                val body = response.body?.string() ?: return Health.Answered(null)
                Health.Answered(ProxyJson.string(body, "version"))
            }
        } catch (e: IOException) {
            Health.Failed("the gateway could not be reached: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    companion object {
        const val HEALTH_PATH: String = "/api/health"

        /** One preference key per gateway, holding `<bundled>|<gateway>` for the pair already shown. */
        const val KEY_PREFIX: String = "version_notice:"

        const val NO_GATEWAY_VERSION: String =
            "the gateway's /api/health names no version, so there is nothing to compare"
    }
}

/** What one [VersionMismatch.check] decided, for a caller that wants to show something. */
sealed interface VersionOutcome {

    /** The gateway runs the release the app bundled; nothing to say. */
    data object SameVersion : VersionOutcome

    /** Different versions, but this gateway has already been warned about this exact pair. */
    data object AlreadyWarned : VersionOutcome

    /** The comparison could not be made honestly; the reason names why. Never shown as a warning. */
    data class Skipped(val reason: String) : VersionOutcome

    /** The gateway could not be asked. Not a mismatch and not a warning. */
    data class Unreachable(val detail: String) : VersionOutcome

    /** The one warning this gateway gets for this version pair. */
    data class Warned(val notice: VersionNotice) : VersionOutcome
}

/** The sentence a mismatch earns: informative, dismissible, and never a gate. */
data class VersionNotice(
    val gateway: String,
    val bundledVersion: String,
    val gatewayVersion: String,
) {
    val message: String
        get() = "This app carries Hermes $bundledVersion, but your gateway at $gateway runs " +
            "$gatewayVersion. Everything still works; update the app or the gateway when convenient."
}

/**
 * The Hermes release this APK carries, and where that answer came from.
 *
 * `scripts/stage-webapp.sh` writes `assets/release-info.json` next to the staged bundle with the
 * upstream tag it built (`{"upstreamTag": "v1.0.0", ...}`), which is the honest answer. A build that
 * never ran the stager has no such file, and falls back to the app's own `versionName`, which by
 * `docs/release.md` is `<bundled Hermes version>.<shell revision>` — so its first three components
 * are the bundled release. Neither present, or neither parseable, is [Unknown]: the comparison is
 * skipped instead of guessed at.
 */
sealed interface BundledVersion {

    data class Known(val version: String, val source: String) : BundledVersion

    data class Unknown(val reason: String) : BundledVersion
}

/** Resolves [BundledVersion] from the two places a build records what it bundled. */
object BundledVersionReader {

    const val RELEASE_INFO_ASSET: String = "release-info.json"
    const val SOURCE_RELEASE_INFO: String = "assets/release-info.json"
    const val SOURCE_VERSION_NAME: String = "the app's versionName"

    const val NO_BUNDLED_VERSION: String =
        "neither assets/release-info.json nor the app's versionName names the bundled Hermes " +
            "release, so a bundle/gateway comparison would be a guess; it is skipped"

    /**
     * @param openAsset opens a file under `assets/`, or `null` on a build with no asset source.
     * @param versionName the app's installed `versionName` (`<Hermes version>.<shell revision>`).
     */
    fun read(openAsset: ((String) -> InputStream?)?, versionName: String?): BundledVersion {
        val releaseInfo = openAsset?.let { open ->
            runCatching { open(RELEASE_INFO_ASSET)?.use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
        }
        bundledFromReleaseInfo(releaseInfo)?.let { return it }
        bundledFromVersionName(versionName)?.let { return it }
        return BundledVersion.Unknown(NO_BUNDLED_VERSION)
    }

    /** `{"upstreamTag": "v1.0.0"}` → `Known("1.0.0")`; an absent or `null` tag → `null`. */
    fun bundledFromReleaseInfo(json: String?): BundledVersion? {
        if (json.isNullOrBlank()) return null
        val tag = ProxyJson.string(json, "upstreamTag") ?: return null
        val version = upstreamVersion(tag) ?: return null
        return BundledVersion.Known(version, SOURCE_RELEASE_INFO)
    }

    /** `1.0.0.137` (Hermes version + shell revision) → `Known("1.0.0")`. */
    fun bundledFromVersionName(versionName: String?): BundledVersion? {
        val version = upstreamVersion(versionName) ?: return null
        return BundledVersion.Known(version, SOURCE_VERSION_NAME)
    }

    /**
     * The bare release from a tag or a four-part version name: one leading `v` is dropped and the
     * shell-revision suffix is discarded. Anything that is not `N(.N)*` with at least two components
     * is `null` — the check would rather stay quiet than compare `0.0.0` with `1.0.0`.
     */
    fun upstreamVersion(raw: String?): String? {
        val text = raw?.trim()?.removePrefix("v")?.removePrefix("V") ?: return null
        if (text.isEmpty()) return null
        val parts = text.split('.')
        if (parts.size < 3) return null
        val release = parts.take(3)
        if (release.any { part -> part.isEmpty() || !part.all(Char::isDigit) }) return null
        return release.joinToString(".")
    }
}

/**
 * Where the once-per-gateway warning is remembered: a SharedPreferences file of its own, because
 * the gateway file holds exactly one key (the URL) and nothing else.
 */
object VersionNoticeFlags {

    const val FILE_NAME: String = "hermes_version_notice"

    fun store(context: Context): KeyValueStore =
        SharedPreferencesKeyValueStore(
            context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE),
        )
}
