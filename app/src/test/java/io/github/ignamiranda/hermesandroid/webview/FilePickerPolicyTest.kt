package io.github.ignamiranda.hermesandroid.webview

import android.webkit.WebChromeClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the picker is asked for. The mode numbers are the SDK's; the MIME list is the page's,
 * reduced to something `ACTION_GET_CONTENT` understands.
 */
class FilePickerPolicyTest {

    @Test
    fun `the mode constants match the SDK's`() {
        assertEquals(WebChromeClient.FileChooserParams.MODE_OPEN, FilePickerPolicy.MODE_OPEN)
        assertEquals(
            WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE,
            FilePickerPolicy.MODE_OPEN_MULTIPLE,
        )
    }

    @Test
    fun `only the multiple mode is multiple`() {
        assertTrue(FilePickerPolicy.allowsMultiple(FilePickerPolicy.MODE_OPEN_MULTIPLE))
        assertFalse(FilePickerPolicy.allowsMultiple(FilePickerPolicy.MODE_OPEN))
    }

    @Test
    fun `a page with no accept hints gets the wildcard`() {
        assertEquals(listOf("*/*"), FilePickerPolicy.mimeTypes(null))
        assertEquals(listOf("*/*"), FilePickerPolicy.mimeTypes(emptyList()))
        assertEquals(listOf("*/*"), FilePickerPolicy.mimeTypes(listOf("", "  ")))
    }

    @Test
    fun `concrete accept hints are kept`() {
        assertEquals(listOf("image/png"), FilePickerPolicy.mimeTypes(listOf("image/png")))
        assertEquals(
            listOf("image/png", "application/pdf"),
            FilePickerPolicy.mimeTypes(listOf("image/png", "application/pdf")),
        )
    }

    @Test
    fun `extension hints a chooser cannot use are dropped`() {
        assertEquals(listOf("*/*"), FilePickerPolicy.mimeTypes(listOf(".pdf", ".docx")))
        assertEquals(listOf("image/*"), FilePickerPolicy.mimeTypes(listOf(".pdf", "image/*")))
    }

    @Test
    fun `hints are lowercased and de-duplicated`() {
        assertEquals(listOf("image/png"), FilePickerPolicy.mimeTypes(listOf("IMAGE/PNG", "image/png")))
    }
}
