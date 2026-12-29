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

    private val small = PasswordHash.Cost(32, 1, 2)

    @Test
    fun passwordHashesVerifyAndRecordTheirCost() {
        val h = PasswordHash.hash("correct horse".toCharArray(), small)
        assertTrue(h.startsWith("\$argon2id\$v=19\$m=32,t=1,p=2\$"), h)
        assertTrue(PasswordHash.verify("correct horse".toCharArray(), h))
        assertFalse(PasswordHash.verify("correct horsf".toCharArray(), h))
        assertFalse(PasswordHash.verify("correct horse".toCharArray(), h.replace("t=1", "t=2")))
        assertTrue(PasswordHash.needsRehash(h))
        assertFalse(PasswordHash.needsRehash(h, small))
        assertFalse(PasswordHash.needsRehash(PasswordHash.hash("x".toCharArray())))
        assertTrue(PasswordHash.hash("x".toCharArray(), small) != PasswordHash.hash("x".toCharArray(), small), "salted")
        val end = h.substringAfter("p=2")
        for (bad in listOf("", "x", "sha1\$1000\$AA\$AA", h.replace("v=19", "v=16"), h.replace("argon2id", "argon2i"), h.dropLast(1), "$h=", "$h\$",
            "\$argon2id\$v=19\$m=32,t=1,p=2\$AAAA\$${h.substringAfterLast('$')}", // a salt of three bytes
            // Damage must not make it compute for hours, or take all memory.
            "\$argon2id\$v=19\$m=2000000,t=1,p=2$end", "\$argon2id\$v=19\$m=32,t=1000,p=2$end", "\$argon2id\$v=19\$m=32,t=1,p=5$end", "\$argon2id\$v=19\$m=32,t=0,p=2$end",
            "\$argon2id\$v=19\$m=32,t=1,p=0$end", "\$argon2id\$v=19\$t=1,m=32,p=2$end", "\$argon2id\$v=19\$m=32,t=1,p=2,x=1$end", "\$argon2id\$v=19\$m=32,t=1$end")) {
            assertFalse(PasswordHash.isWellFormed(bad), bad)
            assertFalse(PasswordHash.verify("correct horse".toCharArray(), bad), bad)
        }
    }

    /** Computed by Bouncy Castle. */
    @Test
    fun hashesOfOtherToolsVerify() {
        val p = org.bouncycastle.crypto.params.Argon2Parameters.Builder(2).withVersion(19).withMemoryAsKB(64).withIterations(2).withParallelism(1).withSalt(ByteArray(16) { 7 }).build()
        val out = ByteArray(32).also { org.bouncycastle.crypto.generators.Argon2BytesGenerator().run { init(p); generateBytes("日記のひみつ".toByteArray(), it) } }
        val b64 = java.util.Base64.getEncoder().withoutPadding()
        assertTrue(PasswordHash.verify("日記のひみつ".toCharArray(), "\$argon2id\$v=19\$m=64,t=2,p=1\$${b64.encodeToString(ByteArray(16) { 7 })}\$${b64.encodeToString(out)}"))
    }

    @Test
    fun hashesOfEarlierVersionsStillVerify() {
        // RFC 7914 §11's PBKDF2-HMAC-SHA256 vector ("passwd", "salt", 1 iteration), first 32 bytes.
        val b64 = java.util.Base64.getEncoder().withoutPadding()
        val old = "pbkdf2-sha256\$1\$${b64.encodeToString("salt".toByteArray())}\$${b64.encodeToString("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc".hexToByteArray())}"
        assertTrue(PasswordHash.verify("passwd".toCharArray(), old))
        assertFalse(PasswordHash.verify("passwe".toCharArray(), old))
        assertTrue(PasswordHash.needsRehash(old))
        for (bad in listOf("pbkdf2-sha256\$0\$AA\$AA", "pbkdf2-sha256\$1000\$!!\$!!", "$old\$")) assertFalse(PasswordHash.verify("x".toCharArray(), bad), bad)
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
