package diary.server.auth

import diary.framework.data.DataStore
import diary.framework.data.eq
import diary.framework.data.select
import diary.lib.security.FailureLimiter
import diary.lib.security.PasswordHash
import diary.lib.security.Base32
import diary.lib.security.Totp
import diary.lib.time.DateTime
import diary.server.entries.Credentials
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a password must be (checked by `diary passwd` and the password change): long enough, no
 * control characters, none of the app's own names in it (ASVS 5.0 6.1.2, 6.2.11), and not one of the
 * common or breached passwords (6.2.4, 6.2.12) in `passwords/common.txt.deflate`.
 */
object PasswordPolicy {
    const val MIN_LENGTH = 12
    const val MAX_LENGTH = 1024

    /** Words a password may not contain, in any case: the names of this app, easy to guess for it. */
    val CONTEXT_WORDS = listOf("diary", "nikki", "日記", "にっき", "ニッキ")

    /** The problem with [password], called [what], in words for the operator, or null when it is acceptable. */
    fun problem(password: CharArray, what: String = "パスワード"): String? {
        val text = String(password)
        val length = text.codePointCount(0, text.length)
        if (length < MIN_LENGTH) return "${what}は${MIN_LENGTH}文字以上にしてください"
        if (length > MAX_LENGTH) return "${what}は${MAX_LENGTH}文字以内にしてください"
        if (password.any { it.code < 0x20 || it.code == 0x7F }) return "${what}に制御文字は使えません"
        val lower = text.lowercase()
        CONTEXT_WORDS.firstOrNull { it in lower }?.let { return "${what}に「$it」を含めないでください（このアプリの名前で、推測されやすい語です）" }
        if (isCommon(lower)) return "よく使われるパスワード（漏えいしたパスワードの一覧にあるもの）は使えません"
        return null
    }

    /**
     * Whether [lower] is on the list. The list (about 1 MB unpacked) is unpacked for each check and
     * not kept: passwords are set rarely, and the server need not hold it.
     */
    fun isCommon(lower: String): Boolean {
        val packed = PasswordPolicy::class.java.getResourceAsStream("/passwords/common.txt.deflate")?.use { it.readAllBytes() }
            ?: error("the password list is missing from the build")
        var pos = 0
        var out = ByteArray(1 shl 21)
        var size = 0
        diary.lib.zip.Inflater({ b, o, l -> if (pos >= packed.size) -1 else minOf(l, packed.size - pos).also { packed.copyInto(b, o, pos, pos + it); pos += it } }, 16L shl 20)
            .inflate { b, o, l ->
                if (size + l > out.size) out = out.copyOf(maxOf(out.size * 2, size + l))
                b.copyInto(out, size, o, o + l)
                size += l
            }
        // One password per line, the first line too: look for the whole line.
        return ("\n" + out.decodeToString(0, size)).contains("\n$lower\n")
    }
}

/**
 * The one user's password (PLAN.md S1). Login attempts are limited per client address and in total:
 * after [perClientFailures] (or, from everyone together, [globalFailures]) wrong passwords within
 * [window], further attempts wait [lockout]. Password checks run one at a time, since each takes a lot
 * of memory (see [PasswordHash.DEFAULT]) and time on purpose.
 */
class AuthService(
    private val store: DataStore,
    private val clock: Clock = Clock.System,
    private val cost: PasswordHash.Cost = PasswordHash.DEFAULT,
    perClientFailures: Int = 5,
    globalFailures: Int = 50,
    window: Duration = 15.minutes,
    lockout: Duration = 15.minutes,
) {
    private val perClient = FailureLimiter(perClientFailures, window, lockout, clock = clock)
    private val global = FailureLimiter(globalFailures, window, lockout, clock = clock)

    /** Held while a password is checked, hashed or changed, and while what depends on it is done. */
    private val passwords = ReentrantLock()

    sealed interface Result {
        data object Ok : Result
        data object Wrong : Result
        /** Locked out after too many failures, or ([busy]) others are waiting for their password check. */
        class TooMany(val retryAfter: Duration, val busy: Boolean = false) : Result
    }

    /** When the password was last set (RFC 3339), or null when there is none. */
    fun passwordSetAt(): String? = store.read { first(Credentials.select(Credentials.updatedAt).where(Credentials.id eq 1L)) { it[Credentials.updatedAt] } }

    fun storedHash(): String? = store.read { first(Credentials.select(Credentials.passwordHash).where(Credentials.id eq 1L)) { it[Credentials.passwordHash] } }

    fun hasPassword(): Boolean = storedHash() != null

    fun setPassword(password: CharArray) = passwords.withLock {
        val hash = PasswordHash.hash(password, cost)
        val now = DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339()
        store.transaction {
            val n = update(Credentials, Credentials.id eq 1L) { it[Credentials.passwordHash] = hash; it[Credentials.updatedAt] = now }
            if (n == 0L) insert(Credentials) { it[Credentials.id] = 1L; it[Credentials.passwordHash] = hash; it[Credentials.updatedAt] = now }
        }
    }

    /** The same password hashed the way it is done today: not a change, so [passwordSetAt] stays. */
    private fun rehash(password: CharArray) {
        val hash = PasswordHash.hash(password, cost)
        store.transaction { update(Credentials, Credentials.id eq 1L) { it[Credentials.passwordHash] = hash } }
    }

    // --- TOTP (ASVS 5.0 6.3.3) ---

    /** The TOTP secret, or null when none is set. */
    fun totpSecret(): ByteArray? = store.read {
        first(Credentials.select(Credentials.totpSecret).where(Credentials.id eq 1L)) { it[Credentials.totpSecret] }
    }?.let { Base32.decode(it) }

    fun hasTotp(): Boolean = totpSecret() != null

    /** When the TOTP secret was last set or removed (RFC 3339), or null if never. */
    fun totpSetAt(): String? = store.read {
        first(Credentials.select(Credentials.totpUpdatedAt).where(Credentials.id eq 1L)) { it[Credentials.totpUpdatedAt] }
    }

    /**
     * Sets the TOTP secret (null: removes it), with [usedStep] the step of the code that confirmed it
     * (so that code cannot log in afterwards). Needs the password to be set first (the row exists).
     */
    fun setTotp(secret: ByteArray?, usedStep: Long? = null) {
        val now = DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339()
        val n = store.transaction {
            update(Credentials, Credentials.id eq 1L) {
                it[Credentials.totpSecret] = secret?.let { s -> Base32.encode(s) }
                it[Credentials.totpLastStep] = usedStep
                it[Credentials.totpUpdatedAt] = now
            }
        }
        check(n == 1L) { "set the password first" }
    }

    /**
     * Uses [code] once (ASVS 5.0 6.5.1): the step it is valid for must be after the last one used.
     * Read and written in one transaction, so two logins with the same code cannot both pass.
     */
    private fun useCode(secret: ByteArray, code: String): Boolean = store.transaction {
        val last = first(Credentials.select(Credentials.totpLastStep).where(Credentials.id eq 1L)) { it[Credentials.totpLastStep] }
        val step = Totp.verify(secret, code, clock.now().epochSeconds, last) ?: return@transaction false
        update(Credentials, Credentials.id eq 1L) { it[Credentials.totpLastStep] = step }
        true
    }

    // --- checks ---

    /**
     * A login: the password, and the TOTP code when one is set. A wrong password and a wrong code give
     * the same [Result.Wrong] and count the same against the limits. The code is checked only after the
     * right password (so a wrong password never uses up a code), which makes that answer some tens of
     * microseconds slower: lost in the password hash (some tenths of a second, varying by milliseconds), and the
     * limits allow far too few attempts to measure it.
     */
    fun login(password: CharArray, client: String, code: String? = null, accepted: () -> Unit = {}): Result = check(password, client, {
        val secret = totpSecret()
        secret == null || (code != null && useCode(secret, code))
    }, accepted)

    /**
     * The password again, for a change that needs it (ASVS 5.0 7.5.2: at least one factor; 6.2.3),
     * under the same limits as logins.
     */
    fun verifyPassword(password: CharArray, client: String, accepted: () -> Unit = {}): Result = check(password, client, { true }, accepted)

    /**
     * Runs [accepted] if the password is right, before anyone can change it: a session made there with
     * an old password is one that the change then ends.
     */
    private fun check(password: CharArray, client: String, second: () -> Boolean, accepted: () -> Unit): Result {
        locked(client)?.let { return it }
        if (!passwords.tryLock(5, TimeUnit.SECONDS)) return Result.TooMany(1.seconds, busy = true)
        try {
            // Those who waited here have to stop too when the ones before them used up the attempts.
            locked(client)?.let { return it }
            val hash = storedHash()
            if (hash == null || !PasswordHash.verify(password, hash) || !second()) {
                perClient.failure(client)
                global.failure(GLOBAL)
                return Result.Wrong
            }
            perClient.success(client)
            if (PasswordHash.needsRehash(hash, cost)) rehash(password)
            accepted()
            return Result.Ok
        } finally {
            passwords.unlock()
        }
    }

    private fun locked(client: String): Result.TooMany? =
        listOfNotNull(perClient.retryAfter(client), global.retryAfter(GLOBAL)).maxOrNull()?.let { Result.TooMany(it) }

    private companion object {
        const val GLOBAL = "*"
    }
}
