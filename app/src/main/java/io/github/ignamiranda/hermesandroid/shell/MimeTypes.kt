package io.github.ignamiranda.hermesandroid.shell

/**
 * Content types for the upstream bundle, keyed by file extension. Mirrors what a static file
 * server (Starlette's FileResponse, which upstream uses) would send for the extensions the
 * bundle actually contains: html, js, css, json, fonts, images, and the PWA manifest.
 */
internal object MimeTypes {

    private val byExtension = mapOf(
        "html" to "text/html; charset=utf-8",
        "htm" to "text/html; charset=utf-8",
        "js" to "text/javascript; charset=utf-8",
        "mjs" to "text/javascript; charset=utf-8",
        "css" to "text/css; charset=utf-8",
        "json" to "application/json; charset=utf-8",
        "map" to "application/json; charset=utf-8",
        "webmanifest" to "application/manifest+json; charset=utf-8",
        "txt" to "text/plain; charset=utf-8",
        "xml" to "application/xml; charset=utf-8",
        "svg" to "image/svg+xml",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "avif" to "image/avif",
        "ico" to "image/x-icon",
        "ttf" to "font/ttf",
        "otf" to "font/otf",
        "woff" to "font/woff",
        "woff2" to "font/woff2",
        "wasm" to "application/wasm",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "mp3" to "audio/mpeg",
    )

    fun forPath(path: String): String {
        val ext = path.substringAfterLast('/').substringAfterLast('.', "").lowercase()
        return byExtension[ext] ?: "application/octet-stream"
    }
}
