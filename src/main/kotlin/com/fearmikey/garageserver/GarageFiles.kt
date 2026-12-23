package com.fearmikey.garageserver

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import kotlinx.html.FlowContent
import kotlinx.html.img
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What `/g/<gid>/files/<name>` may serve, by extension. */
internal val FILE_TYPES = mapOf(
    "jpg" to ContentType.Image.JPEG, "jpeg" to ContentType.Image.JPEG, "png" to ContentType.Image.PNG,
    "webp" to ContentType.parse("image/webp"), "gif" to ContentType.Image.GIF, "pdf" to ContentType.Application.Pdf,
)

private val FILE_NAME = Regex("[A-Za-z0-9._-]{1,200}")
private val HTTP_DATE: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

/** A file name pages may link to: the same rule the route applies. */
internal fun isServableFileName(name: String): Boolean =
    name.matches(FILE_NAME) && !name.startsWith(".") && FILE_TYPES.containsKey(name.substringAfterLast('.', "").lowercase())

/** The images folder of the snapshot the garage shows, for versioned links. */
internal fun GarageCall.imagesDir(): File? = ctx.state.currentSnapshot()?.let { s -> runCatching { ctx.paths.resolve("snapshots/${s.dir}/images") }.getOrNull() }

/** True when an `If-None-Match` header names [etag] (or `*`); weak tags compare equal too. */
internal fun etagMatches(ifNoneMatch: String?, etag: String): Boolean {
    if (ifNoneMatch.isNullOrBlank()) return false
    val want = etag.removePrefix("W/")
    return ifNoneMatch.split(',').map { it.trim() }.any { it == "*" || it.removePrefix("W/") == want }
}

/** Cache-Control for a photo: a link that carries the content version never changes. */
internal fun fileCacheControl(requestedVersion: String?, version: String): String = when (requestedVersion) {
    null -> "private, max-age=86400"
    version -> "private, max-age=31536000, immutable"
    else -> "private, no-cache" // a page from before the photo changed: check again next time
}

/**
 * Answers `GET /g/<gid>/files/<name>[?w=<width>][&v=<version>][&download]` for a garage the caller
 * may view (the route checks the role). Serves a file from the current snapshot's images; with an
 * allowed `w`, a resized copy from [ThumbCache] (the original when it can't be made). Strong ETag
 * from the content hash, 304 for a matching `If-None-Match`, Last-Modified, and the sandbox CSP.
 */
internal suspend fun ApplicationCall.respondGarageFile(g: GarageCall, name: String) {
    val q = request.queryParameters
    val snap = g.ctx.state.currentSnapshot()
    val ext = name.substringAfterLast('.', "").lowercase()
    val type = FILE_TYPES[ext]
    if (snap == null || type == null || !isServableFileName(name)) {
        return respondText("Not found.", status = HttpStatusCode.NotFound)
    }
    val width = ImageVariants.parseWidth(q["w"])
    if (width == -1) return respondText("Unsupported width. Use one of ${ImageVariants.WIDTHS.joinToString()}.", status = HttpStatusCode.BadRequest)
    // Only from this garage's current snapshot (GaragePaths refuses anything outside the garage).
    val file = runCatching { g.ctx.paths.resolve("snapshots/${snap.dir}/images/$name") }.getOrNull()
    if (file == null || !file.isFile) return respondText("Not found.", status = HttpStatusCode.NotFound)

    val sha = ContentHashes.sha256(file)
    val version = sha.take(16)
    val download = q["download"] != null
    val variant = if (width != null && !download && ext in ImageVariants.RESIZABLE) ThumbCache(g.ctx.paths).variant(file, sha, width) else null
    val etag = if (variant != null) "\"$version-w$width\"" else "\"$version\""
    val outType = when {
        variant == null -> type
        variant.extension == "png" -> ContentType.Image.PNG
        else -> ContentType.Image.JPEG
    }

    response.header(HttpHeaders.ETag, etag)
    response.header(HttpHeaders.LastModified, HTTP_DATE.format(Instant.ofEpochMilli(file.lastModified())))
    response.header(HttpHeaders.CacheControl, fileCacheControl(q["v"], version))
    response.header("Content-Security-Policy", "default-src 'none'; img-src 'self'; style-src 'unsafe-inline'; sandbox")
    if (etagMatches(request.headers[HttpHeaders.IfNoneMatch], etag)) {
        return respond(HttpStatusCode.NotModified)
    }
    val disposition = if (download) "attachment" else "inline"
    response.header(HttpHeaders.ContentDisposition, "$disposition; filename=\"$name\"")
    response.header(HttpHeaders.ContentType, outType.toString())
    respondFile(variant ?: file)
}

/**
 * Links to photos while a garage page is built: the content version goes into the URL (so the
 * browser may keep it for a year), and pages ask for the size they show. Set by the routes around
 * the page with [rendering]; without it links still work, just without a version.
 */
internal object ImageLinks {
    private val imagesDir = ThreadLocal<File?>()

    fun <T> rendering(dir: File?, block: () -> T): T {
        val previous = imagesDir.get()
        imagesDir.set(dir)
        try {
            return block()
        } finally {
            imagesDir.set(previous)
        }
    }

    fun version(name: String): String? {
        val dir = imagesDir.get() ?: return null
        if (!isServableFileName(name)) return null
        val f = File(dir, name)
        return if (f.isFile) runCatching { ContentHashes.version(f) }.getOrNull() else null
    }

    fun isResizable(name: String) = name.substringAfterLast('.', "").lowercase() in ImageVariants.RESIZABLE

    /** The full-size file, for links that open the photo. */
    fun original(name: String): String = garageHref("/files/$name") + (version(name)?.let { "?v=$it" } ?: "")

    /** A copy at most [width] wide (the original for GIF/WebP). */
    fun sized(name: String, width: Int): String {
        if (!isResizable(name)) return original(name)
        return garageHref("/files/$name?w=$width") + (version(name)?.let { "&v=$it" } ?: "")
    }

    fun srcset(name: String, widths: List<Int>): String = widths.joinToString(", ") { "${sized(name, it)} ${it}w" }
}

/** How a photo is shown: which copies the browser may pick, and the box size hints. */
internal enum class PhotoSlot(val widths: List<Int>, val sizes: String, val width: Int, val height: Int) {
    /** Dashboard vehicle card: 16:9, one to four columns. */
    CARD(listOf(480, 960), "(max-width: 640px) 100vw, (max-width: 900px) 50vw, 400px", 480, 270),
    /** Vehicle page header photo: 220 px wide (full width on phones), 16:10. */
    HERO(listOf(320, 480, 960), "(max-width: 640px) 100vw, 220px", 480, 300),
    /** Mod card cover: full card width, 16:9 (the card crops to that ratio). */
    COVER(listOf(480, 960), "(max-width: 640px) 100vw, 400px", 480, 270),
    /** Record attachment and edit form thumbnails (64 px). */
    THUMB(listOf(160, 320), "64px", 64, 64),
    /** Larger attachment thumbnails (84 px). */
    THUMB_LG(listOf(160, 320), "84px", 84, 84),
}

/**
 * A photo sized for [slot]: srcset/sizes so the browser downloads only what it shows, width/height
 * so the layout doesn't jump, async decoding, and lazy loading unless it is near the top ([eager]).
 */
internal fun FlowContent.photo(name: String, alt: String, slot: PhotoSlot, classes: String? = null, eager: Boolean = false, priority: Boolean = false) {
    img(alt = alt, src = ImageLinks.sized(name, slot.widths.first()), classes = classes) {
        if (ImageLinks.isResizable(name)) {
            attributes["srcset"] = ImageLinks.srcset(name, slot.widths)
            attributes["sizes"] = slot.sizes
        }
        attributes["width"] = slot.width.toString()
        attributes["height"] = slot.height.toString()
        attributes["decoding"] = "async"
        if (!eager && !priority) attributes["loading"] = "lazy"
        if (priority) attributes["fetchpriority"] = "high"
    }
}
