package diary.lib.zip

import java.io.ByteArrayOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/** Deflate against the JDK's zlib: it reads our output, and its level 6 is the size to match. */
class DeflateJdkTest {
    private fun jdkDeflate(data: ByteArray): ByteArray {
        val d = java.util.zip.Deflater(6, true).apply { setInput(data); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return out.toByteArray()
    }

    private fun jdkInflate(packed: ByteArray, size: Int): ByteArray {
        val i = java.util.zip.Inflater(true).apply { setInput(packed) }
        val back = ByteArray(size + 1)
        var n = 0
        while (!i.finished()) {
            val k = i.inflate(back, n, back.size - n)
            check(k > 0 || i.finished()) { "the stream ends early or gives too much" }
            n += k
        }
        check(i.remaining == 0) { "bytes after the end" }
        i.end()
        return back.copyOf(n)
    }

    private fun sentences(rnd: Random, count: Int): String {
        val words = "今日は 朝から 雨が 降って いた。 駅まで 歩いて 本を 買った。 夕方に 友人と 会い、 コーヒーを 飲んだ。 明日も 早く 起きる。 散歩 天気 仕事 https://example.com/ 2024年".split(" ")
        return (0 until count).joinToString("") { words[rnd.nextInt(words.size)] + if (rnd.nextInt(12) == 0) "\n" else "" }
    }

    @Test
    fun theJdkReadsItAndItIsAboutAsSmall() {
        val rnd = Random(65)
        val cases = listOf(
            "a short entry" to sentences(rnd, 30).toByteArray(),
            "an entry" to sentences(rnd, 400).toByteArray(),
            "a long text" to sentences(rnd, 60_000).toByteArray(),
            "numbers" to (0 until 40_000).joinToString("\n") { "line $it ${it * 31 % 97}" }.toByteArray(),
            "zeros" to ByteArray(2_000_000),
            "noise" to rnd.nextBytes(200_000),
            "few letters" to ByteArray(200_000) { "acgt"[rnd.nextInt(4)].code.toByte() },
            // Three bytes are often found again, but far away, where a match costs more than they do.
            "many letters" to ByteArray(200_000) { (32 + rnd.nextInt(64)).toByte() },
            // Like the DB: pages with text at one end and zeros after it.
            "pages" to ByteArrayOutputStream().also { o -> repeat(200) { o.write(sentences(rnd, 100 + rnd.nextInt(80)).toByteArray().copyOf(4096)) } }.toByteArray(),
        )
        for ((name, data) in cases) {
            val packed = Deflater.deflate(data)
            assertContentEquals(data, jdkInflate(packed, data.size), name)
            val jdk = jdkDeflate(data).size
            println("deflate: $name: ${data.size} -> ${packed.size} (the JDK: $jdk)")
            assertTrue(packed.size <= jdk * 1.003 + 20, "$name: ${packed.size}, the JDK $jdk")
        }
    }

    @Test
    fun inputsWithLongChainsAreNotSlow() {
        // Every position has a full chain of candidates, which nearly match.
        val nearly = ByteArray(4_000_000) { if (it % 31 == 30) (it / 31 % 7).toByte() else 1 }
        for ((name, data) in listOf("zeros" to ByteArray(10_000_000), "nearly the same" to nearly)) {
            val start = System.nanoTime()
            val packed = Deflater.deflate(data)
            val ms = (System.nanoTime() - start) / 1_000_000
            println("deflate: $name: ${data.size} bytes in $ms ms")
            assertContentEquals(data, jdkInflate(packed, data.size), name)
            assertTrue(ms < 20_000, "$name took $ms ms")
        }
    }
}
