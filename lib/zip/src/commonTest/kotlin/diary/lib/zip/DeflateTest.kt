package diary.lib.zip

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Deflate read back by our own Inflate, on the JVM and on JS. DeflateJdkTest has the JDK as the reference. */
class DeflateTest {
    private fun inflate(b: ByteArray): ByteArray {
        var pos = 0
        val parts = ArrayList<ByteArray>()
        Inflater({ buf, off, len -> if (pos >= b.size) -1 else minOf(len, b.size - pos).also { b.copyInto(buf, off, pos, pos + it); pos += it } }, Long.MAX_VALUE)
            .inflate { buf, off, len -> parts += buf.copyOfRange(off, off + len) }
        assertEquals(b.size, pos, "bytes after the end of the stream")
        val all = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (p in parts) { p.copyInto(all, at); at += p.size }
        return all
    }

    private fun check(name: String, data: ByteArray): ByteArray {
        val (packed, bits) = Deflater.deflateWithExpectedBits(data)
        assertContentEquals(data, inflate(packed), name)
        assertEquals((bits + 7) / 8, packed.size, "$name: the size the blocks were chosen by")
        return packed
    }

    /** Which of the three forms the first block has. */
    private fun form(packed: ByteArray) = (packed[0].toInt() shr 1) and 3

    @Test
    fun knownStreams() {
        // An empty block with the fixed codes, as zlib writes it.
        assertContentEquals(byteArrayOf(3, 0), Deflater.deflate(ByteArray(0)))
        // zlib gives the same bytes for this one.
        assertContentEquals(byteArrayOf(0x4B, 0x04, 0x00), Deflater.deflate("a".encodeToByteArray()))
    }

    @Test
    fun theSmallestFormIsChosen() {
        val rnd = Random(61)
        assertEquals(1, form(check("short", "日記".encodeToByteArray())))
        assertEquals(2, form(check("text", (0 until 3000).joinToString(" ") { "line $it" }.encodeToByteArray())))
        val noise = rnd.nextBytes(200_000)
        val stored = check("noise", noise)
        assertEquals(0, form(stored))
        assertTrue(stored.size <= noise.size + 100, "${stored.size}")
    }

    @Test
    fun lengthsAndDistancesAtTheirEdges() {
        val rnd = Random(62)
        for (n in listOf(1, 2, 3, 4, 257, 258, 259, 260, 516, 517, 32_767, 32_768, 32_769, 65_535, 65_536, 100_000)) check("run of $n", ByteArray(n) { 7 })
        // A repeat of each length, and from each distance around the window's size.
        for (len in 3..300) {
            val piece = rnd.nextBytes(len)
            check("length $len", piece + byteArrayOf(1, 2, 3) + piece)
        }
        val piece = rnd.nextBytes(258)
        for (dist in listOf(258, 259, 4095, 4096, 4097, 24_576, 24_577, 32_766, 32_767, 32_768, 32_769, 40_000)) {
            val zeros = ByteArray(dist - piece.size)
            val size = check("distance $dist", piece + zeros + piece).size
            // The piece has to be written twice when it is out of reach.
            assertEquals(dist <= 32_768, size < 500, "distance $dist: $size")
        }
        // Almost every byte of noise is a token, and a block ends after 16384 of them.
        for (len in (16_380..16_480) + (32_760..32_775)) check("noise of $len", rnd.nextBytes(len))
    }

    @Test
    fun randomInputs() {
        val rnd = Random(63)
        repeat(300) { k ->
            val letters = 1 + rnd.nextInt(if (k % 2 == 0) 4 else 256)
            val data = ByteArray(rnd.nextInt(3000)) { rnd.nextInt(letters).toByte() }
            // Copy pieces of it about, so that there are matches of all kinds.
            if (data.size > 10) repeat(rnd.nextInt(20)) {
                val from = rnd.nextInt(data.size)
                val to = rnd.nextInt(data.size)
                data.copyInto(data, to, from, from + rnd.nextInt(minOf(data.size - from, data.size - to) + 1))
            }
            assertContentEquals(check("case $k", data), Deflater.deflate(data), "not the same twice")
        }
        // Many blocks, with a change of character between them.
        check("blocks", ByteArray(300_000) { if (it / 50_000 % 2 == 0) rnd.nextInt(256).toByte() else (it * it / 100 % 50).toByte() })
    }

    /** The code of least cost with the limit, found by trying every way of giving out the lengths. */
    private fun leastCost(freq: List<Int>, limit: Int): Int {
        val f = freq.sortedDescending()
        var best = Int.MAX_VALUE
        fun go(i: Int, from: Int, left: Int, cost: Int) {
            if (cost >= best) return
            if (i == f.size) { best = cost; return }
            for (len in from..limit) {
                val part = 1 shl (limit - len)
                if (part <= left) go(i + 1, len, left - part, cost + f[i] * len)
            }
        }
        go(0, 1, 1 shl limit, 0)
        return best
    }

    @Test
    fun codeLengthsAreCompleteLimitedAndBest() {
        val rnd = Random(64)
        fun kraft(lengths: IntArray, limit: Int) = lengths.filter { it > 0 }.sumOf { 1 shl (limit - it) }
        for (n in 0..1) assertEquals(2, Deflater.codeLengths(IntArray(30).also { if (n == 1) it[5] = 9 }, 15).count { it == 1 })
        // Fibonacci numbers need codes as long as there are symbols: the limit is reached.
        val fib = IntArray(30).also { it[0] = 1; it[1] = 1; for (i in 2 until 22) it[i] = it[i - 1] + it[i - 2] }
        for (limit in listOf(7, 15)) {
            val l = Deflater.codeLengths(fib, limit)
            assertEquals(limit, l.max())
            assertEquals(1 shl limit, kraft(l, limit))
        }
        repeat(300) {
            val freq = IntArray(2 + rnd.nextInt(7)) { if (rnd.nextInt(3) == 0) 1 + rnd.nextInt(500) else 1 + rnd.nextInt(5) }
            val limit = 3 + rnd.nextInt(3)
            val l = Deflater.codeLengths(freq, limit)
            assertTrue(l.all { it in 1..limit })
            assertEquals(1 shl limit, kraft(l, limit), "not complete")
            assertEquals(leastCost(freq.toList(), limit), freq.indices.sumOf { freq[it] * l[it] }, "${freq.toList()} limit $limit")
        }
    }
}
