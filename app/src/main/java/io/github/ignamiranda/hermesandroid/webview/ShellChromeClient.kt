package io.github.ignamiranda.hermesandroid.webview

import android.content.Intent
import android.net.Uri
import android.util.Log
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView

/**
 * Bridges the WebView's file-chooser request to the activity's `ActivityResultLauncher`.
 *
 * The WebView hands over a `ValueCallback` that must be answered exactly once, on the main
 * thread, or the page's `<input type="file">` stays disabled forever. Three cases matter:
 * the user picks files (post the URIs), the user backs out (post null), and a second request
 * arrives while one is pending (answer the first with null before taking the new one).
 *
 * The launcher itself is supplied by the host activity — `ShellChromeClient` owns the state
 * machine, not the activity lifecycle.
 */
class ShellChromeClient(
    private val launch: (Intent) -> Unit,
) : WebChromeClient() {

    private var pending: ValueCallback<Array<Uri>>? = null

    override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
    ): Boolean {
        val callback = filePathCallback ?: return false
        // A request while another is in flight: the old callback is still owed an answer.
        pending?.onReceiveValue(null)
        pending = callback
        return try {
            launch(pickerIntent(fileChooserParams))
            true
        } catch (t: Throwable) {
            // No Files app, or the activity is gone: answer the page instead of freezing it.
            Log.w(TAG, "no activity could show a file picker", t)
            pending = null
            callback.onReceiveValue(null)
            false
        }
    }

    /**
     * The activity's launcher result. A null or empty list means the user backed out, which must
     * reach the WebView as null — an empty array is a pick of zero files and leaves the page
     * waiting for input.
     */
    fun deliverResult(uris: List<Uri>?) {
        val callback = pending ?: return
        pending = null
        callback.onReceiveValue(uris?.takeIf { it.isNotEmpty() }?.toTypedArray())
    }

    private companion object {
        const val TAG = "HermesFilePicker"
    }
}

/**
 * `ACTION_GET_CONTENT` with `CATEGORY_OPENABLE` and, when the page asked for several files,
 * `EXTRA_ALLOW_MULTIPLE`. Multi-select results come back in clip data; single ones in `data`.
 */
internal fun pickerIntent(params: WebChromeClient.FileChooserParams?): Intent {
    val mimeTypes = FilePickerPolicy.mimeTypes(params?.acceptTypes?.toList())
    val mode = params?.mode ?: FilePickerPolicy.MODE_OPEN
    val intent = Intent(Intent.ACTION_GET_CONTENT)
        .addCategory(Intent.CATEGORY_OPENABLE)
        .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, FilePickerPolicy.allowsMultiple(mode))
    if (mimeTypes.size == 1) {
        intent.type = mimeTypes.single()
    } else {
        intent.type = FilePickerPolicy.ANY_TYPE
        intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
    }
    return intent
}

/** Every URI a picker result carries: clip data for a multi-select, data for a single pick. */
internal fun Intent.pickedUris(): List<Uri> {
    val clip = clipData ?: return listOfNotNull(data)
    return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
}
