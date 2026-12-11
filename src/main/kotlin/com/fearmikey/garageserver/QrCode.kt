package com.fearmikey.garageserver

/**
 * A small QR code encoder (ISO/IEC 18004): byte mode, error correction level M, versions 1 to 10
 * (up to 213 bytes, plenty for an otpauth:// link). Written here instead of adding a library;
 * the structure follows Project Nayuki's reference implementation (MIT). Output is an SVG with
 * presentation attributes only, so it works under the strict CSP (no inline styles).
 */
class QrCode private constructor(val version: Int, val mask: Int, private val modules: Array<BooleanArray>) {
    val size: Int get() = modules.size

    fun isDark(x: Int, y: Int): Boolean = modules[y][x]

    /** An SVG drawing with a 4-module quiet zone; dark modules as one path, light background rect. */
    fun toSvg(label: String, border: Int = 4): String {
        val dim = size + border * 2
        val path = buildString {
            for (y in 0 until size) for (x in 0 until size) if (modules[y][x]) append("M${x + border},${y + border}h1v1h-1z")
        }
        val l = label.replace("&", "&amp;").replace("<", "&lt;").replace("\"", "&quot;")
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" class=\"qr-svg\" viewBox=\"0 0 $dim $dim\" width=\"240\" height=\"240\" " +
            "shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"$l\"><rect width=\"$dim\" height=\"$dim\" fill=\"#ffffff\"/>" +
            "<path d=\"$path\" fill=\"#000000\"/></svg>"
    }

    companion object {
        const val MAX_VERSION = 10
        private const val ECC_FORMAT_BITS_M = 0
        // Level M, index = version (ISO/IEC 18004 table 9).
        private val ECC_CODEWORDS_PER_BLOCK = intArrayOf(-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
        private val NUM_ERROR_CORRECTION_BLOCKS = intArrayOf(-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)

        /** Encodes [text] as UTF-8 bytes; throws when it doesn't fit version 10-M. */
        fun encode(text: String): QrCode {
            val data = text.toByteArray(Charsets.UTF_8)
            val version = (1..MAX_VERSION).firstOrNull { v -> 4 + countBits(v) + data.size * 8 <= numDataCodewords(v) * 8 }
                ?: throw IllegalArgumentException("Text too long for a QR code: ${data.size} bytes")
            val bits = ArrayList<Boolean>()
            fun append(value: Int, len: Int) { for (i in len - 1 downTo 0) bits += (value ushr i) and 1 != 0 }
            append(0b0100, 4)
            append(data.size, countBits(version))
            for (b in data) append(b.toInt() and 0xFF, 8)
            val capacity = numDataCodewords(version) * 8
            append(0, minOf(4, capacity - bits.size))
            append(0, (8 - bits.size % 8) % 8)
            var pad = 0xEC
            while (bits.size < capacity) { append(pad, 8); pad = pad xor 0xEC xor 0x11 }
            val codewords = ByteArray(bits.size / 8)
            for (i in bits.indices) if (bits[i]) codewords[i ushr 3] = (codewords[i ushr 3].toInt() or (1 shl (7 - (i and 7)))).toByte()
            return build(version, addEccAndInterleave(version, codewords))
        }

        private fun countBits(version: Int) = if (version <= 9) 8 else 16

        internal fun numRawDataModules(ver: Int): Int {
            var result = (16 * ver + 128) * ver + 64
            if (ver >= 2) {
                val numAlign = ver / 7 + 2
                result -= (25 * numAlign - 10) * numAlign - 55
                if (ver >= 7) result -= 36
            }
            return result
        }

        internal fun numDataCodewords(ver: Int) = numRawDataModules(ver) / 8 - ECC_CODEWORDS_PER_BLOCK[ver] * NUM_ERROR_CORRECTION_BLOCKS[ver]

        private fun addEccAndInterleave(ver: Int, data: ByteArray): ByteArray {
            val numBlocks = NUM_ERROR_CORRECTION_BLOCKS[ver]
            val blockEccLen = ECC_CODEWORDS_PER_BLOCK[ver]
            val rawCodewords = numRawDataModules(ver) / 8
            val numShortBlocks = numBlocks - rawCodewords % numBlocks
            val shortBlockLen = rawCodewords / numBlocks
            val divisor = rsDivisor(blockEccLen)
            val blocks = ArrayList<ByteArray>()
            var k = 0
            for (i in 0 until numBlocks) {
                val len = shortBlockLen - blockEccLen + if (i < numShortBlocks) 0 else 1
                val dat = data.copyOfRange(k, k + len)
                k += len
                val ecc = rsRemainder(dat, divisor)
                // Short blocks get a placeholder byte so all blocks have the same length; skipped below.
                val padded = if (i < numShortBlocks) dat + 0.toByte() else dat
                blocks += padded + ecc
            }
            val result = ArrayList<Byte>(rawCodewords)
            for (i in blocks[0].indices) for (j in blocks.indices) {
                if (i != shortBlockLen - blockEccLen || j >= numShortBlocks) result += blocks[j][i]
            }
            return result.toByteArray()
        }

        private fun rsDivisor(degree: Int): IntArray {
            val result = IntArray(degree)
            result[degree - 1] = 1
            var root = 1
            for (i in 0 until degree) {
                for (j in 0 until degree) {
                    result[j] = gfMul(result[j], root)
                    if (j + 1 < degree) result[j] = result[j] xor result[j + 1]
                }
                root = gfMul(root, 0x02)
            }
            return result
        }

        private fun rsRemainder(data: ByteArray, divisor: IntArray): ByteArray {
            val result = IntArray(divisor.size)
            for (b in data) {
                val factor = (b.toInt() and 0xFF) xor result[0]
                System.arraycopy(result, 1, result, 0, result.size - 1)
                result[result.size - 1] = 0
                for (i in result.indices) result[i] = result[i] xor gfMul(divisor[i], factor)
            }
            return ByteArray(result.size) { result[it].toByte() }
        }

        private fun gfMul(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) {
                z = (z shl 1) xor ((z ushr 7) * 0x11D)
                z = z xor (((y ushr i) and 1) * x)
            }
            return z
        }

        internal fun alignmentPositions(ver: Int): IntArray {
            if (ver == 1) return IntArray(0)
            val numAlign = ver / 7 + 2
            val size = ver * 4 + 17
            val step = (ver * 8 + numAlign * 3 + 5) / (numAlign * 4 - 4) * 2
            val result = IntArray(numAlign)
            result[0] = 6
            var pos = size - 7
            for (i in numAlign - 1 downTo 1) { result[i] = pos; pos -= step }
            return result
        }

        private fun build(ver: Int, codewords: ByteArray): QrCode {
            val size = ver * 4 + 17
            val m = Array(size) { BooleanArray(size) }
            val fn = Array(size) { BooleanArray(size) }
            fun setFn(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }

            // Timing patterns, finder patterns (with separators), alignment patterns.
            for (i in 0 until size) { setFn(6, i, i % 2 == 0); setFn(i, 6, i % 2 == 0) }
            for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
                for (dy in -4..4) for (dx in -4..4) {
                    val x = cx + dx; val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        val dist = maxOf(Math.abs(dx), Math.abs(dy))
                        setFn(x, y, dist != 2 && dist != 4)
                    }
                }
            }
            val align = alignmentPositions(ver)
            for (i in align.indices) for (j in align.indices) {
                if ((i == 0 && j == 0) || (i == 0 && j == align.size - 1) || (i == align.size - 1 && j == 0)) continue
                for (dy in -2..2) for (dx in -2..2) setFn(align[i] + dx, align[j] + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
            }
            drawFormatBits(m, fn, 0)
            if (ver >= 7) {
                var rem = ver
                repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
                val bits = (ver shl 12) or rem
                for (i in 0 until 18) {
                    val bit = (bits ushr i) and 1 != 0
                    val a = size - 11 + i % 3
                    val b = i / 3
                    setFn(a, b, bit); setFn(b, a, bit)
                }
            }

            // Data in the zigzag order, two columns at a time from the right, skipping the timing column.
            var i = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!fn[y][x] && i < codewords.size * 8) {
                        m[y][x] = ((codewords[i ushr 3].toInt() ushr (7 - (i and 7))) and 1) != 0
                        i++
                    }
                }
                right -= 2
            }

            // Pick the mask with the lowest penalty, as the standard asks.
            var best = 0
            var bestScore = Int.MAX_VALUE
            for (mask in 0 until 8) {
                applyMask(m, fn, mask)
                drawFormatBits(m, fn, mask)
                val score = penalty(m)
                if (score < bestScore) { best = mask; bestScore = score }
                applyMask(m, fn, mask) // XOR again to undo
            }
            applyMask(m, fn, best)
            drawFormatBits(m, fn, best)
            return QrCode(ver, best, m)
        }

        private fun drawFormatBits(m: Array<BooleanArray>, fn: Array<BooleanArray>, mask: Int) {
            val size = m.size
            val data = (ECC_FORMAT_BITS_M shl 3) or mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            fun bit(i: Int) = (bits ushr i) and 1 != 0
            fun set(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }
            for (i in 0..5) set(8, i, bit(i))
            set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
            for (i in 9 until 15) set(14 - i, 8, bit(i))
            for (i in 0 until 8) set(size - 1 - i, 8, bit(i))
            for (i in 8 until 15) set(8, size - 15 + i, bit(i))
            set(8, size - 8, true)
        }

        private fun applyMask(m: Array<BooleanArray>, fn: Array<BooleanArray>, mask: Int) {
            for (y in m.indices) for (x in m.indices) {
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (invert && !fn[y][x]) m[y][x] = !m[y][x]
            }
        }

        private fun penalty(m: Array<BooleanArray>): Int {
            val size = m.size
            var result = 0
            fun addHistory(run: Int, h: IntArray) {
                val r = if (h[0] == 0) run + size else run // the quiet zone counts as light
                System.arraycopy(h, 0, h, 1, h.size - 1)
                h[0] = r
            }
            fun countPatterns(h: IntArray): Int {
                val n = h[1]
                val core = n > 0 && h[2] == n && h[3] == n * 3 && h[4] == n && h[5] == n
                return (if (core && h[0] >= n * 4 && h[6] >= n) 1 else 0) + (if (core && h[6] >= n * 4 && h[0] >= n) 1 else 0)
            }
            fun terminate(color: Boolean, runLen: Int, h: IntArray): Int {
                var run = runLen
                if (color) { addHistory(run, h); run = 0 }
                addHistory(run + size, h)
                return countPatterns(h)
            }
            for (pass in 0..1) {
                for (a in 0 until size) {
                    var color = false
                    var run = 0
                    val h = IntArray(7)
                    for (b in 0 until size) {
                        val dark = if (pass == 0) m[a][b] else m[b][a]
                        if (dark == color) {
                            run++
                            if (run == 5) result += 3 else if (run > 5) result++
                        } else {
                            addHistory(run, h)
                            if (!color) result += countPatterns(h) * 40
                            color = dark
                            run = 1
                        }
                    }
                    result += terminate(color, run, h) * 40
                }
            }
            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = m[y][x]
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) result += 3
            }
            val dark = m.sumOf { row -> row.count { it } }
            val total = size * size
            val k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            result += k * 10
            return result
        }
    }
}
