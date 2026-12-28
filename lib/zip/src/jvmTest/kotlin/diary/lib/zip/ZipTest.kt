package diary.lib.zip

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** lib/zip against the JDK's java.util.zip as the reference (test code only, PLAN.md 0.1). */
class ZipTest {
    private val rnd = Random(51)

    private fun samples(): List<ByteArray> = listOf(
        ByteArray(0),
        "a".toByteArray(),
        "日記の本文。".repeat(5000).toByteArray(),
        ByteArray(300_000) { 0 },
        ByteArray(200_000) { rnd.nextInt(256).toByte() },
        ByteArray(150_000) { (it % 7 + it / 1000).toByte() },
        (0 until 40_000).joinToString("\n") { "line $it ${it * 31 % 97}" }.toByteArray(),
    )

    private fun deflate(data: ByteArray, level: Int, strategy: Int): ByteArray {
        val d = Deflater(level, true).apply { setStrategy(strategy); setInput(data); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    private fun inflate(compressed: ByteArray, max: Long = Long.MAX_VALUE): ByteArray {
        val src = ByteArrayInputStream(compressed)
        val out = ByteArrayOutputStream()
        Inflater({ b, o, l -> src.read(b, o, l) }, max).inflate { b, o, l -> out.write(b, o, l) }
        return out.toByteArray()
    }

    @Test
    fun inflateMatchesTheJdkForEveryLevelAndStrategy() {
        for (data in samples()) {
            for (level in 0..9) {
                for (strategy in listOf(Deflater.DEFAULT_STRATEGY, Deflater.FILTERED, Deflater.HUFFMAN_ONLY)) {
                    assertContentEquals(data, inflate(deflate(data, level, strategy)), "level $level strategy $strategy size ${data.size}")
                }
            }
        }
    }

    @Test
    fun inflateStopsAtItsLimitAndOnDamage() {
        val zeros = deflate(ByteArray(1_000_000), 9, Deflater.DEFAULT_STRATEGY)
        assertFailsWith<ZipException> { inflate(zeros, max = 999_999) }
        assertEquals(1_000_000, inflate(zeros, max = 1_000_000).size)
        val text = deflate(samples()[2], 6, Deflater.DEFAULT_STRATEGY)
        for (cut in listOf(0, 1, text.size / 2, text.size - 1)) assertFailsWith<ZipException>("cut $cut") { inflate(text.copyOf(cut)) }
        repeat(3000) {
            val b = text.copyOf()
            repeat(1 + rnd.nextInt(3)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
            try { inflate(b, max = 10_000_000) } catch (_: ZipException) {}
        }
    }

    private fun jdkZip(entries: List<Pair<String, ByteArray>>, stored: Set<String> = emptySet(), comment: String? = null): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            comment?.let { z.setComment(it) }
            for ((name, data) in entries) {
                val e = java.util.zip.ZipEntry(name)
                if (name in stored) {
                    e.method = java.util.zip.ZipEntry.STORED
                    e.size = data.size.toLong()
                    e.crc = java.util.zip.CRC32().apply { update(data) }.value
                }
                z.putNextEntry(e)
                z.write(data)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun readAll(zip: ByteArray, limits: ZipLimits = ZipLimits()): List<Pair<String, ByteArray>> {
        val r = ZipReader(ByteArrayAccess(zip), limits)
        return r.entries.map { it.name to r.readBytes(it, Long.MAX_VALUE) }
    }

    @Test
    fun readsJdkArchives() {
        val entries = listOf(
            "20240315.txt" to "本文".toByteArray(),
            "dir/" to ByteArray(0),
            "images/20240315/写真.jpg" to ByteArray(5000) { it.toByte() },
            "big.txt" to samples()[6],
            "stored.bin" to samples()[4],
        )
        val got = readAll(jdkZip(entries, stored = setOf("stored.bin"), comment = "a comment"))
        assertEquals(entries.map { it.first }, got.map { it.first })
        for ((e, g) in entries.zip(got)) assertContentEquals(e.second, g.second, e.first)
        assertTrue(ZipReader(ByteArrayAccess(jdkZip(entries))).entries[1].isDirectory)
    }

    @Test
    fun readsZip64Archives() {
        val many = (0 until 70_000).map { "f$it.txt" to "x$it".toByteArray() }
        val got = readAll(jdkZip(many))
        assertEquals(70_000, got.size)
        assertEquals("x69999", got.last().second.decodeToString())
    }

    private fun ourZip(entries: List<Pair<String, ByteArray>>, force64: Boolean = false, compress: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        val w = ZipWriter({ b, o, l -> out.write(b, o, l) }, ZipWriter.dosTime(2024, 3, 15, 12, 30, 10))
        if (force64) { w.limit32 = 10; w.limit16 = 2 }
        for ((n, d) in entries) w.add(n, d, compress)
        w.finish()
        return out.toByteArray()
    }

    private fun jdkRead(zip: ByteArray): List<Pair<String, ByteArray>> {
        // ZipFile reads the central directory (and ZIP64 records); ZipInputStream the local headers.
        val f = java.io.File.createTempFile("ziptest", ".zip").apply { writeBytes(zip); deleteOnExit() }
        val viaCd = java.util.zip.ZipFile(f).use { z -> z.entries().toList().map { it.name to z.getInputStream(it).readBytes() } }
        val viaLocal = ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            generateSequence { z.nextEntry }.map { it.name to z.readBytes() }.toList()
        }
        assertEquals(viaCd.map { it.first }, viaLocal.map { it.first })
        return viaCd
    }

    @Test
    fun writtenArchivesAreReadByTheJdkAndByUs() {
        val entries = listOf("20240315.txt" to "本文".toByteArray(), "images/20240315/写真 (2).jpg" to samples()[4], "empty.txt" to ByteArray(0), "long.txt" to samples()[2])
        for ((force64, compress) in listOf(false to true, true to true, false to false, true to false)) {
            val zip = ourZip(entries, force64, compress)
            for (got in listOf(jdkRead(zip), readAll(zip))) {
                assertEquals(entries.map { it.first }, got.map { it.first }, "zip64=$force64 compress=$compress")
                for ((e, g) in entries.zip(got)) assertContentEquals(e.second, g.second)
            }
        }
        val e = java.util.zip.ZipFile(java.io.File.createTempFile("ziptime", ".zip").apply { writeBytes(ourZip(entries)); deleteOnExit() }).use { it.getEntry("20240315.txt") }
        assertEquals(java.time.LocalDateTime.of(2024, 3, 15, 12, 30, 10), e.timeLocal)
    }

    @Test
    fun entriesAreCompressedOnlyWhereItHelpsAndCanBeReadBack() {
        val entries = listOf(
            "text.txt" to samples()[2], "short.txt" to "本文".toByteArray(), "empty.txt" to ByteArray(0), "noise.bin" to samples()[4],
            // It would shrink about 1000 times, which the reader takes for a bomb.
            "same.txt" to "あ".repeat(1_000_000).toByteArray(),
            // The same up to 1 MiB, where the reader does not look at the ratio.
            "same1m.txt" to ByteArray(1024 * 1024) { 'a'.code.toByte() },
        )
        val zip = ourZip(entries)
        val r = ZipReader(ByteArrayAccess(zip))
        assertEquals(listOf(8, 0, 0, 0, 0, 8), r.entries.map { it.method })
        for (e in r.entries) if (e.method == 0) assertEquals(e.size, e.compressedSize) else assertTrue(e.compressedSize < e.size)
        for ((e, g) in entries.zip(jdkRead(zip))) assertContentEquals(e.second, g.second)
        for ((e, g) in entries.zip(readAll(zip))) assertContentEquals(e.second, g.second)
        assertTrue(ZipReader(ByteArrayAccess(ourZip(entries, compress = false))).entries.all { it.method == 0 })
    }

    @Test
    fun bombsAndLimitsAreRefused() {
        val bomb = jdkZip(listOf("zeros.txt" to ByteArray(50_000_000)))
        assertFailsWith<ZipException> { ZipReader(ByteArrayAccess(bomb)) }.also { assertTrue(it.message!!.contains("ratio")) }
        val two = jdkZip(listOf("a" to ByteArray(10), "b" to ByteArray(10)))
        assertFailsWith<ZipException> { ZipReader(ByteArrayAccess(two), ZipLimits(maxEntries = 1)) }
        assertFailsWith<ZipException> { ZipReader(ByteArrayAccess(two), ZipLimits(maxTotalUncompressed = 15)) }
        val r = ZipReader(ByteArrayAccess(jdkZip(listOf("a" to ByteArray(100)))))
        assertFailsWith<ZipException> { r.readBytes(r.entries[0], maxBytes = 99) }
    }

    @Test
    fun extremeZip64NumbersAreRefused() {
        val good = ourZip(listOf("a" to ByteArray(20), "b" to ByteArray(20), "c" to ByteArray(20)), force64 = true)
        val record = good.size - 22 - 20 - 56
        // The count, the size and the offset of the central directory, and the locator's offset.
        for (at in listOf(record + 32, record + 40, record + 48, record + 56 + 8)) {
            for (v in listOf(-1L, Long.MIN_VALUE, Long.MAX_VALUE, Long.MAX_VALUE - 10)) {
                val bad = good.copyOf()
                java.nio.ByteBuffer.wrap(bad).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(at, v)
                assertFailsWith<ZipException>("$v at $at") { ZipReader(ByteArrayAccess(bad)) }
            }
        }
    }

    @Test
    fun damagedArchivesFailWithZipException() {
        for (bad in listOf(ByteArray(0), "not a zip at all, just text".repeat(5).toByteArray(), ByteArray(22))) {
            assertFailsWith<ZipException> { readAll(bad) }
        }
        val good = jdkZip(listOf("a.txt" to samples()[6], "b.bin" to samples()[4]), stored = setOf("b.bin"))
        for (cut in listOf(good.size - 1, good.size - 30, good.size / 2, 10)) assertFailsWith<ZipException>("cut $cut") { readAll(good.copyOf(cut)) }
        var failures = 0
        repeat(3000) {
            val b = good.copyOf()
            repeat(1 + rnd.nextInt(3)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
            try { readAll(b, ZipLimits(maxTotalUncompressed = 50_000_000)) } catch (_: ZipException) { failures++ }
        }
        assertTrue(failures > 0)
    }
}
