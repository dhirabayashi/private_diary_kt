package diary.lib.security

import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

data class SessionLimits(
    /** A session ends after this long without a request. */
    val idle: Duration = 30.minutes,
    /** A session ends this long after the login, however active. */
    val absolute: Duration = 12.hours,
    /** The oldest sessions are dropped beyond this many. */
    val maxSessions: Int = 64,
)

/** A logged-in session. Its ID exists only in the cookie; the store keeps the ID's SHA-256. */
class Session internal constructor(internal val key: String, val csrfToken: String, val createdAt: Instant) {
    @Volatile var lastSeen: Instant = createdAt
        internal set
}

/**
 * Sessions in memory (PLAN.md S1): random 256-bit IDs, idle and absolute timeouts. A restart (or a
 * password change, which needs one) ends every session.
 */
class SessionStore(private val limits: SessionLimits = SessionLimits(), private val clock: Clock = Clock.System) {
    private val sessions = ConcurrentHashMap<String, Session>()

    val size: Int get() = sessions.size

    /** A new session and the ID to put in the cookie. */
    fun create(): Pair<String, Session> {
        val id = Secrets.token()
        val key = Secrets.sha256Hex(id)
        val s = Session(key, Secrets.token(), clock.now())
        sessions[key] = s
        prune(keep = s)
        return id to s
    }

    /** The live session for a cookie's [id], marked as used now; null if unknown or expired. */
    fun find(id: String): Session? {
        val key = Secrets.sha256Hex(id)
        val s = sessions[key] ?: return null
        val now = clock.now()
        if (expired(s, now)) {
            sessions.remove(key)
            return null
        }
        s.lastSeen = now
        return s
    }

    fun remove(session: Session) { sessions.remove(session.key) }

    fun clear() = sessions.clear()

    private fun expired(s: Session, now: Instant) = now - s.lastSeen >= limits.idle || now - s.createdAt >= limits.absolute

    /** Drops expired sessions, then the least recently used beyond the limit, never [keep] (just made). */
    private fun prune(keep: Session) {
        val now = clock.now()
        sessions.values.filter { expired(it, now) }.forEach { sessions.remove(it.key) }
        val excess = sessions.size - limits.maxSessions
        // Without the exclusion, a session last seen at the same instant could push out the new one.
        if (excess > 0) sessions.values.filter { it !== keep }.sortedBy { it.lastSeen }.take(excess).forEach { sessions.remove(it.key) }
    }
}
