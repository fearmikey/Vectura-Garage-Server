package com.fearmikey.garageserver

import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parameters
import io.ktor.server.application.Application
import io.ktor.server.routing.routingRoot
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Resized photos: math, EXIF orientation, metadata stripping, the disk cache and the HTTP caching of /files. */
class ImageVariantsTest {
    private val dir = Files.createTempDirectory("garage-images-test").toFile()
    private val config = Config(File(dir, "data"), null, BACKUP_FILE_NAME, 0, 3, 50L * 1024 * 1024, false, null)

    @AfterTest
    fun cleanup() {
        dir.deleteRecursively()
    }

    // --- test images -------------------------------------------------------------------------

    private val red = Color(220, 30, 30).rgb
    private val green = Color(30, 200, 30).rgb
    private val blue = Color(30, 30, 220).rgb
    private val white = Color(250, 250, 250).rgb

    /** Stored image with four colored quadrants: top-left red, top-right green, bottom-left blue, bottom-right white. */
    private fun quadrants(w: Int, h: Int): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until h) for (x in 0 until w) {
            img.setRGB(x, y, if (y < h / 2) (if (x < w / 2) red else green) else (if (x < w / 2) blue else white))
        }
        return img
    }

    /** An APP1 Exif segment (big- or little-endian) with Orientation and an ImageDescription that stands in for GPS data. */
    private fun exifSegment(orientation: Int, little: Boolean = false): ByteArray {
        val secret = "GPS-SECRET-47.6N-122.3W\u0000".toByteArray(Charsets.ISO_8859_1)
        val tiff = ByteArrayOutputStream()
        fun u16(v: Int) = if (little) { tiff.write(v and 0xFF); tiff.write(v shr 8 and 0xFF) } else { tiff.write(v shr 8 and 0xFF); tiff.write(v and 0xFF) }
        fun u32(v: Int) = if (little) { u16(v and 0xFFFF); u16(v ushr 16) } else { u16(v ushr 16); u16(v and 0xFFFF) }
        tiff.write(if (little) 'I'.code else 'M'.code); tiff.write(if (little) 'I'.code else 'M'.code)
        u16(42); u32(8)
        u16(2) // entries
        u16(0x010E); u16(2); u32(secret.size); u32(8 + 2 + 2 * 12 + 4) // ImageDescription -> after the IFD
        u16(0x0112); u16(3); u32(1); u16(orientation); u16(0)
        u32(0) // next IFD
        tiff.write(secret)
        val body = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + tiff.toByteArray()
        val len = body.size + 2
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + body
    }

    private fun jpeg(img: BufferedImage, orientation: Int? = null, little: Boolean = false): ByteArray {
        val plain = ImageVariants.encodeJpeg(img, 0.95f)
        if (orientation == null) return plain
        // Right after SOI, like a phone camera writes it.
        return plain.copyOfRange(0, 2) + exifSegment(orientation, little) + plain.copyOfRange(2, plain.size)
    }

    private fun decode(bytes: ByteArray): BufferedImage = ImageIO.read(ByteArrayInputStream(bytes))

    private fun near(actual: Int, expected: Int): Boolean {
        val a = Color(actual); val e = Color(expected)
        return abs(a.red - e.red) < 40 && abs(a.green - e.green) < 40 && abs(a.blue - e.blue) < 40
    }

    private fun corners(img: BufferedImage): List<Int> {
        val (w, h) = img.width to img.height
        return listOf(img.getRGB(w / 4, h / 4), img.getRGB(3 * w / 4, h / 4), img.getRGB(w / 4, 3 * h / 4), img.getRGB(3 * w / 4, 3 * h / 4))
    }

    private fun write(name: String, bytes: ByteArray): File = File(dir, name).also { it.writeBytes(bytes) }

    // --- math ---------------------------------------------------------------------------------

    @Test
    fun resizeMathNeverUpscalesAndKeepsProportions() {
        assertEquals(480 to 360, ImageVariants.targetSize(4000, 3000, 480))
        assertEquals(160 to 213, ImageVariants.targetSize(3000, 4000, 160))
        assertEquals(1600 to 900, ImageVariants.targetSize(3840, 2160, 1600))
        assertEquals(300 to 200, ImageVariants.targetSize(300, 200, 480)) // smaller than asked: as is
        assertEquals(480 to 1, ImageVariants.targetSize(10000, 5, 480)) // never 0 px tall
        assertEquals(3000 to 4000, ImageVariants.displayedSize(4000, 3000, 6))
        assertEquals(4000 to 3000, ImageVariants.displayedSize(4000, 3000, 3))
        assertEquals(4, ImageVariants.subsampling(4000, 3000, 480)) // keeps >= 2x the target (1000 px)
        assertEquals(1, ImageVariants.subsampling(4000, 3000, 1600))
        assertTrue(ImageVariants.subsampling(20000, 15000, 1600) >= 5) // memory bound: about 16 MP decoded at most
    }

    @Test
    fun widthAllowlist() {
        assertNull(ImageVariants.parseWidth(null))
        for (w in listOf(160, 320, 480, 960, 1600)) assertEquals(w, ImageVariants.parseWidth("$w"))
        for (bad in listOf("0", "100", "481", "-160", "2000", "abc", "", "1e3")) assertEquals(-1, ImageVariants.parseWidth(bad), bad)
    }

    // --- orientation and metadata -----------------------------------------------------------

    @Test
    fun readsExifOrientationInBothByteOrders() {
        val img = quadrants(40, 20)
        for (o in 1..8) {
            assertEquals(o, ImageVariants.exifOrientation(jpeg(img, o)), "big-endian $o")
            assertEquals(o, ImageVariants.exifOrientation(jpeg(img, o, little = true)), "little-endian $o")
        }
        assertEquals(1, ImageVariants.exifOrientation(jpeg(img)))
        assertEquals(1, ImageVariants.exifOrientation(byteArrayOf(1, 2, 3)))
        assertEquals(1, ImageVariants.exifOrientation(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte(), 0, 1))) // truncated
    }

    @Test
    fun allEightOrientationsComeOutUpright() {
        // Where the stored quadrants end up when shown (TL, TR, BL, BR), per the EXIF spec.
        val expected = mapOf(
            1 to listOf(red, green, blue, white),
            2 to listOf(green, red, white, blue), // mirrored left-right
            3 to listOf(white, blue, green, red), // turned 180
            4 to listOf(blue, white, red, green), // mirrored top-bottom
            5 to listOf(red, blue, green, white), // transposed
            6 to listOf(blue, red, white, green), // turned 90 clockwise
            7 to listOf(white, green, blue, red), // transversed
            8 to listOf(green, white, red, blue), // turned 90 counterclockwise
        )
        val stored = quadrants(800, 400)
        for ((o, want) in expected) {
            // Exact pixel moves first.
            val turned = ImageVariants.applyOrientation(stored, o)
            assertEquals(if (o >= 5) 400 to 800 else 800 to 400, turned.width to turned.height, "orientation $o size")
            assertEquals(want, corners(turned), "orientation $o (pixels)")
            // Then through a real JPEG file and the resizer: 480 px wide as shown.
            val v = assertNotNull(ImageVariants.render(write("o$o.jpg", jpeg(stored, o)), 480), "orientation $o")
            val out = decode(v.bytes)
            assertEquals(if (o >= 5) 400 to 800 else 480 to 240, out.width to out.height, "orientation $o variant size")
            corners(out).zip(want).forEachIndexed { i, (a, e) -> assertTrue(near(a, e), "orientation $o corner $i: ${Integer.toHexString(a)}") }
        }
    }

    @Test
    fun variantsCarryNoMetadata() {
        val original = jpeg(quadrants(1200, 900), 6)
        assertTrue(String(original, Charsets.ISO_8859_1).contains("GPS-SECRET"))
        val v = assertNotNull(ImageVariants.render(write("meta.jpg", original), 480))
        val text = String(v.bytes, Charsets.ISO_8859_1)
        assertFalse(text.contains("GPS-SECRET"), "description/GPS stripped")
        assertFalse(text.contains("Exif"), "no EXIF block")
        assertFalse(hasMarker(v.bytes, 0xE1), "no APP1")
        assertEquals("jpg", v.format)
        assertEquals(480 to 640, v.width to v.height)
    }

    private fun hasMarker(b: ByteArray, marker: Int): Boolean {
        var p = 2
        while (p + 4 <= b.size && (b[p].toInt() and 0xFF) == 0xFF) {
            val m = b[p + 1].toInt() and 0xFF
            if (m == marker) return true
            if (m == 0xDA) return false
            p += 2 + (((b[p + 2].toInt() and 0xFF) shl 8) or (b[p + 3].toInt() and 0xFF))
        }
        return false
    }

    @Test
    fun pngKeepsTransparencyAndOpaquePngBecomesJpeg() {
        val clear = BufferedImage(1000, 500, BufferedImage.TYPE_INT_ARGB) // fully transparent
        val png = ByteArrayOutputStream().also { ImageIO.write(clear, "png", it) }.toByteArray()
        val v = assertNotNull(ImageVariants.render(write("logo.png", png), 160))
        assertEquals("png", v.format)
        assertEquals(160 to 80, v.width to v.height)
        val opaque = ByteArrayOutputStream().also { ImageIO.write(quadrants(1000, 500), "png", it) }.toByteArray()
        assertEquals("jpg", assertNotNull(ImageVariants.render(write("shot.png", opaque), 160)).format)
    }

    @Test
    fun nonImagesAndCorruptFilesAreNotResized() {
        assertNull(ImageVariants.render(write("r.pdf", "%PDF-1.4\n%%EOF".toByteArray()), 160))
        assertNull(ImageVariants.render(write("a.gif", ByteArray(10)), 160))
        assertNull(ImageVariants.render(write("bad.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())), 160))
        assertNull(ImageVariants.render(write("junk.jpg", ByteArray(5000) { it.toByte() }), 160))
    }

    // --- disk cache ---------------------------------------------------------------------------

    private fun snapshotPhoto(paths: GaragePaths, snap: String, name: String, bytes: ByteArray): File =
        File(paths.snapshotsDir, "$snap/images/$name").also { it.parentFile.mkdirs(); it.writeBytes(bytes) }

    @Test
    fun cacheMakesEachCopyOnceAndWritesAtomically() = runBlocking {
        val paths = GaragePaths(File(dir, "data"), 1)
        val photo = snapshotPhoto(paths, "s1", "car.jpg", jpeg(quadrants(2000, 1500)))
        val sha = ContentHashes.sha256(photo)
        val cache = ThumbCache(paths)
        assertNull(cache.existing(sha, 480)) // miss
        // Eight requests at once: one copy, no temp files left behind.
        val results = (1..8).map { async(kotlinx.coroutines.Dispatchers.IO) { cache.variant(photo, sha, 480) } }.awaitAll()
        val first = assertNotNull(results.first())
        assertTrue(results.all { it == first })
        assertEquals("$sha-480.jpg", first.name)
        assertEquals(paths.thumbsDir.canonicalFile, first.parentFile.canonicalFile)
        assertEquals(listOf(first.name), paths.thumbsDir.list()!!.toList())
        val bytes = first.readBytes()
        first.setLastModified(System.currentTimeMillis() - 1000) // a hit must not write the file again
        val stamp = first.lastModified()
        assertEquals(first, cache.variant(photo, sha, 480)) // hit
        assertEquals(stamp, first.lastModified())
        assertContentEquals(bytes, first.readBytes())
        assertEquals(360, decode(bytes).height)
    }

    @Test
    fun corruptPhotoIsTriedOnceThenServedAsIs() = runBlocking {
        val paths = GaragePaths(File(dir, "data"), 1)
        val photo = snapshotPhoto(paths, "s1", "bad.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        val sha = ContentHashes.sha256(photo)
        val cache = ThumbCache(paths)
        assertNull(cache.variant(photo, sha, 160))
        assertTrue(cache.failed(sha, 160))
        assertNull(cache.variant(photo, sha, 160))
    }

    @Test
    fun sweepDropsCopiesOfPrunedPhotosAndCapEvictsOldest() = runBlocking {
        val paths = GaragePaths(File(dir, "data"), 1)
        val keep = snapshotPhoto(paths, "s1", "keep.jpg", jpeg(quadrants(1000, 800)))
        val gone = snapshotPhoto(paths, "s2", "gone.jpg", jpeg(quadrants(900, 800)))
        val cache = ThumbCache(paths)
        val k = assertNotNull(cache.variant(keep, ContentHashes.sha256(keep), 160))
        val g = assertNotNull(cache.variant(gone, ContentHashes.sha256(gone), 160))
        val tmp = File(paths.thumbsDir, ".tmp-crashed").also { it.writeBytes(ByteArray(3)); it.setLastModified(System.currentTimeMillis() - 2 * 3_600_000L) }
        File(paths.snapshotsDir, "s2").deleteRecursively() // snapshot pruned
        assertEquals(2, cache.sweep())
        assertTrue(k.isFile)
        assertFalse(g.exists())
        assertFalse(tmp.exists())

        // Size cap: the least recently used copies go first.
        val small = ThumbCache(paths, maxBytes = 1)
        val big = assertNotNull(small.variant(keep, ContentHashes.sha256(keep), 960))
        assertTrue(big.isFile) // the copy just made stays
        assertFalse(k.exists())
        big.setLastModified(2_000)
        val older = assertNotNull(cache.variant(keep, ContentHashes.sha256(keep), 320)).also { it.setLastModified(1_000) }
        val newer = assertNotNull(cache.variant(keep, ContentHashes.sha256(keep), 480))
        ThumbCache(paths, maxBytes = newer.length()).enforceCap()
        assertFalse(older.exists())
        assertTrue(newer.exists())
    }

    // --- HTTP ---------------------------------------------------------------------------------

    @Test
    fun etagHelpers() {
        assertTrue(etagMatches("\"abc\"", "\"abc\""))
        assertTrue(etagMatches("W/\"abc\"", "\"abc\""))
        assertTrue(etagMatches("\"x\", \"abc\"", "\"abc\""))
        assertTrue(etagMatches("*", "\"abc\""))
        assertFalse(etagMatches("\"abc-w480\"", "\"abc\""))
        assertFalse(etagMatches(null, "\"abc\""))
        assertEquals("private, max-age=86400", fileCacheControl(null, "v1"))
        assertEquals("private, max-age=31536000, immutable", fileCacheControl("v1", "v1"))
        assertEquals("private, no-cache", fileCacheControl("old", "v1"))
    }

    private suspend fun ApplicationTestBuilder.signedIn(): io.ktor.client.HttpClient {
        val anon = createClient { followRedirects = false }
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        val big = jpeg(quadrants(3200, 2400), 6)
        Ingestor(config, store).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 43, mapOf("images/car.jpg" to big, "images/p1.jpg" to big)) }, "Test")
        return createClient { install(io.ktor.client.plugins.cookies.HttpCookies); followRedirects = false }.also {
            it.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        }
    }

    @Test
    fun filesRouteServesSizedCopiesWithEtags() = testApplication {
        var app: Application? = null
        application { garageServer(config); app = this }
        val browser = signedIn()
        val original = browser.get("/g/1/files/car.jpg")
        assertEquals(HttpStatusCode.OK, original.status)
        val originalBytes = original.readRawBytes()
        assertTrue("GPS-SECRET" in String(originalBytes, Charsets.ISO_8859_1)) // the original is untouched
        val etag = assertNotNull(original.headers[HttpHeaders.ETag])
        assertTrue(Regex("\"[0-9a-f]{16}\"").matches(etag), etag)
        assertNotNull(original.headers[HttpHeaders.LastModified])
        assertEquals("private, max-age=86400", original.headers[HttpHeaders.CacheControl])
        assertTrue(original.headers["Content-Security-Policy"]!!.contains("sandbox"))

        val sized = browser.get("/g/1/files/car.jpg?w=480")
        assertEquals(HttpStatusCode.OK, sized.status)
        assertEquals("image/jpeg", sized.headers[HttpHeaders.ContentType])
        val sizedBytes = sized.readRawBytes()
        assertTrue(sizedBytes.size * 5 < originalBytes.size, "${sizedBytes.size} vs ${originalBytes.size}")
        assertFalse("GPS-SECRET" in String(sizedBytes, Charsets.ISO_8859_1))
        assertEquals(480 to 640, decode(sizedBytes).let { it.width to it.height }) // upright portrait
        val sizedTag = assertNotNull(sized.headers[HttpHeaders.ETag])
        assertEquals(etag.dropLast(1) + "-w480\"", sizedTag)
        assertTrue(sized.headers["Content-Security-Policy"]!!.contains("sandbox"))

        // Revalidation: 304 without a body.
        val again = browser.get("/g/1/files/car.jpg?w=480") { header(HttpHeaders.IfNoneMatch, sizedTag) }
        assertEquals(HttpStatusCode.NotModified, again.status)
        assertEquals(0, again.readRawBytes().size)
        assertEquals(sizedTag, again.headers[HttpHeaders.ETag])
        assertEquals(HttpStatusCode.NotModified, browser.get("/g/1/files/car.jpg") { header(HttpHeaders.IfNoneMatch, etag) }.status)
        assertEquals(HttpStatusCode.OK, browser.get("/g/1/files/car.jpg?w=480") { header(HttpHeaders.IfNoneMatch, etag) }.status)

        // Versioned links may be kept for good; an old version must be checked again.
        val version = etag.trim('"')
        assertEquals("private, max-age=31536000, immutable", browser.get("/g/1/files/car.jpg?w=160&v=$version").headers[HttpHeaders.CacheControl])
        assertEquals("private, no-cache", browser.get("/g/1/files/car.jpg?w=160&v=0000000000000000").headers[HttpHeaders.CacheControl])

        // Allowlist, downloads, non-images, corrupt images.
        assertEquals(HttpStatusCode.BadRequest, browser.get("/g/1/files/car.jpg?w=500").status)
        assertContentEquals(originalBytes, browser.get("/g/1/files/car.jpg?w=480&download=1").readRawBytes())
        val pdf = browser.get("/g/1/files/r1.pdf?w=480")
        assertEquals(HttpStatusCode.OK, pdf.status)
        assertEquals("application/pdf", pdf.headers[HttpHeaders.ContentType])
        assertTrue(pdf.bodyAsText().startsWith("%PDF"))
        assertEquals(HttpStatusCode.NotFound, browser.get("/g/1/files/..%2Fserver.db?w=160").status)

        // Cached on disk inside the garage folder, one file per size.
        val thumbs = config.g1.thumbsDir.list()!!.sorted()
        assertTrue(thumbs.any { it.endsWith("-480.jpg") } && thumbs.any { it.endsWith("-160.jpg") }, thumbs.toString())

        // Viewer route class, and no access without a session.
        val table = routeClassTable(app!!.routingRoot).filter { it.first.replace(Regex("/\\([^)]*\\)"), "") == "/g/{gid}/files/{name}" }
        assertEquals(listOf(RouteClass.GARAGE_VIEWER), table.flatMap { it.second }.distinct())
        assertEquals("/login", createClient { followRedirects = false }.get("/g/1/files/car.jpg?w=160").headers["Location"])
    }

    @Test
    fun corruptJpegFallsBackToTheOriginal() = testApplication {
        application { garageServer(config) }
        val anon = createClient { followRedirects = false }
        val store = TestStore(config)
        val token = run { anon.get("/"); store.setting("setup_token")!! }
        anon.submitForm("/setup", parameters { append("token", token); append("username", "mike"); append("password", "a-long-password!"); append("password2", "a-long-password!") })
        Ingestor(config, store).ingestFile(File(dir, "b.zip").also { Fixtures.backupZip(it, 43) }, "Test") // car.jpg is 4 bytes
        val browser = createClient { install(io.ktor.client.plugins.cookies.HttpCookies) }
        browser.submitForm("/login", parameters { append("username", "mike"); append("password", "a-long-password!") })
        val r = browser.get("/g/1/files/car.jpg?w=160")
        assertEquals(HttpStatusCode.OK, r.status)
        assertEquals(4, r.readRawBytes().size)
        assertEquals("image/jpeg", r.headers[HttpHeaders.ContentType])
        assertFalse(r.headers[HttpHeaders.ETag]!!.contains("-w"))
    }

    @Test
    fun pagesAskForTheSizeTheyShow() = testApplication {
        application { garageServer(config) }
        val browser = signedIn()
        val version = browser.get("/g/1/files/car.jpg").headers[HttpHeaders.ETag]!!.trim('"')
        val home = browser.get("/g/1/").bodyAsText()
        val card = Regex("<img[^>]*class=\"vcard-img\"[^>]*>").find(home)?.value ?: error(home)
        assertTrue("src=\"/g/1/files/car.jpg?w=480&amp;v=$version\"" in card, card)
        assertTrue("srcset=\"/g/1/files/car.jpg?w=480&amp;v=$version 480w, /g/1/files/car.jpg?w=960&amp;v=$version 960w\"" in card, card)
        assertTrue("sizes=" in card && "width=\"480\"" in card && "height=\"270\"" in card && "decoding=\"async\"" in card, card)
        assertFalse("loading=\"lazy\"" in card, "first cards load right away")

        val vehicle = browser.get("/g/1/vehicles/1").bodyAsText()
        val hero = Regex("<img[^>]*class=\"vhero-photo\"[^>]*>").find(vehicle)?.value ?: error(vehicle)
        assertTrue("fetchpriority=\"high\"" in hero && "w=480" in hero && "height=\"300\"" in hero, hero)

        val service = browser.get("/g/1/vehicles/1?tab=service").bodyAsText()
        val thumb = Regex("<a href=\"([^\"]*p1\\.jpg[^\"]*)\" class=\"thumb\"[^>]*>(<img[^>]*>)").find(service) ?: error(service)
        assertEquals("/g/1/files/p1.jpg?v=$version", thumb.groupValues[1]) // the link opens the original
        val img = thumb.groupValues[2]
        assertTrue("w=160" in img && "320w" in img && "loading=\"lazy\"" in img && "width=\"64\"" in img, img)
        assertFalse(" style=" in home || " style=" in vehicle || " style=" in service)
        assertNotEquals(0, version.length)
    }
}
