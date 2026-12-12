package diary.lib.zip

/** Corrupt or unsupported compressed data, or a limit exceeded while decompressing. */
class ZipException(message: String) : Exception(message)

/** Where compressed bytes come from: up to [len] bytes into [buf], or -1 at the end. */
fun interface ByteInput {
    fun read(buf: ByteArray, off: Int, len: Int): Int
}

/** Where decompressed bytes go. */
fun interface ByteOutput {
    fun write(buf: ByteArray, off: Int, len: Int)
}

/**
 * A DEFLATE decoder (RFC 1951; PLAN.md 2.2: needed for the ZIP import). Streams: input is read in
 * pieces and output is handed out in pieces, with the 32 KiB window kept for back-references.
 * Decoding stops with [ZipException] when the output would exceed [maxOutput] (ZIP bombs).
 */
class Inflater(private val input: ByteInput, private val maxOutput: Long) {
    private val inBuf = ByteArray(16 * 1024)
    private var inPos = 0
    private var inEnd = 0
    private var bitBuf = 0L
    private var bitCount = 0

    private val window = ByteArray(WINDOW)
    private var wPos = 0 // next write position in the window (also the flush point)
    private var flushed = 0
    private var total = 0L

    private fun nextByte(): Int {
        if (inPos == inEnd) {
            inEnd = input.read(inBuf, 0, inBuf.size)
            inPos = 0
            if (inEnd <= 0) { inEnd = 0; throw ZipException("compressed data ends early") }
        }
        return inBuf[inPos++].toInt() and 0xFF
    }

    private fun need(n: Int) {
        while (bitCount < n) {
            bitBuf = bitBuf or (nextByte().toLong() shl bitCount)
            bitCount += 8
        }
    }

    private fun bits(n: Int): Int {
        if (n == 0) return 0
        need(n)
        val v = (bitBuf and ((1L shl n) - 1)).toInt()
        bitBuf = bitBuf ushr n
        bitCount -= n
        return v
    }

    private fun alignToByte() {
        val drop = bitCount % 8
        bitBuf = bitBuf ushr drop
        bitCount -= drop
    }

    private fun flush(out: ByteOutput) {
        if (wPos > flushed) out.write(window, flushed, wPos - flushed)
        flushed = wPos
        if (wPos == WINDOW) { wPos = 0; flushed = 0 }
    }

    private fun emit(b: Int, out: ByteOutput) {
        if (++total > maxOutput) throw ZipException("decompressed data larger than $maxOutput bytes")
        window[wPos++] = b.toByte()
        if (wPos == WINDOW) flush(out)
    }

    /** Decodes the whole stream into [out]; returns the number of bytes written. */
    fun inflate(out: ByteOutput): Long {
        while (true) {
            val last = bits(1) == 1
            when (bits(2)) {
                0 -> stored(out)
                1 -> huffman(FIXED_LIT, FIXED_DIST, out)
                2 -> { val (lit, dist) = dynamicTables(); huffman(lit, dist, out) }
                else -> throw ZipException("invalid block type")
            }
            if (last) break
        }
        flush(out)
        return total
    }

    private fun stored(out: ByteOutput) {
        alignToByte()
        val len = bits(16)
        val nlen = bits(16)
        if (len != (nlen xor 0xFFFF)) throw ZipException("stored block length check failed")
        repeat(len) { emit(bits(8), out) }
    }

    /**
     * Canonical Huffman code (RFC 1951 3.2.2) as count/symbol tables, decoded bit by bit. A dynamic
     * block's codes are checked as zlib (and so the JDK) checks them: never over-subscribed, and
     * complete, except that a code with a single symbol of length 1 (or none at all) is allowed for
     * the literal/length and distance codes. [dynamic] false: the fixed codes, whose distance code is
     * incomplete by definition.
     */
    private class Huffman(lengths: IntArray, dynamic: Boolean = false, codeLengthCode: Boolean = false) {
        val count = IntArray(16)
        val symbols: IntArray

        init {
            for (l in lengths) count[l]++
            count[0] = 0
            var left = 1
            for (len in 1..15) {
                left = (left shl 1) - count[len]
                if (left < 0) throw ZipException("over-subscribed Huffman code")
            }
            val longest = (15 downTo 1).firstOrNull { count[it] > 0 } ?: 0
            if (dynamic && longest > 0 && left > 0 && (codeLengthCode || longest != 1)) throw ZipException("incomplete Huffman code")
            val offs = IntArray(16)
            for (len in 1 until 15) offs[len + 1] = offs[len] + count[len]
            symbols = IntArray(lengths.size)
            for ((sym, l) in lengths.withIndex()) if (l != 0) symbols[offs[l]++] = sym
        }
    }

    private fun decode(h: Huffman): Int {
        var code = 0
        var first = 0
        var index = 0
        for (len in 1..15) {
            code = code or bits(1)
            val c = h.count[len]
            if (code - c < first) return h.symbols[index + (code - first)]
            index += c
            first += c
            first = first shl 1
            code = code shl 1
        }
        throw ZipException("invalid Huffman code")
    }

    private fun dynamicTables(): Pair<Huffman, Huffman> {
        val nlen = bits(5) + 257
        val ndist = bits(5) + 1
        val ncode = bits(4) + 4
        if (nlen > 286 || ndist > 30) throw ZipException("bad code lengths")
        val lengths = IntArray(19)
        for (i in 0 until ncode) lengths[CODE_ORDER[i]] = bits(3)
        val codeCode = Huffman(lengths, dynamic = true, codeLengthCode = true)
        val all = IntArray(nlen + ndist)
        var i = 0
        while (i < nlen + ndist) {
            val sym = decode(codeCode)
            when {
                sym < 16 -> all[i++] = sym
                else -> {
                    val (value, rep) = when (sym) {
                        16 -> { if (i == 0) throw ZipException("repeat with no previous length"); all[i - 1] to 3 + bits(2) }
                        17 -> 0 to 3 + bits(3)
                        else -> 0 to 11 + bits(7)
                    }
                    if (i + rep > nlen + ndist) throw ZipException("too many code lengths")
                    repeat(rep) { all[i++] = value }
                }
            }
        }
        if (all[256] == 0) throw ZipException("no end-of-block code")
        return Huffman(all.copyOfRange(0, nlen), dynamic = true) to Huffman(all.copyOfRange(nlen, nlen + ndist), dynamic = true)
    }

    private fun huffman(lit: Huffman, dist: Huffman, out: ByteOutput) {
        while (true) {
            val sym = decode(lit)
            when {
                sym < 256 -> emit(sym, out)
                sym == 256 -> return
                else -> {
                    val li = sym - 257
                    if (li >= 29) throw ZipException("bad length code")
                    val len = LEN_BASE[li] + bits(LEN_EXTRA[li])
                    val di = decode(dist)
                    if (di >= 30) throw ZipException("bad distance code")
                    val d = DIST_BASE[di] + bits(DIST_EXTRA[di])
                    if (d > total) throw ZipException("distance too far back")
                    repeat(len) {
                        var from = wPos - d
                        if (from < 0) from += WINDOW
                        emit(window[from].toInt() and 0xFF, out)
                    }
                }
            }
        }
    }

    private companion object {
        const val WINDOW = 32 * 1024
        val CODE_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
        val LEN_BASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
        val LEN_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
        val DIST_BASE = intArrayOf(1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577)
        val DIST_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
        val FIXED_LIT = Huffman(IntArray(288) { when { it < 144 -> 8; it < 256 -> 9; it < 280 -> 7; else -> 8 } })
        val FIXED_DIST = Huffman(IntArray(30) { 5 })
    }
}
