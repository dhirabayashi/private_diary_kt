package diary.lib.security

import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.params.Argon2Parameters
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The functions the app implements itself, against the vectors of their RFCs and against Bouncy Castle. */
class KeyDerivationTest {
    private fun hex(s: String) = s.replace(" ", "")

    @Test
    fun blake2b() {
        // RFC 7693, appendix A.
        assertEquals(
            hex("ba80a53f981c4d0d6a2797b69f12f6e94c212f14685ac4b74b12bb6fdbffa2d17d87c5392aab792dc252d5de4533cc9518d38aa8dbf1925ab92386edd4009923"),
            Blake2b(64).update("abc".encodeToByteArray()).digest().toHexString(),
        )
        val rnd = Random(1)
        for (n in listOf(0, 1, 127, 128, 129, 255, 256, 257, 1000)) for (out in listOf(1, 20, 32, 63, 64)) {
            val data = rnd.nextBytes(n)
            val bc = Blake2bDigest(8 * out).also { it.update(data, 0, n) }
            val want = ByteArray(out).also { bc.doFinal(it, 0) }.toHexString()
            assertEquals(want, Blake2b(out).update(data).digest().toHexString(), "$n bytes to $out")
            val cut = rnd.nextInt(n + 1)
            assertEquals(want, Blake2b(out).update(data.copyOf(cut)).update(data.copyOfRange(cut, n)).digest().toHexString(), "in two parts")
        }
    }

    @Test
    fun argon2id() {
        // RFC 9106, 5.3.
        assertEquals(
            hex("0d 64 0d f5 8d 78 76 6c 08 c0 37 a3 4a 8b 53 c9 d0 1e f0 45 2d 75 b6 5e b5 25 20 e9 6b 01 e6 59"),
            Argon2id.derive(ByteArray(32) { 1 }, ByteArray(16) { 2 }, 32, 3, 4, 32, ByteArray(8) { 3 }, ByteArray(12) { 4 }).toHexString(),
        )
        val rnd = Random(2)
        fun compare(password: ByteArray, salt: ByteArray, memory: Int, passes: Int, lanes: Int, out: Int) {
            val p = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memory).withIterations(passes).withParallelism(lanes).withSalt(salt).build()
            val want = ByteArray(out).also { Argon2BytesGenerator().run { init(p); generateBytes(password, it) } }
            assertEquals(want.toHexString(), Argon2id.derive(password, salt, memory, passes, lanes, out).toHexString(), "m=$memory t=$passes p=$lanes out=$out password=${password.size}")
        }
        repeat(300) {
            val lanes = rnd.nextInt(1, 6)
            // From the least memory to segments of more than 128 blocks, where a second block of addresses is needed.
            val memory = 8 * lanes + if (it % 10 == 0) rnd.nextInt(600 * lanes) else rnd.nextInt(60)
            compare(rnd.nextBytes(rnd.nextInt(200)), rnd.nextBytes(rnd.nextInt(8, 40)), memory, rnd.nextInt(1, 5), lanes, listOf(4, 16, 32, 64, 65, 96, 97, 128, 200).random(rnd))
        }
        compare(ByteArray(0), ByteArray(16), 8, 1, 1, 32)
        PasswordHash.DEFAULT.let { compare("correct horse".encodeToByteArray(), ByteArray(16), it.memoryKiB, it.passes, it.lanes, 32) }
        assertFailsWith<IllegalArgumentException> { Argon2id.derive(ByteArray(1), ByteArray(8), 15, 1, 2, 32) }
    }

    @Test
    fun scrypt() {
        // RFC 7914, 12.
        for ((want, got) in listOf(
            "77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906" to
                Scrypt.derive(ByteArray(0), ByteArray(0), 4, 1, 1, 64),
            "fdbabe1c9d3472007856e7190d01e9fe7c6ad7cbc8237830e77376634b3731622eaf30d92e22a3886ff109279d9830dac727afb94a83ee6d8360cbdfa2cc0640" to
                Scrypt.derive("password".encodeToByteArray(), "NaCl".encodeToByteArray(), 10, 8, 16, 64),
            "7023bdcb3afd7348461c06cd81fd38ebfda8fbba904f8e3ea9b543f6545da1f2d5432955613f0fcf62d49705242a9af9e61e85dc0d651e40dfcf017b45575887" to
                Scrypt.derive("pleaseletmein".encodeToByteArray(), "SodiumChloride".encodeToByteArray(), 14, 8, 1, 64),
        )) assertEquals(want, got.toHexString())
        val rnd = Random(3)
        repeat(200) {
            val password = rnd.nextBytes(rnd.nextInt(1, 200))
            val salt = rnd.nextBytes(rnd.nextInt(40))
            val r = rnd.nextInt(1, 10)
            // Bouncy Castle refuses larger N for r = 1.
            val logN = rnd.nextInt(1, 10)
            val p = rnd.nextInt(1, 4)
            val out = rnd.nextInt(1, 100)
            assertEquals(SCrypt.generate(password, salt, 1 shl logN, r, p, out).toHexString(), Scrypt.derive(password, salt, logN, r, p, out).toHexString(), "N=2^$logN r=$r p=$p")
        }
    }
}
