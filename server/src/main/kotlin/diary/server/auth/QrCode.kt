package diary.server.auth

/**
 * A QR Code (ISO/IEC 18004) of bytes, for `diary totp` to show the `otpauth://` URI on a terminal:
 * byte mode, error correction level M, versions 1 to 10 (up to 213 bytes, enough for the URI). The
 * mask with the lowest penalty (the standard's four rules) is chosen. Checked against ZXing's decoder
 * in the tests.
 */
class QrCode private constructor(val size: Int, private val modules: Array<BooleanArray>) {
    /** Whether the module at column [x], row [y] is dark. */
    fun dark(x: Int, y: Int): Boolean = modules[y][x]

    /**
     * The code for a terminal: two rows per line with half blocks, colours set explicitly (light
     * modules white, dark ones black) so it reads on dark and light themes alike, in a quiet zone of
     * four modules.
     */
    fun toTerminal(): String {
        val q = 4
        fun at(x: Int, y: Int) = x in 0 until size && y in 0 until size && dark(x, y)
        val sb = StringBuilder()
        var y = -q
        while (y < size + q) {
            for (x in -q until size + q) {
                val top = if (at(x, y)) 0 else 15
                val bottom = if (at(x, y + 1)) 0 else 15
                sb.append("\u001b[38;5;${top}m\u001b[48;5;${bottom}m▀")
            }
            sb.append("\u001b[0m\n")
            y += 2
        }
        return sb.toString()
    }

    companion object {
        private const val MAX_VERSION = 10

        // Level M, versions 1..10 (index 0 unused): error correction codewords per block, and blocks.
        private val ECC_PER_BLOCK = intArrayOf(-1, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
        private val BLOCKS = intArrayOf(-1, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
        private const val FORMAT_LEVEL_M = 0

        fun encode(data: ByteArray): QrCode {
            val version = (1..MAX_VERSION).firstOrNull { v -> 4 + countBits(v) + data.size * 8 <= dataCodewords(v) * 8 }
                ?: throw IllegalArgumentException("too long for a QR code of version $MAX_VERSION (${data.size} bytes)")
            val codewords = addEcc(version, pad(version, data))
            var best: QrCode? = null
            var bestPenalty = Int.MAX_VALUE
            for (mask in 0 until 8) {
                val q = build(version, codewords, mask)
                val p = penalty(q.modules)
                if (p < bestPenalty) { best = q; bestPenalty = p }
            }
            return best!!
        }

        private fun countBits(version: Int) = if (version <= 9) 8 else 16

        private fun rawModules(v: Int): Int {
            var r = (16 * v + 128) * v + 64
            if (v >= 2) {
                val n = v / 7 + 2
                r -= (25 * n - 10) * n - 55
                if (v >= 7) r -= 36
            }
            return r
        }

        private fun dataCodewords(v: Int) = rawModules(v) / 8 - ECC_PER_BLOCK[v] * BLOCKS[v]

        /** Mode, count, the bytes, the terminator, padding to bytes, then the pad codewords. */
        private fun pad(version: Int, data: ByteArray): IntArray {
            val bits = ArrayList<Boolean>()
            fun put(value: Int, n: Int) { for (i in n - 1 downTo 0) bits += (value ushr i) and 1 == 1 }
            put(0b0100, 4)
            put(data.size, countBits(version))
            for (b in data) put(b.toInt() and 0xFF, 8)
            val capacity = dataCodewords(version) * 8
            repeat(minOf(4, capacity - bits.size)) { bits += false }
            while (bits.size % 8 != 0) bits += false
            var padByte = 0xEC
            while (bits.size < capacity) { put(padByte, 8); padByte = padByte xor 0xEC xor 0x11 }
            return IntArray(bits.size / 8) { i -> (0 until 8).fold(0) { acc, k -> (acc shl 1) or if (bits[i * 8 + k]) 1 else 0 } }
        }

        // --- Reed-Solomon over GF(256), polynomial 0x11D ---

        private fun mul(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) {
                z = (z shl 1) xor ((z ushr 7) * 0x11D)
                z = z xor (((y ushr i) and 1) * x)
            }
            return z
        }

        private fun divisor(degree: Int): IntArray {
            val r = IntArray(degree)
            r[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (j in r.indices) {
                    r[j] = mul(r[j], root)
                    if (j + 1 < r.size) r[j] = r[j] xor r[j + 1]
                }
                root = mul(root, 0x02)
            }
            return r
        }

        private fun remainder(data: IntArray, div: IntArray): IntArray {
            val r = IntArray(div.size)
            for (b in data) {
                val factor = b xor r[0]
                System.arraycopy(r, 1, r, 0, r.size - 1)
                r[r.size - 1] = 0
                for (i in r.indices) r[i] = r[i] xor mul(div[i], factor)
            }
            return r
        }

        /** Splits into blocks, adds each block's error correction, and interleaves them. */
        private fun addEcc(v: Int, data: IntArray): IntArray {
            val blocks = BLOCKS[v]
            val eccLen = ECC_PER_BLOCK[v]
            val raw = rawModules(v) / 8
            val shortBlocks = blocks - raw % blocks
            val shortLen = raw / blocks
            val div = divisor(eccLen)
            val all = ArrayList<IntArray>()
            var k = 0
            for (i in 0 until blocks) {
                val len = shortLen - eccLen + if (i < shortBlocks) 0 else 1
                val dat = data.copyOfRange(k, k + len)
                k += len
                val ecc = remainder(dat, div)
                // Short blocks get a placeholder so that every block has the same length.
                all += (if (i < shortBlocks) dat + 0 else dat) + ecc
            }
            val out = ArrayList<Int>(raw)
            for (i in all[0].indices) for (j in all.indices) {
                if (i != shortLen - eccLen || j >= shortBlocks) out += all[j][i]
            }
            return out.toIntArray()
        }

        // --- the matrix ---

        private fun alignmentPositions(v: Int): IntArray {
            if (v == 1) return IntArray(0)
            val n = v / 7 + 2
            val step = (v * 4 + n * 2 + 1) / (n * 2 - 2) * 2
            val size = v * 4 + 17
            val r = IntArray(n)
            r[0] = 6
            var pos = size - 7
            for (i in n - 1 downTo 1) { r[i] = pos; pos -= step }
            return r
        }

        private fun build(v: Int, codewords: IntArray, mask: Int): QrCode {
            val size = v * 4 + 17
            val m = Array(size) { BooleanArray(size) }
            val fn = Array(size) { BooleanArray(size) }
            fun set(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; fn[y][x] = true }

            for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
            for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
                for (dy in -4..4) for (dx in -4..4) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        val d = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        set(x, y, d != 2 && d != 4)
                    }
                }
            }
            val align = alignmentPositions(v)
            for (i in align.indices) for (j in align.indices) {
                if ((i == 0 && j == 0) || (i == 0 && j == align.size - 1) || (i == align.size - 1 && j == 0)) continue
                for (dy in -2..2) for (dx in -2..2) set(align[i] + dx, align[j] + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
            }
            drawFormat(size, mask, ::set)
            if (v >= 7) {
                var rem = v
                repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
                val bits = (v shl 12) or rem
                for (i in 0 until 18) {
                    val bit = (bits ushr i) and 1 == 1
                    val a = size - 11 + i % 3
                    val b = i / 3
                    set(a, b, bit)
                    set(b, a, bit)
                }
            }

            // The codewords, in two-column zigzags from the bottom right, skipping the timing column.
            var bit = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (vert in 0 until size) for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!fn[y][x] && bit < codewords.size * 8) {
                        m[y][x] = (codewords[bit ushr 3] ushr (7 - (bit and 7))) and 1 == 1
                        bit++
                    }
                }
                right -= 2
            }

            for (y in 0 until size) for (x in 0 until size) {
                if (fn[y][x]) continue
                val flip = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                if (flip) m[y][x] = !m[y][x]
            }
            return QrCode(size, m)
        }

        private fun drawFormat(size: Int, mask: Int, set: (Int, Int, Boolean) -> Unit) {
            val data = (FORMAT_LEVEL_M shl 3) or mask
            var rem = data
            repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
            val bits = ((data shl 10) or rem) xor 0x5412
            fun b(i: Int) = (bits ushr i) and 1 == 1
            for (i in 0..5) set(8, i, b(i))
            set(8, 7, b(6))
            set(8, 8, b(7))
            set(7, 8, b(8))
            for (i in 9 until 15) set(14 - i, 8, b(i))
            for (i in 0 until 8) set(size - 1 - i, 8, b(i))
            for (i in 8 until 15) set(8, size - 15 + i, b(i))
            set(8, size - 8, true)
        }

        /** The standard's penalty: runs, 2x2 blocks, finder-like patterns, and the dark/light balance. */
        private fun penalty(m: Array<BooleanArray>): Int {
            val size = m.size
            var p = 0
            fun lines(): List<List<Boolean>> = (0 until size).map { y -> m[y].toList() } + (0 until size).map { x -> (0 until size).map { y -> m[y][x] } }
            for (line in lines()) {
                var run = 1
                for (i in 1 until size) {
                    if (line[i] == line[i - 1]) {
                        run++
                        if (run == 5) p += 3 else if (run > 5) p++
                    } else {
                        run = 1
                    }
                }
                // 1:1:3:1:1 with four light modules on one side.
                val pattern = listOf(true, false, true, true, true, false, true)
                for (i in 0..size - 7) {
                    if ((0 until 7).all { line[i + it] == pattern[it] }) {
                        val before = (1..4).all { i - it < 0 || !line[i - it] }
                        val after = (1..4).all { i + 6 + it >= size || !line[i + 6 + it] }
                        if (before || after) p += 40
                    }
                }
            }
            for (y in 0 until size - 1) for (x in 0 until size - 1) {
                val c = m[y][x]
                if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) p += 3
            }
            val dark = m.sumOf { row -> row.count { it } }
            val total = size * size
            val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
            p += maxOf(0, k) * 10
            return p
        }
    }
}
