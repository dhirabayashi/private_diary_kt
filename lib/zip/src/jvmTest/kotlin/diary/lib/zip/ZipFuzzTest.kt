package diary.lib.zip

import diary.lib.fuzz.Fuzz
import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Fuzzing of Inflate and the ZIP reader (PLAN.md S2). Inflate is compared with the JDK's: the same
 * streams are accepted and give the same bytes. The reader must refuse with [ZipException] and never
 * hand out more than it was asked for.
 */
class ZipFuzzTest {
    private val text = ("一月一日。今日は晴れ。".repeat(20) + "abcabcabcabd".repeat(50) + (0 until 300).joinToString(",")).encodeToByteArray()

    private fun deflate(data: ByteArray, level: Int, strategy: Int = Deflater.DEFAULT_STRATEGY): ByteArray {
        val d = Deflater(level, true).apply { setStrategy(strategy); setInput(data); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    private val max = 1L shl 20

    /** The JDK's result: the bytes, or null when it refuses the stream (or it is cut short). */
    private fun jdkInflate(input: ByteArray): ByteArray? {
        val inf = java.util.zip.Inflater(true)
        inf.setInput(input)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                out.write(buf, 0, n)
                if (out.size() > max) return out.toByteArray() // more than our limit: compared by size only
                if (n == 0 && !inf.finished() && (inf.needsInput() || inf.needsDictionary())) return null
            }
            return out.toByteArray()
        } catch (_: DataFormatException) {
            return null
        } finally {
            inf.end()
        }
    }

    @Test
    fun inflateMatchesTheJdk() {
        val seeds = listOf(
            deflate(text, 6), deflate(text, 1), deflate(text, 9), deflate(text, 0), deflate(text, 6, Deflater.HUFFMAN_ONLY),
            deflate(text, 6, Deflater.FILTERED), deflate(ByteArray(0), 6), deflate(ByteArray(3000) { (it % 251).toByte() }, 9),
        )
        Fuzz.run(Fuzz.Target("inflate", seeds, maxLength = 64 * 1024, rejects = { it is ZipException }) { input ->
            var pos = 0
            val out = ByteArrayOutputStream()
            val ours = runCatching {
                Inflater({ buf, off, len -> if (pos >= input.size) -1 else minOf(len, input.size - pos).also { input.copyInto(buf, off, pos, pos + it); pos += it } }, max)
                    .inflate { buf, off, len -> out.write(buf, off, len) }
            }
            val jdk = jdkInflate(input)
            when {
                jdk != null && jdk.size > max -> assertTrue(ours.isFailure, "past the limit, but accepted")
                jdk == null -> assertTrue(ours.isFailure, "the JDK refuses this stream, but it was accepted (${out.size()} bytes)")
                else -> {
                    assertTrue(ours.isSuccess, "the JDK accepts this stream (${jdk.size} bytes), but: ${ours.exceptionOrNull()}")
                    assertContentEquals(jdk, out.toByteArray())
                    assertEquals(jdk.size.toLong(), ours.getOrThrow())
                }
            }
            ours.exceptionOrNull()?.let { throw it }
        })
    }

    @Test
    fun deflateIsReadBackByTheJdk() {
        val seeds = listOf(text, ByteArray(0), ByteArray(3000), ByteArray(3000) { (it * 7919 ushr 5).toByte() }, ByteArray(40_000) { (it % 251).toByte() })
        Fuzz.run(Fuzz.Target("deflate", seeds, maxLength = 64 * 1024, rejects = { false }) { input ->
            val packed = java.util.zip.Inflater(true)
            packed.setInput(diary.lib.zip.Deflater.deflate(input))
            val back = ByteArray(input.size + 1)
            var n = 0
            while (!packed.finished()) {
                val k = packed.inflate(back, n, back.size - n)
                assertTrue(k > 0 || packed.finished(), "the stream ends early or gives too much")
                n += k
            }
            assertEquals(0, packed.remaining)
            packed.end()
            assertContentEquals(input, back.copyOf(n))
            "read back"
        })
    }

    @Test
    fun readingArchives() {
        fun jdkZip(method: Int, names: List<String>) = ByteArrayOutputStream().also { o ->
            ZipOutputStream(o).use { z ->
                z.setMethod(method)
                for ((i, n) in names.withIndex()) {
                    val data = text.copyOf(100 * (i + 1))
                    val e = java.util.zip.ZipEntry(n)
                    if (method == ZipOutputStream.STORED) {
                        e.size = data.size.toLong(); e.compressedSize = data.size.toLong()
                        e.crc = java.util.zip.CRC32().apply { update(data) }.value
                    }
                    z.putNextEntry(e); z.write(data); z.closeEntry()
                }
                z.setComment("comment")
            }
        }.toByteArray()
        val ours = ByteArrayOutputStream().also { o ->
            val w = ZipWriter({ b, off, len -> o.write(b, off, len) }, ZipWriter.dosTime(2024, 3, 15, 10, 0, 0))
            w.add("20240315.txt", text, compress = true)
            w.add("images/20240315/写真.png", ByteArray(50) { it.toByte() }, compress = false)
            w.finish()
        }.toByteArray()
        val seeds = listOf(jdkZip(ZipOutputStream.DEFLATED, listOf("20240101.txt", "images/20240101/a.png", "dir/")),
            jdkZip(ZipOutputStream.STORED, listOf("20240102.txt", "b.txt")), ours)
        val tokens = listOf(
            byteArrayOf(0x50, 0x4B, 0x03, 0x04), byteArrayOf(0x50, 0x4B, 0x01, 0x02), byteArrayOf(0x50, 0x4B, 0x05, 0x06),
            byteArrayOf(0x50, 0x4B, 0x06, 0x06), byteArrayOf(0x50, 0x4B, 0x06, 0x07), byteArrayOf(0x01, 0x00), byteArrayOf(-1, -1, -1, -1),
        )
        val limits = ZipLimits(maxEntries = 50, maxTotalUncompressed = 4L shl 20, maxRatio = 200)
        // The messages name the entry (which may hold any character); the rest tells the checks apart.
        val describe = { m: String ->
            when {
                " is larger than " in m -> "larger than asked or declared"
                " is shorter than " in m -> "shorter than declared"
                m.startsWith("data of ") -> "data outside the archive"
                m.startsWith("stored entry ") -> "stored entry with two sizes"
                else -> m.substringBefore(" for ").substringBefore(" in ").substringBefore(": ").substringBefore(" (")
            }
        }
        Fuzz.run(Fuzz.Target("zip", seeds, tokens, maxLength = 64 * 1024, rejects = { it is ZipException }, describe = describe) { input ->
            val reader = ZipReader(ByteArrayAccess(input), limits)
            val entries = reader.entries
            assertTrue(entries.size <= limits.maxEntries)
            var read = 0
            for (e in entries) {
                if (e.isDirectory) continue
                val bytes = reader.readBytes(e, 256 * 1024)
                assertTrue(bytes.size <= 256 * 1024, "more than asked for")
                assertEquals(e.size, bytes.size.toLong(), "the size the directory gave")
                read++
            }
            "${entries.size} entries, $read read"
        })
    }
}
