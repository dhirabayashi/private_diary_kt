package diary.lib.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SecurityTest {
    private class FakeClock(var now: Instant = Instant.fromEpochSeconds(1_700_000_000)) : Clock {
        override fun now() = now
        fun advance(d: Duration) { now += d }
    }

    @Test
    fun passwordHashesVerifyAndRecordTheirWorkFactor() {
        val h = PasswordHash.hash("correct horse".toCharArray(), iterations = 1000)
        assertTrue(h.startsWith("pbkdf2-sha256$1000$"), h)
        assertTrue(PasswordHash.verify("correct horse".toCharArray(), h))
        assertFalse(PasswordHash.verify("correct horsf".toCharArray(), h))
        assertFalse(PasswordHash.verify("correct horse".toCharArray(), h.replace("$1000$", "$1001$")))
        assertTrue(PasswordHash.needsRehash(h))
        assertFalse(PasswordHash.needsRehash(h, iterations = 1000))
        for (bad in listOf("", "x", "pbkdf2-sha256$0\$AA\$AA", "pbkdf2-sha256$1000$!!$!!", "sha1$1000\$AA\$AA")) {
            assertFalse(PasswordHash.verify("x".toCharArray(), bad), bad)
        }
        assertTrue(PasswordHash.hash("x".toCharArray(), 1000) != PasswordHash.hash("x".toCharArray(), 1000), "salted")
        // RFC 7914 §11's PBKDF2-HMAC-SHA256 vector ("passwd", "salt", 1 iteration), first 32 bytes.
        val spec = javax.crypto.spec.PBEKeySpec("passwd".toCharArray(), "salt".toByteArray(), 1, 256)
        val dk = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        assertEquals("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc", dk.toHexString())
    }

    // --- sessions ---

    @Test
    fun sessionsEndAfterIdleAndAbsoluteTimeouts() {
        val clock = FakeClock()
        val store = SessionStore(SessionLimits(idle = 10.minutes, absolute = 30.minutes, maxSessions = 3), clock)
        val (id, s) = store.create()
        assertEquals(s, store.find(id))
        assertNull(store.find(id + "x"))
        clock.advance(9.minutes); assertNotNull(store.find(id))
        clock.advance(9.minutes); assertNotNull(store.find(id), "use keeps it alive")
        clock.advance(10.minutes); assertNull(store.find(id), "idle")
        val (id2, _) = store.create()
        repeat(3) { clock.advance(9.minutes); assertNotNull(store.find(id2)) }
        clock.advance(4.minutes); assertNull(store.find(id2), "absolute")
        val ids = (1..5).map { clock.advance(1.seconds); store.create().first }
        assertEquals(3, store.size)
        assertNull(store.find(ids[0])); assertNotNull(store.find(ids[4]))
    }

    @Test
    fun aNewSessionIsNeverTheOneDroppedForTheLimit() {
        // All last seen at the same instant (found by fuzzing): the new one used to be dropped at random.
        val store = SessionStore(SessionLimits(maxSessions = 3), FakeClock())
        repeat(200) {
            val (id, _) = store.create()
            assertNotNull(store.find(id), "session $it right after its login")
            assertEquals(minOf(it + 1, 3), store.size)
        }
    }

    @Test
    fun failuresLockAKeyForAWhile() {
        val clock = FakeClock()
        val l = FailureLimiter(3, window = 10.minutes, lockout = 5.minutes, maxKeys = 4, clock = clock)
        repeat(2) { l.failure("a") }
        assertNull(l.retryAfter("a"))
        l.failure("a")
        assertEquals(5.minutes, l.retryAfter("a"))
        assertNull(l.retryAfter("b"), "other keys are not affected")
        clock.advance(5.minutes)
        assertNull(l.retryAfter("a"))
        repeat(2) { l.failure("a") }
        l.success("a")
        l.failure("a")
        assertNull(l.retryAfter("a"), "success starts over")
        repeat(2) { l.failure("c") }
        clock.advance(11.minutes)
        l.failure("c")
        assertNull(l.retryAfter("c"), "failures outside the window do not count")
        repeat(10) { l.failure("k$it") }
        repeat(3) { l.failure("z") }
        assertNotNull(l.retryAfter("z"), "a new key is still tracked when the table is full")
    }
}
