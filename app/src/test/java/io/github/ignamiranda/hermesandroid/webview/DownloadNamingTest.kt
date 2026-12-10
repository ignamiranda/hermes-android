package io.github.ignamiranda.hermesandroid.webview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Filename and MIME resolution for downloads: what the user sees, and what the phone records,
 * for the headers servers actually send.
 */
class DownloadNamingTest {

    @Test
    fun `quoted filename wins over the url`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/files/abc123",
            contentDisposition = """attachment; filename="quarterly report.csv"""",
            headerMimeType = "text/csv",
        )

        assertEquals("quarterly report.csv", spec.fileName)
        assertEquals("text/csv", spec.mimeType)
    }

    @Test
    fun `rfc 5987 filename star is decoded and preferred`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/download?id=7",
            contentDisposition = """attachment; filename="fallback.pdf"; filename*=UTF-8''r%C3%A9sum%C3%A9%20final.pdf""",
            headerMimeType = "application/pdf",
        )

        assertEquals("résumé final.pdf", spec.fileName)
    }

    @Test
    fun `an unquoted filename is accepted`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/download",
            contentDisposition = "attachment; filename=notes.txt",
            headerMimeType = "text/plain",
        )

        assertEquals("notes.txt", spec.fileName)
    }

    @Test
    fun `a plus in a filename stays a plus`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/download",
            contentDisposition = """attachment; filename="a+b.txt"""",
            headerMimeType = "text/plain",
        )

        assertEquals("a+b.txt", spec.fileName)
    }

    @Test
    fun `a path in the header cannot escape downloads`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/download",
            contentDisposition = """attachment; filename="../../evil.exe"""",
            headerMimeType = null,
        )

        assertEquals("evil.exe", spec.fileName)
    }

    @Test
    fun `without a header the last path segment is the name`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/exports/My%20Notes.md?token=1",
            contentDisposition = null,
            headerMimeType = null,
        )

        assertEquals("My Notes.md", spec.fileName)
        assertEquals("text/markdown", spec.mimeType)
    }

    @Test
    fun `a url with no file name falls back to download`() {
        val spec = DownloadNaming.resolve(
            url = "http://127.0.0.1:41234/",
            contentDisposition = null,
            headerMimeType = null,
        )

        assertEquals(DownloadNaming.DEFAULT_FILE_NAME, spec.fileName)
        assertEquals(DownloadNaming.OCTET_STREAM, spec.mimeType)
    }

    @Test
    fun `a generic header type is replaced by the extension's`() {
        val mime = DownloadNaming.mimeType("application/octet-stream", "report.pdf")
        assertEquals("application/pdf", mime)

        val csv = DownloadNaming.mimeType(null, "rows.CSV")
        assertEquals("text/csv", csv)
    }

    @Test
    fun `a real header type is kept, parameters stripped`() {
        assertEquals("application/pdf", DownloadNaming.mimeType("application/pdf; charset=utf-8", "x.bin"))
        assertEquals("text/csv", DownloadNaming.mimeType("TEXT/CSV", "x.pdf"))
    }

    @Test
    fun `an unknown extension stays octet stream`() {
        assertEquals(DownloadNaming.OCTET_STREAM, DownloadNaming.mimeType(null, "artifact.zzz"))
        assertEquals(DownloadNaming.OCTET_STREAM, DownloadNaming.mimeType("", "no-extension"))
    }

    @Test
    fun `an absurdly long name is capped but keeps its extension`() {
        val longName = "a".repeat(400) + ".tar.gz"
        val resolved = DownloadNaming.fileName("""attachment; filename="$longName"""", "http://127.0.0.1/x")

        assertTrue("was ${resolved.length}", resolved.length <= 120)
        assertTrue("was $resolved", resolved.endsWith(".gz"))
    }

    @Test
    fun `control characters never reach the file system`() {
        val resolved = DownloadNaming.fileName("attachment; filename=\"bad\u0000name\n.txt\"", "http://127.0.0.1/x")

        assertEquals("badname.txt", resolved)
    }
}
