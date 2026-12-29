package diary.lib.security

import diary.lib.fuzz.Fuzz
import java.io.ByteArrayOutputStream
import java.util.zip.InflaterInputStream
import kotlin.io.path.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AgeTest {
    private val pass = "a passphrase".encodeToByteArray()

    private fun seal(data: ByteArray, logN: Int = 1, step: Int = data.size.coerceAtLeast(1)): ByteArray {
        val o = ByteArrayOutputStream()
        val w = AgeWriter(pass, o::write, logN)
        for (at in data.indices step step) w.write(data, at, minOf(step, data.size - at))
        w.finish()
        return o.toByteArray()
    }

    private fun reader(file: ByteArray, passphrase: ByteArray = pass) =
        AgeReader(file.size.toLong(), passphrase) { at, b -> file.copyInto(b, 0, at.toInt(), at.toInt() + b.size) }

    private fun AgeReader.all() = ByteArray(size.toInt()).also { read(0, it) }

    /** The vectors of the format (see `age/README.md` in the resources): what must open, and what must not. */
    @Test
    fun publicVectors() {
        val seen = HashMap<String, Int>()
        for (path in Path(javaClass.getResource("/age/scrypt")!!.path).parent.listDirectoryEntries().filter { it.name != "README.md" }) {
            val all = path.readBytes()
            val end = (0 until all.size - 1).first { all[it] == '\n'.code.toByte() && all[it + 1] == '\n'.code.toByte() }
            val info = all.decodeToString(0, end).lines().associate { it.substringBefore(": ") to it.substringAfter(": ") }
            val file = all.copyOfRange(end + 2, all.size).let { if (info["compressed"] == "zlib") InflaterInputStream(it.inputStream()).readBytes() else it }
            val passphrase = info["passphrase"]
            val fileKey = info["file key"]
            val open = { if (passphrase != null) reader(file, passphrase.encodeToByteArray()) else AgeReader.withFileKey(file, (fileKey ?: "00".repeat(16)).hexToByteArray()) }
            when (val expect = info.getValue("expect")) {
                "success" -> assertEquals(info["payload"], Secrets.sha256(open().all()).toHexString(), path.name)
                // Also a kind of stanza that is not known.
                "no match" -> if (passphrase != null) assertFailsWith<AgeException>(path.name) { open() }.let { assertTrue(it !is AgeException.Damaged, path.name) }
                "header failure", "HMAC failure", "payload failure" -> {
                    val thrown = assertFailsWith<AgeException>(path.name) { open().all() }
                    // Refused for the reason the vector is about, not because of a stanza or cost that is not supported.
                    assertTrue(thrown is AgeException.Damaged || path.name == "scrypt_work_factor_23", "${path.name}: $thrown")
                }
                else -> error("${path.name}: $expect")
            }
            seen.merge(info.getValue("expect"), 1, Int::plus)
        }
        assertTrue(seen.getValue("success") >= 10 && seen.getValue("header failure") >= 25 && seen.getValue("payload failure") >= 15, "$seen")
    }

    @Test
    fun whatIsWrittenOpens() {
        val rnd = Random(1)
        for (n in listOf(0, 1, 65535, 65536, 65537, 131072, 200_000)) {
            val data = rnd.nextBytes(n)
            for (step in listOf(1000, 65536, 300_000)) {
                val r = reader(seal(data, step = step))
                assertEquals(n.toLong(), r.size)
                assertContentEquals(data, r.all(), "$n bytes in steps of $step")
            }
            val r = reader(seal(data))
            repeat(50) {
                val from = rnd.nextInt(n + 1)
                val to = rnd.nextInt(from, n + 1)
                assertContentEquals(data.copyOfRange(from, to), ByteArray(to - from).also { b -> r.read(from.toLong(), b) }, "$from..$to of $n")
            }
        }
        // The work factor that is really used, and never the same file twice.
        val file = seal(byteArrayOf(1), Age.LOG_N)
        assertTrue(" ${Age.LOG_N}\n" in file.decodeToString())
        assertContentEquals(byteArrayOf(1), reader(file).all())
    }

    /** Each random part on its own: one that stays the same would not show in the rest of the file. */
    @Test
    fun everyFileHasItsOwnSaltKeyAndNonce() {
        val files = List(2) { seal(ByteArray(100)) }
        val salts = files.map { it.decodeToString().lines()[1].split(' ')[2] }
        assertTrue(salts[0] != salts[1])
        val nonces = files.map { it.copyOfRange(it.size - 116 - 16, it.size - 116).toHexString() }
        assertTrue(nonces[0] != nonces[1])
        val keys = files.map { Age.Header.parse(it).open(pass).toHexString() }
        assertTrue(keys[0] != keys[1])
    }

    @Test
    fun chunksPastFourGiBHaveTheirOwnNonce() {
        assertEquals("0000000000000000000000" + "00", Age.chunkNonce(0, last = false).toHexString())
        assertEquals("0000000000000000010000" + "01", Age.chunkNonce(65536, last = true).toHexString())
        assertEquals("0000000102030405060708" + "00", Age.chunkNonce(0x0102030405060708, last = false).toHexString())
    }

    @Test
    fun everyChangeAndCutIsFound() {
        val file = seal(ByteArray(300) { it.toByte() })
        for (bit in 0 until file.size * 8) {
            val bad = file.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (1 shl (bit % 8))).toByte() }
            assertFailsWith<AgeException>("bit $bit") { reader(bad).all() }
        }
        for (n in file.indices) assertFailsWith<AgeException>("cut to $n") { reader(file.copyOf(n)).all() }
        assertFailsWith<AgeException.Damaged> { reader(file + 0).all() }
        // Whole chunks missing, swapped, or from the end.
        val long = seal(Random(2).nextBytes(3 * 65536))
        val chunk = 65536 + 16
        val head = long.size - 3 * chunk
        assertFailsWith<AgeException.Damaged> { reader(long.copyOf(head + 2 * chunk)) }
        assertFailsWith<AgeException.Damaged> { reader(long.copyOf(head) + long.copyOfRange(head + chunk, long.size)).all() }
        val swapped = long.copyOf(head) + long.copyOfRange(head + chunk, head + 2 * chunk) + long.copyOfRange(head, head + chunk) + long.copyOfRange(head + 2 * chunk, long.size)
        assertFailsWith<AgeException.Damaged> { reader(swapped).all() }
    }

    @Test
    fun aWrongPassphraseIsToldFromDamage() {
        val file = seal(ByteArray(10))
        assertFailsWith<AgeException.WrongPassphrase> { reader(file, "another one".encodeToByteArray()) }
        assertFailsWith<AgeException.Damaged> { reader(file.copyOf(file.size - 1)) }
        val text = file.decodeToString(0, 80)
        assertTrue(AgeReader.recognizes(file) && !AgeReader.recognizes(byteArrayOf(0x50, 0x4B)))
        // Too costly: refused before anything is computed.
        val costly = text.substringBefore(" 1\n").encodeToByteArray() + " 21\n".encodeToByteArray() + file.copyOfRange(text.indexOf(" 1\n") + 3, file.size)
        assertFailsWith<AgeException.Unsupported> { reader(costly) }
    }

    @Test
    fun linesOfAStanzaHaveAtMost64Characters() {
        fun parse(vararg body: Int) = Age.Header.parse(("age-encryption.org/v1\n-> x\n" + body.joinToString("") { "A".repeat(it) + "\n" } + "--- ${"A".repeat(43)}\n").encodeToByteArray())
        parse(4); parse(64, 0); parse(64, 4)
        assertFailsWith<AgeException.Damaged> { parse(68) }
        assertFailsWith<AgeException.Damaged> { parse(64, 68) }
        assertFailsWith<AgeException.Damaged> { parse(64) }
    }

    @Test
    fun fuzz() {
        val seeds = listOf(seal(ByteArray(0)), seal(ByteArray(300) { it.toByte() }), javaClass.getResource("/age/scrypt_and_x25519")!!.readBytes().let { it.copyOfRange(it.decodeToString().indexOf("age-enc"), it.size) })
        val tokens = listOf("-> scrypt ", "-> X25519 ", "--- ", "---", "\n", " ", "age-encryption.org/v1\n", " 1\n", " 9\n", "A".repeat(64) + "\n", "=", "\r\n").map { it.encodeToByteArray() }
        Fuzz.run(Fuzz.Target("age", seeds, tokens, maxLength = 8192, rejects = { it is AgeException }) { input ->
            // A high work factor is allowed, but would take the time from the rest.
            if (Regex("-> scrypt \\S+ 1\\d\n").containsMatchIn(input.decodeToString())) return@Target "costly"
            "${reader(input).all().size} bytes"
        })
    }
}
