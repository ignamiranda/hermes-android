package io.github.ignamiranda.hermesandroid.update

/**
 * A versionName in this project's scheme: `<Hermes major>.<minor>.<patch>.<shell revision>`,
 * four numeric components, e.g. `1.0.0.137` is "Hermes v1.0.0, shell commit 137"
 * (`docs/release.md`, `GLOSSARY.md`).
 *
 * Comparison is component-wise numeric and never lexical: revision 10 is newer than revision 9,
 * and the four components bound the release tag the pipeline publishes (`v<versionName>`).
 * Anything else — three components, a suffix such as `-rc1`, a non-numeric part — does not parse
 * and is therefore never treated as newer.
 *
 * Pure Kotlin: the installed side is supplied through [InstalledVersion], so the whole decision is
 * a JVM test rather than a device test.
 */
data class AppVersion(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val revision: Int,
) : Comparable<AppVersion> {

    override fun compareTo(other: AppVersion): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        return revision.compareTo(other.revision)
    }

    /** True only when this version is strictly above [installed]; equal is not newer. */
    fun isNewerThan(installed: AppVersion): Boolean = compareTo(installed) > 0

    override fun toString(): String = "$major.$minor.$patch.$revision"

    companion object {
        /**
         * Parses a release tag (`v1.0.0.11`) or a versionName (`1.0.0.11`), or returns null when
         * the text is not exactly four numeric components. A tag that does not parse can never be
         * reported as newer, which keeps a hand-made or foreign tag from prompting an update.
         */
        fun parse(raw: String?): AppVersion? {
            val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val withoutPrefix = if (text.startsWith("v", ignoreCase = true)) text.substring(1) else text
            val parts = withoutPrefix.split('.')
            if (parts.size != COMPONENT_COUNT) return null
            val numbers = parts.map { part ->
                if (part.isEmpty() || part.any { !it.isDigit() }) return null
                part.toIntOrNull() ?: return null
            }
            return AppVersion(numbers[0], numbers[1], numbers[2], numbers[3])
        }

        private const val COMPONENT_COUNT = 4
    }
}

/**
 * Where the installed versionName comes from. The Android implementation reads the package
 * ([PackageInstalledVersion]); tests hand in a plain string, so no PackageManager is involved in
 * the comparison.
 */
fun interface InstalledVersion {
    fun versionName(): String?
}

/**
 * The one comparison the app makes: the release tag is newer than the installed versionName.
 *
 * Returns the parsed release version when it is strictly newer, otherwise null — a malformed tag,
 * a malformed installed version, an equal version and an older one all answer null, so the caller
 * only has to check for a non-null result.
 */
object UpdateVersions {

    fun newerRelease(installedVersionName: String?, releaseTag: String?): AppVersion? {
        val installed = AppVersion.parse(installedVersionName) ?: return null
        val release = AppVersion.parse(releaseTag) ?: return null
        return release.takeIf { it.isNewerThan(installed) }
    }
}
