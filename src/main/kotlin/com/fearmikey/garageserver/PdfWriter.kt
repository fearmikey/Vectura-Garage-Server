package com.fearmikey.garageserver

import java.io.ByteArrayOutputStream
import java.text.Normalizer
import java.util.Locale

/**
 * A small PDF 1.4 writer for the service report (no dependencies): pages of text in the standard
 * Helvetica and Helvetica-Bold fonts (WinAnsiEncoding), filled rectangles and lines.
 *
 * Coordinates are in points with the origin at the top left and y growing down, like the Android
 * Canvas the app draws its report on (android.graphics.pdf.PdfDocument); the writer flips them.
 * Text is encoded to WinAnsi: characters it can't show are first stripped of accents
 * (ő -> o) and otherwise replaced with "?". Content streams are uncompressed. Photos are embedded
 * as baseline RGB JPEGs (DCTDecode), so a JPEG goes in as it is, without decoding.
 */
class PdfWriter(val pageWidth: Float = 612f, val pageHeight: Float = 792f) {
    /** An RGB color, 0..255 per channel. */
    data class Rgb(val r: Int, val g: Int, val b: Int) {
        internal fun ops(): String = "%s %s %s".format(Locale.US, n(r / 255f), n(g / 255f), n(b / 255f))
    }

    /** An RGB baseline JPEG to place on pages (see [Jpeg.fromImageBytes]). */
    class Jpeg(val bytes: ByteArray, val width: Int, val height: Int)

    inner class Page internal constructor() {
        internal val content = ByteArrayOutputStream()
        internal val images = LinkedHashMap<Jpeg, String>()

        private fun op(s: String) = content.write(s.toByteArray(Charsets.ISO_8859_1))

        /** Draws [text] with its baseline at ([x], [y]); [align] is "left", "right" (x = right edge) or "center". */
        fun text(text: String, x: Float, y: Float, size: Float, bold: Boolean = false, color: Rgb = BLACK, align: String = "left") {
            if (text.isEmpty()) return
            val w = width(text, size, bold)
            val left = when (align) {
                "right" -> x - w
                "center" -> x - w / 2
                else -> x
            }
            op("BT /${if (bold) "F2" else "F1"} ${n(size)} Tf ${color.ops()} rg ${n(left)} ${n(pageHeight - y)} Td (")
            content.write(escape(encode(text)))
            op(") Tj ET\n")
        }

        /** A filled rectangle with its top-left corner at ([x], [y]). */
        fun fillRect(x: Float, y: Float, w: Float, h: Float, color: Rgb) =
            op("${color.ops()} rg ${n(x)} ${n(pageHeight - y - h)} ${n(w)} ${n(h)} re f\n")

        /** A rectangle outline. */
        fun strokeRect(x: Float, y: Float, w: Float, h: Float, color: Rgb, lineWidth: Float = 1f) =
            op("${color.ops()} RG ${n(lineWidth)} w ${n(x)} ${n(pageHeight - y - h)} ${n(w)} ${n(h)} re S\n")

        fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Rgb, lineWidth: Float = 1f) =
            op("${color.ops()} RG ${n(lineWidth)} w ${n(x1)} ${n(pageHeight - y1)} m ${n(x2)} ${n(pageHeight - y2)} l S\n")

        /** [img] drawn into the box with its top-left corner at ([x], [y]), scaled to [w] x [h]. */
        fun image(img: Jpeg, x: Float, y: Float, w: Float, h: Float) {
            val name = images.getOrPut(img) { "Im${images.size}" }
            op("q ${n(w)} 0 0 ${n(h)} ${n(x)} ${n(pageHeight - y - h)} cm /$name Do Q\n")
        }
    }

    private val pages = ArrayList<Page>()
    val pageCount: Int get() = pages.size

    fun newPage(): Page = Page().also { pages += it }

    fun page(index: Int): Page = pages[index]

    /** The finished file. [title] goes into the document info. */
    fun toByteArray(title: String = ""): ByteArray {
        val out = ByteArrayOutputStream()
        val offsets = ArrayList<Int>()
        fun raw(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun obj(body: () -> Unit) {
            offsets += out.size()
            raw("${offsets.size} 0 obj\n")
            body()
            raw("\nendobj\n")
        }
        raw("%PDF-1.4\n")
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))
        val pageList = if (pages.isEmpty()) listOf(Page()) else pages
        // 1 catalog, 2 pages, 3-4 fonts, 5 info, then a page object and its content stream per page,
        // then the images (each JPEG once, however many pages show it).
        val firstPage = 6
        val allImages = pageList.flatMap { it.images.keys }.distinct()
        val imageObj = allImages.withIndex().associate { (i, img) -> img to firstPage + pageList.size * 2 + i }
        obj { raw("<< /Type /Catalog /Pages 2 0 R >>") }
        obj { raw("<< /Type /Pages /Kids [${pageList.indices.joinToString(" ") { "${firstPage + it * 2} 0 R" }}] /Count ${pageList.size} >>") }
        // The widths are the ones text is measured with, so a viewer that substitutes another font
        // for Helvetica (it isn't embedded) still spaces the glyphs like the layout expects.
        obj { raw("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding /FirstChar 32 /LastChar 255 /Widths [${widths(false)}] >>") }
        obj { raw("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding /FirstChar 32 /LastChar 255 /Widths [${widths(true)}] >>") }
        obj { raw("<< /Title ${infoString(title)} /Producer (Vectura Garage Server) >>") }
        pageList.forEachIndexed { i, p ->
            obj {
                raw("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${n(pageWidth)} ${n(pageHeight)}] ")
                val xobjects = if (p.images.isEmpty()) "" else " /XObject << ${p.images.entries.joinToString(" ") { (img, name) -> "/$name ${imageObj.getValue(img)} 0 R" }} >>"
                raw("/Resources << /Font << /F1 3 0 R /F2 4 0 R >>$xobjects >> /Contents ${firstPage + i * 2 + 1} 0 R >>")
            }
            obj {
                val bytes = p.content.toByteArray()
                raw("<< /Length ${bytes.size} >>\nstream\n")
                out.write(bytes)
                raw("\nendstream")
            }
        }
        for (img in allImages) obj {
            raw("<< /Type /XObject /Subtype /Image /Width ${img.width} /Height ${img.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${img.bytes.size} >>\nstream\n")
            out.write(img.bytes)
            raw("\nendstream")
        }
        val xref = out.size()
        raw("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { raw("%010d 00000 n \n".format(it)) }
        raw("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R /Info 5 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return out.toByteArray()
    }

    companion object {
        val BLACK = Rgb(0, 0, 0)

        private fun n(v: Float): String {
            val s = "%.2f".format(Locale.US, v)
            return s.trimEnd('0').trimEnd('.').ifEmpty { "0" }.let { if (it == "-0") "0" else it }
        }

        /** Windows-1252 code points above 0x7F that aren't Latin-1 (0x80..0x9F). */
        private val CP1252 = mapOf(
            '€' to 0x80, '‚' to 0x82, 'ƒ' to 0x83, '„' to 0x84, '…' to 0x85, '†' to 0x86, '‡' to 0x87, 'ˆ' to 0x88,
            '‰' to 0x89, 'Š' to 0x8A, '‹' to 0x8B, 'Œ' to 0x8C, 'Ž' to 0x8E, '‘' to 0x91, '’' to 0x92, '“' to 0x93,
            '”' to 0x94, '•' to 0x95, '–' to 0x96, '—' to 0x97, '˜' to 0x98, '™' to 0x99, 'š' to 0x9A, '›' to 0x9B,
            'œ' to 0x9C, 'ž' to 0x9E, 'Ÿ' to 0x9F,
        )

        private fun code(c: Char): Int? = when {
            c == '\t' || c == '\n' || c == '\r' -> 0x20
            c.code in 0x20..0x7E -> c.code
            c.code in 0xA0..0xFF -> c.code
            else -> CP1252[c]
        }

        /** True when every character of [s] has a WinAnsi code. */
        fun encodable(s: String): Boolean = s.all { code(it) != null }

        /** [s] in WinAnsiEncoding; other characters lose their accents or become "?". */
        fun encode(s: String): ByteArray {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                val c = if (cp <= 0xFFFF) cp.toChar() else null
                val direct = c?.let(::code)
                if (direct != null) {
                    out.write(direct)
                    continue
                }
                if (c != null && c.code < 0x20) continue
                // Strip accents (NFD, drop combining marks) for letters outside WinAnsi, e.g. ő ł ș.
                val base = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFD).filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                val mapped = base.map(::code)
                if (base.isNotEmpty() && mapped.all { it != null }) mapped.forEach { out.write(it!!) } else out.write('?'.code)
            }
            return out.toByteArray()
        }

        /**
         * A document info string: printable ASCII as a literal string, anything else as UTF-16BE hex
         * (info strings use PDFDocEncoding, not the fonts' WinAnsi, so em dashes would come out wrong).
         */
        fun infoString(s: String): String =
            if (s.all { it.code in 0x20..0x7E }) "(" + String(escape(s.toByteArray(Charsets.ISO_8859_1)), Charsets.ISO_8859_1) + ")"
            else "<FEFF" + s.toByteArray(Charsets.UTF_16BE).joinToString("") { "%02X".format(it.toInt() and 0xFF) } + ">"

        /** Escapes the PDF string delimiters ( ) and the backslash in encoded text. */
        fun escape(bytes: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(bytes.size + 8)
            for (b in bytes) {
                if (b == '('.code.toByte() || b == ')'.code.toByte() || b == '\\'.code.toByte()) out.write('\\'.code)
                out.write(b.toInt())
            }
            return out.toByteArray()
        }

        // Advance widths (1/1000 em) of the standard 14 fonts for ASCII 32..126 (Adobe AFM files).
        private val HELVETICA = intArrayOf(
            278, 278, 355, 556, 556, 889, 667, 191, 333, 333, 389, 584, 278, 333, 278, 278,
            556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 278, 278, 584, 584, 584, 556,
            1015, 667, 667, 722, 722, 667, 611, 778, 722, 278, 500, 667, 556, 833, 722, 778,
            667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 278, 278, 278, 469, 556,
            333, 556, 556, 500, 556, 556, 278, 556, 556, 222, 222, 500, 222, 833, 556, 556,
            556, 556, 333, 500, 278, 556, 500, 722, 500, 500, 500, 334, 260, 334, 584,
        )
        private val HELVETICA_BOLD = intArrayOf(
            278, 333, 474, 556, 556, 889, 722, 238, 333, 333, 389, 584, 278, 333, 278, 278,
            556, 556, 556, 556, 556, 556, 556, 556, 556, 556, 333, 333, 584, 584, 584, 611,
            975, 722, 722, 722, 722, 667, 611, 778, 722, 278, 556, 722, 611, 833, 722, 778,
            667, 778, 722, 667, 611, 722, 667, 944, 667, 667, 611, 333, 278, 333, 584, 556,
            333, 556, 611, 556, 611, 556, 333, 611, 611, 278, 278, 556, 278, 889, 611, 611,
            611, 611, 389, 556, 333, 611, 556, 778, 556, 556, 500, 389, 280, 389, 584,
        )

        /** Advance width (1/1000 em) of WinAnsi code [c]; outside ASCII the common glyphs, else an average. */
        private fun glyphWidth(c: Int, bold: Boolean): Int = when {
            c in 32..126 -> (if (bold) HELVETICA_BOLD else HELVETICA)[c - 32]
            c == 0x95 -> 350
            c == 0xB7 || c == 0xA0 -> 278
            c == 0x97 || c == 0x85 || c == 0x89 -> 1000
            c == 0x91 || c == 0x92 -> if (bold) 278 else 222
            c == 0x93 || c == 0x94 -> if (bold) 500 else 333
            c in 0xC0..0xDE -> 722
            else -> 556
        }

        private fun widths(bold: Boolean): String = (32..255).joinToString(" ") { glyphWidth(it, bold).toString() }

        /** Width of [text] in points at [size], from the font metrics. */
        fun width(text: String, size: Float, bold: Boolean = false): Float =
            encode(text).sumOf { glyphWidth(it.toInt() and 0xFF, bold) } * size / 1000f

        /** [text] cut with "…" to fit [maxWidth], like the app's TextUtils.ellipsize. */
        fun fit(text: String, maxWidth: Float, size: Float, bold: Boolean = false): String {
            if (width(text, size, bold) <= maxWidth) return text
            var end = text.length
            while (end > 0 && width(text.substring(0, end).trimEnd() + "…", size, bold) > maxWidth) end--
            return if (end == 0) "" else text.substring(0, end).trimEnd() + "…"
        }

        /** [text] broken into lines no wider than [maxWidth] (at spaces; long words are cut), keeping its own line breaks. */
        fun wrap(text: String, maxWidth: Float, size: Float, bold: Boolean = false): List<String> {
            val lines = ArrayList<String>()
            for (para in text.replace("\r\n", "\n").split('\n')) {
                var line = ""
                for (word0 in para.split(' ')) {
                    var word = word0
                    while (width(word, size, bold) > maxWidth && word.length > 1) {
                        if (line.isNotEmpty()) { lines += line; line = "" }
                        var cut = word.length - 1
                        while (cut > 1 && width(word.substring(0, cut), size, bold) > maxWidth) cut--
                        lines += word.substring(0, cut)
                        word = word.substring(cut)
                    }
                    val candidate = if (line.isEmpty()) word else "$line $word"
                    if (width(candidate, size, bold) <= maxWidth) line = candidate else { lines += line; line = word }
                }
                lines += line
            }
            return lines
        }
    }
}
