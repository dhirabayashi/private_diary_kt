package diary.lib.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TotpTest {
    // RFC 6238 Appendix B (SHA-1): the 8-digit codes, of which a 6-digit code is the last 6.
    private val secret = "12345678901234567890".encodeToByteArray()
    private val vectors = listOf(59L to "94287082", 1111111109L to "07081804", 1111111111L to "14050471",
        1234567890L to "89005924", 2000000000L to "69279037", 20000000000L to "65353130")

    @Test
    fun rfc6238Vectors() {
        for ((t, code) in vectors) {
            assertEquals(code, Totp.code(secret, Totp.step(t), 8), "t=$t")
            assertEquals(code.takeLast(6), Totp.code(secret, Totp.step(t)), "t=$t")
        }
    }

    @Test
    fun aCodeWorksOnceWithinOneStepOfDrift() {
        val t = 1111111111L
        val now = Totp.step(t)
        val code = Totp.code(secret, now)
        assertEquals(now, Totp.verify(secret, code, t, lastUsed = null))
        assertNull(Totp.verify(secret, code, t, lastUsed = now), "used already (ASVS 5.0 6.5.1)")
        assertEquals(now - 1, Totp.verify(secret, Totp.code(secret, now - 1), t, null), "30 seconds late")
        assertEquals(now + 1, Totp.verify(secret, Totp.code(secret, now + 1), t, null), "30 seconds early")
        assertNull(Totp.verify(secret, Totp.code(secret, now - 2), t, null), "too old")
        assertNull(Totp.verify(secret, Totp.code(secret, now + 2), t, null))
        for (bad in listOf("", "12345", "1234567", "12a456", "１２３４５６")) assertNull(Totp.verify(secret, bad, t, null), bad)
    }

    @Test
    fun base32AsRfc4648() {
        // RFC 4648 section 10, without the padding.
        for ((plain, enc) in listOf("" to "", "f" to "MY", "fo" to "MZXQ", "foo" to "MZXW6", "foob" to "MZXW6YQ", "fooba" to "MZXW6YTB", "foobar" to "MZXW6YTBOI")) {
            assertEquals(enc, Base32.encode(plain.encodeToByteArray()))
            assertContentEquals(plain.encodeToByteArray(), Base32.decode(enc))
        }
        assertContentEquals("foobar".encodeToByteArray(), Base32.decode("mzxw 6ytb oi======"))
        assertNull(Base32.decode("MZXW1"), "1 is not in the alphabet")
        assertNull(Base32.decode("MZ"), "leftover bits set")
        val s = Totp.newSecret()
        assertEquals(20, s.size)
        assertContentEquals(s, Base32.decode(Base32.encode(s)))
    }

    @Test
    fun theUriIsWhatAppsRead() {
        assertEquals("otpauth://totp/Diary:owner?secret=GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ&issuer=Diary&algorithm=SHA1&digits=6&period=30",
            Totp.uri(secret, "Diary", "owner"))
    }
}
