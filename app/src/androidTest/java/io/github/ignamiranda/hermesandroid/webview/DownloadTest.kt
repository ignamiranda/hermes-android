package io.github.ignamiranda.hermesandroid.webview

import android.app.DownloadManager
import android.database.Cursor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicReference

/**
 * Criterion: a download from Hermes saves to the phone.
 *
 * Two layers: the listener's decision (file name, MIME, cookie) is checked through a recording
 * sink, and the real path is checked through [DownloadManager] — enqueue then read the row back
 * by title, which is what "it was saved" means before any bytes arrive.
 *
 * Written but NOT run in this environment (no emulator, no device attached).
 */
@RunWith(AndroidJUnit4::class)
class DownloadTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun aDownloadIsResolvedWithItsDispositionNameMimeAndCookie() {
        val recorded = AtomicReference<DownloadRequest?>(null)
        val listener = ShellDownloadListener(
            enqueue = { request -> recorded.set(request); 1L },
            cookieHeader = { url -> if (url.startsWith("http://127.0.0.1:")) "session=abc" else null },
        )

        listener.onDownloadStart(
            "http://127.0.0.1:41234/api/files/9",
            "Hermes/1.0",
            """attachment; filename="notes.md"""",
            "application/octet-stream",
            42L,
        )

        val request = recorded.get()
        assertNotNull("the download was not handed to the downloader", request)
        assertEquals("notes.md", request!!.fileName)
        assertEquals("text/markdown", request.mimeType)
        assertEquals("session=abc", request.cookieHeader)
    }

    @Test
    fun aDownloadWithoutCookiesCarriesNoHeader() {
        val recorded = AtomicReference<DownloadRequest?>(null)
        val listener = ShellDownloadListener(
            enqueue = { request -> recorded.set(request); 1L },
            cookieHeader = { null },
        )

        listener.onDownloadStart("http://127.0.0.1:41234/files/a.csv", null, null, "text/csv", 1L)

        assertNull(recorded.get()!!.cookieHeader)
        assertEquals("a.csv", recorded.get()!!.fileName)
    }

    @Test
    fun theSystemDownloaderTakesTheDownload() {
        val manager = context.getSystemService(DownloadManager::class.java)
        val listener = ShellDownloadListener.forContext(context)
        val title = "hermes-download-test-${System.currentTimeMillis()}.txt"

        // The URL need not answer: enqueueing is what this asserts. The transfer itself runs in
        // the download provider and is not the app's promise here.
        listener.onDownloadStart(
            "http://127.0.0.1:9/$title",
            null,
            """attachment; filename="$title"""",
            "text/plain",
            1L,
        )

        assertTrue("DownloadManager has no row for $title", awaitDownload(manager, title))
    }

    private fun awaitDownload(manager: DownloadManager, title: String): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val cursor = manager.query(DownloadManager.Query())
            if (cursor != null) {
                val found = cursor.use { hasTitle(it, title) }
                if (found) return true
            }
            Thread.sleep(250)
        }
        return false
    }

    private fun hasTitle(cursor: Cursor, title: String): Boolean {
        val index = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE)
        if (index < 0) return false
        while (cursor.moveToNext()) {
            if (cursor.getString(index) == title) return true
        }
        return false
    }
}
