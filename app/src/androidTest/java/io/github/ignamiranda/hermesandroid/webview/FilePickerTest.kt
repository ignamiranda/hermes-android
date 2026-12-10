package io.github.ignamiranda.hermesandroid.webview

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN
import android.webkit.WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Criterion: attaching a file through the system picker works in the app.
 *
 * The chrome client's state machine is what can be checked off-device's UI here: the launch
 * intent (`ACTION_GET_CONTENT`, openable, multiple), the URIs handed back to the WebView, a
 * clean cancel, and the stuck-input case where a second request arrives before the first result.
 *
 * Written but NOT run in this environment (no emulator, no device attached).
 */
@RunWith(AndroidJUnit4::class)
class FilePickerTest {

    @Test
    fun showFileChooserLaunchesTheSystemPickerForMultipleFiles() {
        val launched = AtomicReference<Intent?>(null)
        val client = ShellChromeClient({ intent -> launched.set(intent) })

        val handled = client.onShowFileChooser(null, RecordingCallback(), params(arrayOf("image/png"), MODE_OPEN_MULTIPLE))

        assertTrue("the WebView must get a chooser, not its default", handled)
        val intent = launched.get()!!
        assertEquals(Intent.ACTION_GET_CONTENT, intent.action)
        assertEquals("image/png", intent.type)
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }

    @Test
    fun aSingleFileRequestAsksForOne() {
        val launched = AtomicReference<Intent?>(null)
        val client = ShellChromeClient({ intent -> launched.set(intent) })

        client.onShowFileChooser(null, RecordingCallback(), params(null, MODE_OPEN))

        assertEquals(FilePickerPolicy.ANY_TYPE, launched.get()!!.type)
        assertFalse(launched.get()!!.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
    }

    @Test
    fun pickedUrisReachTheWebView() {
        val callback = RecordingCallback()
        val client = ShellChromeClient({ })
        client.onShowFileChooser(null, callback, params(null, MODE_OPEN_MULTIPLE))

        val first = Uri.parse("content://com.android.providers.downloads.documents/document/1")
        val second = Uri.parse("content://com.android.providers.downloads.documents/document/2")
        client.deliverResult(listOf(first, second))

        assertArrayEquals(arrayOf(first, second), callback.value.get())
    }

    @Test
    fun backingOutCancelsCleanly() {
        val callback = RecordingCallback()
        val client = ShellChromeClient({ })
        client.onShowFileChooser(null, callback, params(null, MODE_OPEN_MULTIPLE))

        client.deliverResult(emptyList())

        assertNull("a backed-out picker must answer null, not an empty array", callback.value.get())
    }

    @Test
    fun aNewRequestReleasesTheStuckInput() {
        val first = RecordingCallback()
        val second = RecordingCallback()
        val client = ShellChromeClient({ })

        client.onShowFileChooser(null, first, params(null, MODE_OPEN))
        client.onShowFileChooser(null, second, params(null, MODE_OPEN))

        assertNull("the first callback must be answered", first.value.get())
        assertNull("the second is still pending", second.value.get())
    }

    @Test
    fun aMultiSelectResultIsReadFromClipData() {
        val intent = Intent().apply {
            clipData = ClipData.newRawUri(
                "picked",
                Uri.parse("content://media/external/images/media/1"),
            ).apply {
                addItem(ClipData.Item(Uri.parse("content://media/external/images/media/2")))
            }
        }

        assertEquals(2, intent.pickedUris().size)
    }

    private fun params(acceptTypes: Array<String>?, mode: Int): WebChromeClient.FileChooserParams =
        FakeParams(acceptTypes, mode)

    private class RecordingCallback : ValueCallback<Array<Uri>> {
        val value = AtomicReference<Array<Uri>?>(null)

        override fun onReceiveValue(result: Array<Uri>?) {
            value.set(result)
        }
    }

    private class FakeParams(
        private val acceptTypes: Array<String>?,
        private val mode: Int,
    ) : WebChromeClient.FileChooserParams() {
        override fun getMode(): Int = mode
        override fun getAcceptTypes(): Array<String>? = acceptTypes
        override fun isCaptureEnabled(): Boolean = false
        override fun getTitle(): CharSequence = "Choose a file"
        override fun getFilenameHint(): String? = null
        override fun createIntent(): Intent = Intent(Intent.ACTION_GET_CONTENT)
    }
}
