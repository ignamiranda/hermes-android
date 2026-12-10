package io.github.ignamiranda.hermesandroid.webview

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.webkit.CookieManager
import android.webkit.DownloadListener
import java.io.ByteArrayOutputStream

/** The file a download should produce: the name the user sees and the type the phone records. */
data class DownloadSpec(val fileName: String, val mimeType: String)

/** One enqueue, with everything the downloader needs and nothing from the WebView. */
data class DownloadRequest(
    val url: String,
    val fileName: String,
    val mimeType: String,
    val cookieHeader: String?,
)

/**
 * Saves a download the way Android expects: through [DownloadManager], into the phone's public
 * Downloads folder, with a completion notification. The download keeps running if the user
 * leaves the app, and the file is visible in Files without a storage permission (the download
 * provider owns the write).
 *
 * The interesting part — what to call the file and what type to give it — is [DownloadNaming],
 * pure and JVM-tested; this class only turns a request into a [DownloadManager.Request].
 */
class ShellDownloadListener(
    private val enqueue: (DownloadRequest) -> Long,
    private val cookieHeader: (String) -> String? = { null },
) : DownloadListener {

    override fun onDownloadStart(
        url: String?,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        contentLength: Long,
    ) {
        val target = url ?: return
        val spec = DownloadNaming.resolve(target, contentDisposition, mimetype)
        enqueue(
            DownloadRequest(
                url = target,
                fileName = spec.fileName,
                mimeType = spec.mimeType,
                // The shell's own pages are cookie-authenticated; a download that arrives without
                // them is a login redirect saved under the attachment's name.
                cookieHeader = cookieHeader(target)?.takeIf { it.isNotBlank() },
            ),
        )
    }

    companion object {
        /** The real thing: enqueues with the system downloader and the WebView's cookies. */
        fun forContext(context: Context): ShellDownloadListener {
            val manager = context.getSystemService(DownloadManager::class.java)
            return ShellDownloadListener(
                enqueue = { request -> enqueueWith(manager, request) },
                cookieHeader = { url -> CookieManager.getInstance().getCookie(url) },
            )
        }

        private fun enqueueWith(manager: DownloadManager, request: DownloadRequest): Long = try {
            manager.enqueue(request.toDownloadManagerRequest())
        } catch (t: RuntimeException) {
            // A data:/blob: URL the downloader cannot fetch, or Downloads disabled on the device:
            // a failed download must not take the app down.
            Log.w("HermesDownload", "could not enqueue ${request.url}", t)
            -1L
        }
    }
}

internal fun DownloadRequest.toDownloadManagerRequest(): DownloadManager.Request =
    DownloadManager.Request(Uri.parse(url))
        .setTitle(fileName)
        .setMimeType(mimeType)
        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        .apply { cookieHeader?.let { addRequestHeader("Cookie", it) } }

/**
 * Filename and MIME resolution for downloads, independent of Android.
 *
 * A server names a download in `Content-Disposition` (RFC 6266: `filename*=UTF-8''…` beats
 * `filename=…`), and sometimes names it nowhere, in which case the URL's last path segment is
 * the only hint. Either can carry a path, a control character or a percent-encoded name, so
 * every candidate is reduced to one safe file name before the downloader sees it.
 *
 * The MIME type is the server's, unless it said nothing useful (`application/octet-stream` is
 * the "no idea" type), and then the extension decides.
 */
object DownloadNaming {

    const val OCTET_STREAM = "application/octet-stream"
    const val DEFAULT_FILE_NAME = "download"

    private const val MAX_NAME_LENGTH = 120

    private val FILENAME_STAR = Regex("""filename\*\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
    private val FILENAME = Regex("""filename\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^;]+))""", RegexOption.IGNORE_CASE)

    fun resolve(url: String, contentDisposition: String?, headerMimeType: String?): DownloadSpec {
        val fileName = fileName(contentDisposition, url)
        return DownloadSpec(fileName, mimeType(headerMimeType, fileName))
    }

    fun fileName(contentDisposition: String?, url: String): String {
        val declared = fromContentDisposition(contentDisposition)
        val fromPath = fromUrl(url)
        return sanitize(declared ?: fromPath ?: DEFAULT_FILE_NAME) ?: DEFAULT_FILE_NAME
    }

    /** RFC 5987/6266: `filename*=UTF-8''report%20one.pdf` first, then `filename="…"`. */
    internal fun fromContentDisposition(header: String?): String? {
        if (header.isNullOrBlank()) return null
        FILENAME_STAR.find(header)?.let { match ->
            var value = match.groupValues[1].trim()
            // charset'language'value — the charset is always UTF-8 here in practice.
            val firstQuote = value.indexOf('\'')
            if (firstQuote >= 0) {
                val secondQuote = value.indexOf('\'', firstQuote + 1)
                if (secondQuote >= 0) value = value.substring(secondQuote + 1)
            }
            percentDecode(value).takeIf { it.isNotBlank() }?.let { return it }
        }
        val match = FILENAME.find(header) ?: return null
        val quoted = match.groupValues[1]
        val bare = match.groupValues[2]
        val value = if (quoted.isNotEmpty()) {
            quoted.replace("\\\"", "\"").replace("\\\\", "\\")
        } else {
            bare.trim()
        }
        return percentDecode(value).takeIf { it.isNotBlank() }
    }

    /** The last path segment of [url], percent-decoded, or null when the URL names no file. */
    internal fun fromUrl(url: String): String? {
        val withoutFragmentOrQuery = url.substringBefore('#').substringBefore('?')
        // Drop the scheme and authority first: on a bare origin the last '/' would otherwise
        // hand back "127.0.0.1:41234" as a file name.
        val withoutScheme = if (withoutFragmentOrQuery.contains("://")) {
            withoutFragmentOrQuery.substringAfter("://")
        } else {
            withoutFragmentOrQuery
        }
        val path = withoutScheme.substringAfter('/', "")
        val last = path.trimEnd('/').substringAfterLast('/')
        if (last.isBlank()) return null
        return percentDecode(last).takeIf { it.isNotBlank() }
    }

    /**
     * One safe file name: no directory part, no control characters, no bare `.`/`..`, capped to
     * something a filesystem and the notification shade can both show.
     */
    internal fun sanitize(raw: String): String? {
        val stripped = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val cleaned = stripped.filter { it.code >= 0x20 && it.code != 0x7f }.trim()
        if (cleaned.isEmpty() || cleaned.all { it == '.' }) return null
        return if (cleaned.length <= MAX_NAME_LENGTH) cleaned else truncate(cleaned)
    }

    /** The server's type when it said something real, otherwise the extension's, otherwise none. */
    fun mimeType(headerMimeType: String?, fileName: String): String {
        val declared = headerMimeType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (declared.isNotEmpty() && declared.contains('/') && declared != OCTET_STREAM && declared != "binary/octet-stream") {
            return declared
        }
        return byExtension[fileName.substringAfterLast('.', "").lowercase()] ?: OCTET_STREAM
    }

    /**
     * Decodes percent escapes as UTF-8 bytes. `URLDecoder` is wrong here: it turns `+` into a
     * space, and a `+` in a filename is a plus.
     */
    internal fun percentDecode(value: String): String {
        if (value.indexOf('%') < 0) return value
        val bytes = ByteArrayOutputStream(value.length)
        var index = 0
        while (index < value.length) {
            val c = value[index]
            if (c == '%' && index + 2 < value.length) {
                val code = value.substring(index + 1, index + 3).toIntOrNull(16)
                if (code != null) {
                    bytes.write(code)
                    index += 3
                    continue
                }
            }
            val encoded = c.toString().toByteArray(Charsets.UTF_8)
            bytes.write(encoded, 0, encoded.size)
            index++
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }

    private fun truncate(name: String): String {
        val dot = name.lastIndexOf('.')
        val extension = if (dot > 0 && name.length - dot <= 16) name.substring(dot) else ""
        val base = if (extension.isEmpty()) name else name.substring(0, dot)
        return base.take(MAX_NAME_LENGTH - extension.length) + extension
    }

    private val byExtension = mapOf(
        "pdf" to "application/pdf",
        "csv" to "text/csv",
        "txt" to "text/plain",
        "md" to "text/markdown",
        "json" to "application/json",
        "xml" to "application/xml",
        "html" to "text/html",
        "zip" to "application/zip",
        "gz" to "application/gzip",
        "tar" to "application/x-tar",
        "7z" to "application/x-7z-compressed",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "svg" to "image/svg+xml",
        "heic" to "image/heic",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "m4a" to "audio/mp4",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "ppt" to "application/vnd.ms-powerpoint",
        "pptx" to "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        "apk" to "application/vnd.android.package-archive",
    )
}
