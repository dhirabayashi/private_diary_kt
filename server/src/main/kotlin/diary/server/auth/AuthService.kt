package diary.server.auth

import diary.framework.data.DataStore
import diary.framework.data.eq
import diary.framework.data.select
import diary.lib.security.FailureLimiter
import diary.lib.security.PasswordHash
import diary.lib.time.DateTime
import diary.server.entries.Credentials
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What a password must be (checked by `diary passwd`). */
object PasswordPolicy {
    const val MIN_LENGTH = 12
    const val MAX_LENGTH = 1024

    /** The problem with [password] in words for the operator, or null when it is acceptable. */
    fun problem(password: CharArray): String? {
        val length = String(password).codePointCount(0, password.size)
        return when {
            length < MIN_LENGTH -> "パスワードは${MIN_LENGTH}文字以上にしてください"
            length > MAX_LENGTH -> "パスワードは${MAX_LENGTH}文字以内にしてください"
            password.any { it.code < 0x20 || it.code == 0x7F } -> "パスワードに制御文字は使えません"
            else -> null
        }
    }
}

/**
 * The one user's password (PLAN.md S1). Login attempts are limited per client address and in total:
 * after [perClientFailures] (or, from everyone together, [globalFailures]) wrong passwords within
 * [window], further attempts wait [lockout]. At most [maxHashing] password checks run at once, since
 * each costs about a third of a second of CPU on purpose.
 */
class AuthService(
    private val store: DataStore,
    private val clock: Clock = Clock.System,
    private val iterations: Int = PasswordHash.ITERATIONS,
    perClientFailures: Int = 5,
    globalFailures: Int = 50,
    window: Duration = 15.minutes,
    lockout: Duration = 15.minutes,
    maxHashing: Int = 2,
) {
    private val perClient = FailureLimiter(perClientFailures, window, lockout, clock = clock)
    private val global = FailureLimiter(globalFailures, window, lockout, clock = clock)
    private val hashing = Semaphore(maxHashing)

    sealed interface Result {
        data object Ok : Result
        data object Wrong : Result
        /** Locked out after too many failures, or ([busy]) too many password checks running already. */
        class TooMany(val retryAfter: Duration, val busy: Boolean = false) : Result
    }

    /** When the password was last set (RFC 3339), or null when there is none. */
    fun passwordSetAt(): String? = store.read { first(Credentials.select(Credentials.updatedAt).where(Credentials.id eq 1L)) { it[Credentials.updatedAt] } }

    fun storedHash(): String? = store.read { first(Credentials.select(Credentials.passwordHash).where(Credentials.id eq 1L)) { it[Credentials.passwordHash] } }

    fun hasPassword(): Boolean = storedHash() != null

    fun setPassword(password: CharArray) {
        val hash = PasswordHash.hash(password, iterations)
        val now = DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339()
        store.transaction {
            val n = update(Credentials, Credentials.id eq 1L) { it[Credentials.passwordHash] = hash; it[Credentials.updatedAt] = now }
            if (n == 0L) insert(Credentials) { it[Credentials.id] = 1L; it[Credentials.passwordHash] = hash; it[Credentials.updatedAt] = now }
        }
    }

    /** The same password with today's iteration count: not a change, so [passwordSetAt] stays. */
    private fun rehash(password: CharArray) {
        val hash = PasswordHash.hash(password, iterations)
        store.transaction { update(Credentials, Credentials.id eq 1L) { it[Credentials.passwordHash] = hash } }
    }

    fun login(password: CharArray, client: String): Result {
        val wait = listOfNotNull(perClient.retryAfter(client), global.retryAfter(GLOBAL)).maxOrNull()
        if (wait != null) return Result.TooMany(wait)
        if (!hashing.tryAcquire(5, TimeUnit.SECONDS)) return Result.TooMany(1.seconds, busy = true)
        val ok = try {
            val hash = storedHash()
            hash != null && PasswordHash.verify(password, hash)
        } finally {
            hashing.release()
        }
        if (!ok) {
            perClient.failure(client)
            global.failure(GLOBAL)
            return Result.Wrong
        }
        perClient.success(client)
        storedHash()?.let { if (PasswordHash.needsRehash(it, iterations)) rehash(password) }
        return Result.Ok
    }

    private companion object {
        const val GLOBAL = "*"
    }
}
