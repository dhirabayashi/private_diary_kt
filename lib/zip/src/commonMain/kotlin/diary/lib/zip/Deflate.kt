package diary.lib.zip

/** What DEFLATE's length and distance symbols stand for (RFC 1951 3.2.5), for both directions. */
internal object DeflateTables {
    val CODE_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
    val LEN_BASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    val LEN_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    val DIST_BASE = intArrayOf(1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577)
    val DIST_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)
    val FIXED_LIT_LENGTHS = IntArray(288) { when { it < 144 -> 8; it < 256 -> 9; it < 280 -> 7; else -> 8 } }
    val FIXED_DIST_LENGTHS = IntArray(30) { 5 }
}

/**
 * A DEFLATE encoder (RFC 1951; PLAN.md "M9 の 6"), for one byte array in memory. Matches are found
 * with hash chains over the 32 KiB window, with lazy matching; each block is written in the smallest
 * of the three forms (stored, fixed codes, dynamic codes). The same input always gives the same output.
 */
class Deflater private constructor(private val data: ByteArray) {
    private val out = BitOutput(data.size / 8 + 64)

    // Positions are kept plus one: 0 is "none". prev is indexed by the position modulo the window.
    private val head = IntArray(HASH_SIZE)
    private val prev = IntArray(WINDOW)

    // The block being collected. A token below 512 is a literal, else (distance shl 9) or length.
    private val tokens = IntArray(BLOCK_TOKENS)
    private var tokenCount = 0
    private var blockStart = 0
    private var blockEnd = 0
    private val litFreq = IntArray(286)
    private val distFreq = IntArray(30)

    private var matchDist = 0

    /** The sum of the sizes the blocks were chosen by, for the tests: it must be what was written. */
    private var expectedBits = 0

    private fun run(): ByteArray {
        var i = 0
        var pending = false // whether data[i - 1] is not written yet; a match of prevLen may start there
        var prevLen = 0
        var prevDist = 0
        while (i < data.size) {
            val candidate = insert(i)
            val len = if (prevLen < LAZY_ENOUGH) longestMatch(i, candidate, prevLen) else 0
            if (prevLen >= MIN_MATCH && len <= prevLen) {
                token((prevDist shl 9) or prevLen, prevLen)
                val next = i - 1 + prevLen
                while (++i < next) insert(i)
                pending = false
                prevLen = 0
            } else {
                if (pending) token(data[i - 1].toInt() and 0xFF, 1)
                pending = true
                prevLen = len
                prevDist = matchDist
                i++
            }
        }
        if (pending) token(data[i - 1].toInt() and 0xFF, 1)
        writeBlock(last = true)
        return out.finish()
    }

    /** Puts position [i] at the head of its hash chain; returns the previous head (plus one). */
    private fun insert(i: Int): Int {
        if (i + MIN_MATCH > data.size) return 0
        val three = (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8) or ((data[i + 2].toInt() and 0xFF) shl 16)
        val h = (three * HASH_FACTOR) ushr (32 - HASH_BITS)
        val before = head[h]
        prev[i and (WINDOW - 1)] = before
        head[h] = i + 1
        return before
    }

    /**
     * The length of the longest match for position [i] that is longer than [atLeast], with its distance
     * in [matchDist]; 0 when there is none.
     */
    private fun longestMatch(i: Int, candidate: Int, atLeast: Int): Int {
        val max = minOf(MAX_MATCH, data.size - i)
        var best = maxOf(atLeast, MIN_MATCH - 1)
        var found = 0
        var c = candidate - 1
        var chain = MAX_CHAIN
        while (c >= 0 && i - c <= WINDOW && best < max && chain-- > 0) {
            if (data[c + best] == data[i + best]) {
                var n = 0
                while (n < max && data[c + n] == data[i + n]) n++
                // Three bytes from far away usually cost more than three literals.
                if (n > best && !(n == MIN_MATCH && i - c > FAR)) {
                    best = n
                    found = n
                    matchDist = i - c
                }
            }
            val next = prev[c and (WINDOW - 1)] - 1
            if (next >= c) break // the link of a position that has left the window
            c = next
        }
        return found
    }

    private fun token(t: Int, bytes: Int) {
        if (tokenCount == BLOCK_TOKENS) writeBlock(last = false)
        tokens[tokenCount++] = t
        blockEnd += bytes
        if (t < 512) litFreq[t]++ else {
            litFreq[257 + LEN_SYMBOL[t and 511]]++
            distFreq[distSymbol(t ushr 9)]++
        }
    }

    private fun writeBlock(last: Boolean) {
        litFreq[256] = 1
        val dynamic = DynamicHeader(codeLengths(litFreq, 15), codeLengths(distFreq, 15))
        val dynamicBits = 3 + dynamic.bits + bodyBits(dynamic.lit, dynamic.dist)
        val fixedBits = 3 + bodyBits(DeflateTables.FIXED_LIT_LENGTHS, DeflateTables.FIXED_DIST_LENGTHS)
        val size = blockEnd - blockStart
        // A stored block holds at most 65535 bytes. A longer one is never the smallest: with the fixed codes
        // a token takes at most 31 bits, so a whole block at most 63488 bytes.
        val storedBits = if (size > MAX_STORED) Int.MAX_VALUE else 3 + (-(out.bitCount + 3) and 7) + 32 + size * 8
        expectedBits += minOf(storedBits, dynamicBits, fixedBits)
        val final = if (last) 1 else 0
        when {
            storedBits <= minOf(dynamicBits, fixedBits) -> {
                out.bits(final, 3)
                out.align()
                out.bits(size, 16)
                out.bits(size xor 0xFFFF, 16)
                out.bytes(data, blockStart, size)
            }
            fixedBits <= dynamicBits -> {
                out.bits(final or (1 shl 1), 3)
                body(DeflateTables.FIXED_LIT_LENGTHS, DeflateTables.FIXED_DIST_LENGTHS)
            }
            else -> {
                out.bits(final or (2 shl 1), 3)
                dynamic.write(out)
                body(dynamic.lit, dynamic.dist)
            }
        }
        tokenCount = 0
        blockStart = blockEnd
        litFreq.fill(0)
        distFreq.fill(0)
    }

    /** The size of the block's tokens and its end with these code lengths. */
    private fun bodyBits(lit: IntArray, dist: IntArray): Int {
        var n = 0
        for (s in litFreq.indices) if (litFreq[s] > 0) n += litFreq[s] * (lit[s] + if (s > 256) DeflateTables.LEN_EXTRA[s - 257] else 0)
        for (s in distFreq.indices) n += distFreq[s] * (dist[s] + DeflateTables.DIST_EXTRA[s])
        return n
    }

    private fun body(litLengths: IntArray, distLengths: IntArray) {
        val lit = codes(litLengths)
        val dist = codes(distLengths)
        for (k in 0 until tokenCount) {
            val t = tokens[k]
            if (t < 512) out.bits(lit[t], litLengths[t]) else {
                val len = t and 511
                val ls = LEN_SYMBOL[len]
                out.bits(lit[257 + ls], litLengths[257 + ls])
                out.bits(len - DeflateTables.LEN_BASE[ls], DeflateTables.LEN_EXTRA[ls])
                val d = t ushr 9
                val ds = distSymbol(d)
                out.bits(dist[ds], distLengths[ds])
                out.bits(d - DeflateTables.DIST_BASE[ds], DeflateTables.DIST_EXTRA[ds])
            }
        }
        out.bits(lit[256], litLengths[256])
    }

    /** The code lengths at the start of a dynamic block (RFC 1951 3.2.7), run-length coded. */
    private class DynamicHeader(val lit: IntArray, val dist: IntArray) {
        private val litCount = maxOf(257, lit.indexOfLast { it > 0 } + 1)
        private val distCount = maxOf(1, dist.indexOfLast { it > 0 } + 1)
        private val symbols = ArrayList<Int>() // symbol, or (extra value shl 5) with it
        private val lengths: IntArray
        private val order: Int
        val bits: Int

        init {
            val all = lit.copyOf(litCount) + dist.copyOf(distCount)
            var i = 0
            while (i < all.size) {
                val v = all[i]
                var run = 1
                while (i + run < all.size && all[i + run] == v) run++
                i += run
                if (v != 0) { symbols += v; run-- }
                while (run >= 3) {
                    val n = minOf(run, if (v == 0) 138 else 6)
                    symbols += when { v != 0 -> 16 or ((n - 3) shl 5); n <= 10 -> 17 or ((n - 3) shl 5); else -> 18 or ((n - 11) shl 5) }
                    run -= n
                }
                repeat(run) { symbols += v }
            }
            val freq = IntArray(19)
            for (s in symbols) freq[s and 31]++
            lengths = codeLengths(freq, 7)
            order = maxOf(4, DeflateTables.CODE_ORDER.indexOfLast { lengths[it] > 0 } + 1)
            bits = 14 + 3 * order + symbols.sumOf { lengths[it and 31] + extraBits(it and 31) }
        }

        private fun extraBits(symbol: Int) = when (symbol) { 16 -> 2; 17 -> 3; 18 -> 7; else -> 0 }

        fun write(out: BitOutput) {
            out.bits(litCount - 257, 5)
            out.bits(distCount - 1, 5)
            out.bits(order - 4, 4)
            for (k in 0 until order) out.bits(lengths[DeflateTables.CODE_ORDER[k]], 3)
            val codes = codes(lengths)
            for (s in symbols) {
                out.bits(codes[s and 31], lengths[s and 31])
                out.bits(s ushr 5, extraBits(s and 31))
            }
        }
    }

    /** Bits, the lowest first, into a growing array. */
    private class BitOutput(capacity: Int) {
        private var buf = ByteArray(capacity)
        private var size = 0
        private var held = 0

        /** How many bits are waiting for the rest of their byte (0..7). */
        var bitCount = 0
            private set

        private fun room(n: Int) {
            if (n > buf.size - size) buf = buf.copyOf(maxOf(size + n, buf.size + buf.size / 2))
        }

        /** The low [n] bits (at most 16) of [value], which has no others. */
        fun bits(value: Int, n: Int) {
            held = held or (value shl bitCount)
            bitCount += n
            room(3)
            while (bitCount >= 8) {
                buf[size++] = held.toByte()
                held = held ushr 8
                bitCount -= 8
            }
        }

        fun align() = bits(0, -bitCount and 7)

        fun bytes(from: ByteArray, off: Int, len: Int) {
            room(len)
            from.copyInto(buf, size, off, off + len)
            size += len
        }

        fun finish(): ByteArray {
            align()
            return buf.copyOf(size)
        }
    }

    companion object {
        private const val WINDOW = 32 * 1024
        private const val MIN_MATCH = 3
        private const val MAX_MATCH = 258
        private const val HASH_BITS = 15
        private const val HASH_SIZE = 1 shl HASH_BITS
        private const val HASH_FACTOR = -0x61c88647 // 2^32 divided by the golden ratio
        private const val MAX_CHAIN = 128
        /** A match this long is taken without trying the next position. */
        private const val LAZY_ENOUGH = 32
        private const val FAR = 4096
        private const val BLOCK_TOKENS = 16 * 1024
        private const val MAX_STORED = 65535

        /** Match length → index in [DeflateTables.LEN_BASE]. */
        private val LEN_SYMBOL = IntArray(MAX_MATCH + 1) { len -> DeflateTables.LEN_BASE.indexOfLast { it <= len } }

        private fun distSymbol(dist: Int): Int {
            val d = dist - 1
            if (d < 2) return d
            val top = 31 - d.countLeadingZeroBits()
            return 2 * top + ((d ushr (top - 1)) and 1)
        }

        /** [data] as a raw DEFLATE stream. */
        fun deflate(data: ByteArray): ByteArray = Deflater(data).run()

        /** [deflate], with the size in bits that the choice of the blocks' forms was based on. */
        internal fun deflateWithExpectedBits(data: ByteArray): Pair<ByteArray, Int> = Deflater(data).let { it.run() to it.expectedBits }

        /**
         * The best code lengths of at most [limit] bits for symbols used [freq] times (0: not used), by
         * package-merge. There are always at least two codes, so that the code is complete: some
         * decoders refuse others.
         */
        internal fun codeLengths(freq: IntArray, limit: Int): IntArray {
            val f = freq.copyOf()
            var used = f.count { it > 0 }
            var s = 0
            while (used < 2) { if (f[s] == 0) { f[s] = 1; used++ }; s++ }
            val leaves = f.indices.filter { f[it] > 0 }.sortedBy { f[it] }
            val n = leaves.size

            // Each level merges the leaves with the pairs of the level before, by weight. Only which
            // items are leaves has to be kept: the ones chosen are always the lightest.
            val isLeaf = ArrayList<BooleanArray>(limit)
            var weights = IntArray(0)
            repeat(limit) {
                val pairs = weights.size / 2
                val merged = IntArray(n + pairs)
                val leaf = BooleanArray(n + pairs)
                var l = 0
                var p = 0
                for (k in merged.indices) {
                    val pair = if (p < pairs) weights[2 * p] + weights[2 * p + 1] else Int.MAX_VALUE
                    if (l < n && f[leaves[l]] <= pair) {
                        merged[k] = f[leaves[l++]]
                        leaf[k] = true
                    } else {
                        merged[k] = pair
                        p++
                    }
                }
                weights = merged
                isLeaf += leaf
            }
            val lengths = IntArray(freq.size)
            var take = 2 * n - 2
            for (level in limit - 1 downTo 0) {
                var chosen = 0
                for (k in 0 until take) if (isLeaf[level][k]) chosen++
                for (k in 0 until chosen) lengths[leaves[k]]++
                take = 2 * (take - chosen)
            }
            return lengths
        }

        /** The canonical codes for [lengths] (RFC 1951 3.2.2), with their bits in the order they are written. */
        private fun codes(lengths: IntArray): IntArray {
            val count = IntArray(16)
            for (l in lengths) if (l > 0) count[l]++
            val next = IntArray(16)
            for (l in 1..15) next[l] = (next[l - 1] + count[l - 1]) shl 1
            return IntArray(lengths.size) { s ->
                val l = lengths[s]
                if (l == 0) 0 else reverse(next[l]++, l)
            }
        }

        private fun reverse(code: Int, bits: Int): Int {
            var from = code
            var to = 0
            repeat(bits) { to = (to shl 1) or (from and 1); from = from ushr 1 }
            return to
        }
    }
}
