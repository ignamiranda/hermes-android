package io.github.ignamiranda.hermesandroid.update

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * What the app's own GitHub Releases says about the latest version.
 *
 * Distribution is APKs from GitHub Releases only (`docs/release.md`), and the release pipeline
 * publishes one asset per release: `hermes-android-<versionName>.apk`. This check reads that
 * public endpoint — no token, no auth header, a fixed User-Agent and a short timeout — and never
 * downloads or installs anything: the notice opens the release page in the phone browser.
 */
data class LatestRelease(
    /** The release tag exactly as published, e.g. `v1.0.0.11`. */
    val tag: String,
    /** The tag parsed into the project's four-component scheme. */
    val version: AppVersion,
    /** The release page the notice opens in the browser. */
    val htmlUrl: String,
    /** The first APK asset's download URL, or null when the release carries none. */
    val apkUrl: String?,
    val draft: Boolean = false,
)

/** The three outcomes the UI distinguishes; nothing else escapes [ReleaseCheck]. */
sealed interface UpdateCheckResult {
    /** A release newer than the installed version exists. */
    data class Newer(val release: LatestRelease) : UpdateCheckResult

    /** GitHub answered, and the latest release is not newer than this install. */
    data object NoNewerRelease : UpdateCheckResult

    /** No trustworthy answer (offline, timeout, server error, unreadable body); stay silent. */
    data object CheckFailed : UpdateCheckResult
}

/**
 * Reads `repos/ignamiranda/hermes-android/releases/latest` with one GET and classifies the answer.
 *
 * 404 is the ordinary "nothing has been released yet" answer for this repository and is reported
 * as [UpdateCheckResult.NoNewerRelease], not as a failure. Any other non-2xx, an unreadable body,
 * a tag that does not parse, or a network error is [UpdateCheckResult.CheckFailed], and the whole
 * call is wrapped so no exception reaches the caller.
 */
class ReleaseCheck(
    private val client: OkHttpClient = defaultClient(),
    private val endpoint: String = LATEST_RELEASE_URL,
) {

    /** Blocking check; call it off the main thread. */
    fun checkBlocking(installedVersionName: String?): UpdateCheckResult {
        val installed = AppVersion.parse(installedVersionName) ?: return UpdateCheckResult.CheckFailed
        val request = Request.Builder()
            .url(endpoint)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response -> interpret(response, installed) }
        } catch (e: Exception) {
            // Offline, DNS, TLS, timeout, a refused connection: all the same to the UI.
            UpdateCheckResult.CheckFailed
        }
    }

    private fun interpret(response: Response, installed: AppVersion): UpdateCheckResult {
        if (response.code == 404) return UpdateCheckResult.NoNewerRelease
        if (!response.isSuccessful) return UpdateCheckResult.CheckFailed
        val body = response.body?.string() ?: return UpdateCheckResult.CheckFailed
        val release = ReleasePayload.parse(body) ?: return UpdateCheckResult.CheckFailed
        return if (!release.draft && release.version.isNewerThan(installed)) {
            UpdateCheckResult.Newer(release)
        } else {
            UpdateCheckResult.NoNewerRelease
        }
    }

    companion object {
        const val LATEST_RELEASE_URL = "https://api.github.com/repos/ignamiranda/hermes-android/releases/latest"

        /**
         * GitHub rejects requests without a User-Agent; naming the app and the repository also
         * tells the owner which client asked. No credential is ever attached.
         */
        const val USER_AGENT = "HermesAndroid-Unofficial/1.0 (+https://github.com/ignamiranda/hermes-android)"

        const val DEFAULT_TIMEOUT_MILLIS = 5_000L

        /**
         * One short-lived client for the check: short connect/read/call timeouts so a launch is
         * never held up, and no automatic retry — a failed check is simply silent until the next
         * launch.
         */
        fun defaultClient(timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(false)
                .build()
    }
}

/**
 * Reads the subset of the GitHub release JSON the notice needs, with an explicit tree walk rather
 * than reflection so an unexpected field can never break parsing.
 *
 * Returns null for anything that is not a usable release (not JSON, no tag, a tag outside this
 * project's version scheme, no release page), which [ReleaseCheck] reports as a failed check.
 */
internal object ReleasePayload {

    fun parse(body: String): LatestRelease? = try {
        val root = JsonParser.parseString(body)
        if (!root.isJsonObject) null else fromObject(root.asJsonObject)
    } catch (e: RuntimeException) {
        // JsonSyntaxException, IllegalStateException on a wrong node type, and friends.
        null
    }

    private fun fromObject(root: JsonObject): LatestRelease? {
        val tag = root.stringOrNull("tag_name") ?: return null
        val htmlUrl = root.stringOrNull("html_url") ?: return null
        val version = AppVersion.parse(tag) ?: return null
        val draft = root.get("draft")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        return LatestRelease(
            tag = tag,
            version = version,
            htmlUrl = htmlUrl,
            apkUrl = apkAssetUrl(root),
            draft = draft,
        )
    }

    /**
     * The APK the release publishes. The pipeline names it `hermes-android-<version>.apk`; if a
     * release carries more than one APK the first pipeline-named one wins, otherwise any `.apk`.
     * A release with no APK still counts as newer — the page itself is the fallback.
     */
    private fun apkAssetUrl(root: JsonObject): String? {
        val assets = root.getAsJsonArray("assets") ?: return null
        val apks = assets.mapNotNull { element ->
            val asset = element as? JsonObject ?: return@mapNotNull null
            val name = asset.stringOrNull("name") ?: return@mapNotNull null
            val url = asset.stringOrNull("browser_download_url") ?: return@mapNotNull null
            if (name.endsWith(".apk", ignoreCase = true)) name to url else null
        }
        return (apks.firstOrNull { it.first.startsWith(APK_PREFIX, ignoreCase = true) }
            ?: apks.firstOrNull())?.second
    }

    private fun JsonObject.stringOrNull(name: String): String? =
        get(name)
            ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString
            ?.takeIf { it.isNotBlank() }

    private const val APK_PREFIX = "hermes-android-"
}
