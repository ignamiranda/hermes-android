package io.github.ignamiranda.hermesandroid.webview

import android.webkit.WebChromeClient

/**
 * What the system picker is asked for, decided without touching an Intent so the JVM suite can
 * pin it.
 *
 * The upstream `<input type="file" accept="image/png,application/pdf">` reaches the WebView as a
 * list of MIME hints. `ACTION_GET_CONTENT` takes one type plus an optional list, and it does not
 * understand the `.pdf`-style extension hints a page may send — those are dropped rather than
 * passed through as a bogus type that shows nothing.
 */
object FilePickerPolicy {

    // Mirrors WebChromeClient.FileChooserParams.MODE_*; FilePickerPolicyTest pins the numbers
    // against the SDK constants so an Android change cannot silently invert them.
    const val MODE_OPEN = 0
    const val MODE_OPEN_MULTIPLE = 1

    const val ANY_TYPE = "*/*"

    /** Only `MODE_OPEN_MULTIPLE` means multi-select; filing a folder is a different contract. */
    fun allowsMultiple(mode: Int): Boolean = mode == MODE_OPEN_MULTIPLE

    /**
     * The MIME types worth handing the picker: every concrete hint the page listed, or the
     * wildcard type when it listed none it could use.
     */
    fun mimeTypes(acceptTypes: List<String>?): List<String> {
        val concrete = acceptTypes.orEmpty()
            .map { it.trim().lowercase() }
            .filter { it.contains('/') && it != ANY_TYPE }
            .distinct()
        return concrete.ifEmpty { listOf(ANY_TYPE) }
    }
}
