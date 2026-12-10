package io.github.ignamiranda.hermesandroid.shell

import java.io.InputStream

/**
 * Read-only access to the bundled upstream webapp, addressed by bundle-relative path
 * (forward slashes, no leading slash). Implementations exist for the APK's assets
 * ([AssetWebappBundle]) and for a directory on disk (the JVM tests' fixture bundles).
 *
 * The bundle is never patched or rewritten: [ShellServer] only reads files out of it and
 * injects boot globals into the index document at serve time.
 */
interface WebappBundle {
    /** The bundle-relative path (`index.html`, `assets/app.js`, ...) or `null` when absent. */
    fun open(path: String): InputStream?

    /** Convenience for the one document the shell rewrites. */
    fun readText(path: String): String? =
        open(path)?.use { it.readBytes().toString(Charsets.UTF_8) }?.removePrefix("\uFEFF")
}
