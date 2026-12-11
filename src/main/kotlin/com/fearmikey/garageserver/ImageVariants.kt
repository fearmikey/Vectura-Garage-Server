package com.fearmikey.garageserver

import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.ImageInputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Smaller copies of the phone photos in a backup, for cards and thumbnails (`/files/<name>?w=480`).
 *
 * Pure functions on top of javax.imageio and java.awt (no dependencies, runs headless): read the
 * EXIF orientation, decode with subsampling so a 4000 px photo never needs full-size memory for a
 * small copy, scale down in halving steps with a bicubic last step, turn the result upright, and
 * encode it again without any metadata (no EXIF, so no GPS position or camera details).
 * JPEG and PNG are resized; GIF (may be animated), WebP (no reader in the JRE) and PDF are never touched.
 */
object ImageVariants {
    init {
        // No display on a server (the start script passes -Djava.awt.headless=true too).
        if (System.getProperty("java.awt.headless") == null) System.setProperty("java.awt.headless", "true")
        // Work in memory: ImageIO would otherwise buffer streams in temp files.
        ImageIO.setUseCache(false)
    }

    /** The only widths pages ask for; anything else is refused so the cache can't be filled with sizes. */
    val WIDTHS = listOf(160, 320, 480, 960, 1600)

    /** Extensions that get resized copies. */
    val RESIZABLE = setOf("jpg", "jpeg", "png")

    const val JPEG_QUALITY = 0.82f

    /** Sources larger than this (pixels) are left alone: the original is served instead. */
    const val MAX_SOURCE_PIXELS = 200_000_000L

    /** Decode at most about this many pixels: bigger sources are subsampled while reading. */
    private const val DECODE_BUDGET_PIXELS = 16_000_000L

    /** `?w=` as given: null when absent, -1 when present but not an allowed width. */
    fun parseWidth(raw: String?): Int? {
        if (raw == null) return null
        val w = raw.toIntOrNull() ?: return -1
        return if (w in WIDTHS) w else -1
    }

    /** The width and height the photo is shown at once [orientation] (EXIF 1..8) is applied. */
    fun displayedSize(width: Int, height: Int, orientation: Int): Pair<Int, Int> =
        if (orientation in 5..8) height to width else width to height

    /** The size of a copy at most [maxWidth] wide (never larger than the photo), keeping its proportions. */
    fun targetSize(displayW: Int, displayH: Int, maxWidth: Int): Pair<Int, Int> {
        require(displayW > 0 && displayH > 0 && maxWidth > 0)
        if (displayW <= maxWidth) return displayW to displayH
        val h = max(1, (displayH.toDouble() * maxWidth / displayW).roundToInt())
        return maxWidth to h
    }

    /** Read-time subsampling: keeps at least twice the target width for the smooth steps after it, and bounds memory. */
    fun subsampling(srcW: Int, srcH: Int, decodeTargetW: Int): Int {
        val forQuality = max(1, srcW / (decodeTargetW * 2))
        val forMemory = max(1, ceil(sqrt(srcW.toDouble() * srcH / DECODE_BUDGET_PIXELS)).toInt())
        return max(forQuality, forMemory)
    }

    /**
     * The EXIF Orientation tag (0x0112) of a JPEG, 1 when there is none or it can't be read.
     * Walks the JPEG markers to APP1 "Exif", then IFD0 of the TIFF structure (either byte order).
     */
    fun exifOrientation(bytes: ByteArray): Int {
        fun u8(i: Int) = bytes[i].toInt() and 0xFF
        fun u16be(i: Int) = (u8(i) shl 8) or u8(i + 1)
        if (bytes.size < 4 || u8(0) != 0xFF || u8(1) != 0xD8) return 1
        var p = 2
        while (p + 4 <= bytes.size) {
            if (u8(p) != 0xFF) return 1
            val marker = u8(p + 1)
            if (marker == 0xFF) { p++; continue } // fill byte
            if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) { p += 2; continue }
            if (marker == 0xDA || marker == 0xD9) return 1 // image data starts: no EXIF before it
            val len = u16be(p + 2)
            if (len < 2) return 1
            val start = p + 4
            val end = minOf(bytes.size, p + 2 + len)
            if (marker == 0xE1 && end - start >= 14 && String(bytes, start, 6, Charsets.ISO_8859_1) == "Exif\u0000\u0000") {
                return tiffOrientation(bytes, start + 6, end)
            }
            p += 2 + len
        }
        return 1
    }

    private fun tiffOrientation(b: ByteArray, tiff: Int, end: Int): Int {
        fun u8(i: Int) = b[i].toInt() and 0xFF
        if (tiff + 8 > end) return 1
        val little = when {
            u8(tiff) == 0x49 && u8(tiff + 1) == 0x49 -> true
            u8(tiff) == 0x4D && u8(tiff + 1) == 0x4D -> false
            else -> return 1
        }
        fun u16(i: Int) = if (little) u8(i) or (u8(i + 1) shl 8) else (u8(i) shl 8) or u8(i + 1)
        fun u32(i: Int): Long = if (little) {
            (u16(i).toLong()) or (u16(i + 2).toLong() shl 16)
        } else {
            (u16(i).toLong() shl 16) or u16(i + 2).toLong()
        }
        if (u16(tiff + 2) != 42) return 1
        val ifd = u32(tiff + 4)
        if (ifd < 8 || tiff + ifd + 2 > end) return 1
        val ifdAt = (tiff + ifd).toInt()
        val count = u16(ifdAt)
        for (k in 0 until count) {
            val e = ifdAt + 2 + 12 * k
            if (e + 12 > end) return 1
            if (u16(e) == 0x0112) {
                val type = u16(e + 2)
                val v = if (type == 3) u16(e + 8) else if (type == 4) u32(e + 8).toInt() else return 1
                return if (v in 1..8) v else 1
            }
        }
        return 1
    }

    /** [img] turned upright for EXIF [orientation] (exact pixel moves, no resampling). */
    fun applyOrientation(img: BufferedImage, orientation: Int): BufferedImage {
        if (orientation !in 2..8) return img
        val w = img.width
        val h = img.height
        val src = img.getRGB(0, 0, w, h, null, 0, w)
        val (ow, oh) = displayedSize(w, h, orientation)
        val dst = IntArray(ow * oh)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val (nx, ny) = when (orientation) {
                    2 -> (w - 1 - x) to y
                    3 -> (w - 1 - x) to (h - 1 - y)
                    4 -> x to (h - 1 - y)
                    5 -> y to x
                    6 -> (h - 1 - y) to x
                    7 -> (h - 1 - y) to (w - 1 - x)
                    else -> y to (w - 1 - x) // 8
                }
                dst[ny * ow + nx] = src[row + x]
            }
        }
        val out = BufferedImage(ow, oh, if (img.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB)
        out.setRGB(0, 0, ow, oh, dst, 0, ow)
        return out
    }

    /** Scales [img] down to [tw] x [th]: bilinear halving while more than twice too big, then one bicubic step. */
    fun scaleDown(img: BufferedImage, tw: Int, th: Int): BufferedImage {
        val type = if (img.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        var cur = toType(img, type)
        while (cur.width / 2 >= tw * 2 && cur.height / 2 >= th * 2) {
            cur = draw(cur, cur.width / 2, cur.height / 2, type, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        }
        return if (cur.width == tw && cur.height == th) cur else draw(cur, tw, th, type, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
    }

    private fun toType(img: BufferedImage, type: Int): BufferedImage =
        if (img.type == type) img else draw(img, img.width, img.height, type, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)

    private fun draw(src: BufferedImage, w: Int, h: Int, type: Int, interpolation: Any): BufferedImage {
        val out = BufferedImage(w, h, type)
        val g = out.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_ALPHA_INTERPOLATION, RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY)
            g.drawImage(src, 0, 0, w, h, null)
        } finally {
            g.dispose()
        }
        return out
    }

    /** A finished copy: its bytes, format ("jpg" or "png") and size. */
    class Variant(val bytes: ByteArray, val format: String, val width: Int, val height: Int)

    /**
     * A copy of [file] at most [maxWidth] wide, or null when it can't or shouldn't be made
     * (not JPEG/PNG, unreadable or corrupt, CMYK JPEG, absurdly large). The caller then serves the original.
     */
    fun render(file: File, maxWidth: Int): Variant? = runCatching { renderOrThrow(file, maxWidth) }.getOrNull()

    private fun renderOrThrow(file: File, maxWidth: Int): Variant? {
        val ext = file.name.substringAfterLast('.', "").lowercase()
        if (ext !in RESIZABLE) return null
        val head = file.inputStream().use { it.readNBytes(256 * 1024) }
        val orientation = if (ext == "png") 1 else exifOrientation(head)
        val decoded = ImageIO.createImageInputStream(file).use { iis -> decode(iis ?: return null, maxWidth, orientation) } ?: return null
        val (img, srcW, srcH) = decoded
        val (dw, dh) = displayedSize(srcW, srcH, orientation)
        val (tw, th) = targetSize(dw, dh, maxWidth)
        // Scale in the stored orientation (cheaper on the smaller image afterwards), then turn upright.
        val (sw, sh) = if (orientation in 5..8) th to tw else tw to th
        val upright = applyOrientation(scaleDown(img, sw, sh), orientation)
        val alpha = upright.colorModel.hasAlpha() && hasTransparency(upright)
        val bytes = if (alpha) encodePng(upright) else encodeJpeg(if (upright.colorModel.hasAlpha()) toType(upright, BufferedImage.TYPE_INT_RGB) else upright)
        return Variant(bytes, if (alpha) "png" else "jpg", upright.width, upright.height)
    }

    private data class Decoded(val img: BufferedImage, val width: Int, val height: Int)

    private fun decode(iis: ImageInputStream, maxWidth: Int, orientation: Int): Decoded? {
        val readers = ImageIO.getImageReaders(iis)
        if (!readers.hasNext()) return null
        val reader = readers.next()
        try {
            reader.setInput(iis, true, true) // ignore metadata: it is never copied
            val w = reader.getWidth(0)
            val h = reader.getHeight(0)
            if (w <= 0 || h <= 0 || w.toLong() * h > MAX_SOURCE_PIXELS) return null
            val (dw, dh) = displayedSize(w, h, orientation)
            val (tw, _) = targetSize(dw, dh, maxWidth)
            // The stored width that becomes the shown width tw.
            val storedTarget = if (orientation in 5..8) max(1, (tw.toDouble() * h / dw).roundToInt()) else tw
            val param = reader.defaultReadParam
            val factor = subsampling(w, h, storedTarget)
            if (factor > 1) param.setSourceSubsampling(factor, factor, 0, 0)
            val img = reader.read(0, param) ?: return null
            return Decoded(img, w, h)
        } finally {
            reader.dispose()
        }
    }

    private fun hasTransparency(img: BufferedImage): Boolean {
        val row = IntArray(img.width)
        for (y in 0 until img.height) {
            img.getRGB(0, y, img.width, 1, row, 0, img.width)
            if (row.any { (it ushr 24) != 0xFF }) return true
        }
        return false
    }

    /** Baseline JPEG at [JPEG_QUALITY]; ImageIO writes only a JFIF header, no EXIF/XMP/ICC. */
    fun encodeJpeg(img: BufferedImage, quality: Float = JPEG_QUALITY): ByteArray {
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        val out = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(out).use { ios ->
                writer.output = ios
                val p = writer.defaultWriteParam
                p.compressionMode = ImageWriteParam.MODE_EXPLICIT
                p.compressionQuality = quality
                writer.write(null, IIOImage(img, null, null), p)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }

    fun encodePng(img: BufferedImage): ByteArray = ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
}
