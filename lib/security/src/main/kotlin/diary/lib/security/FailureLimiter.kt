package diary.lib.security

import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Counts failures per key (PLAN.md S1: login attempts): [maxFailures] within [window] lock the key
 * for [lockout]. Success clears the key. At most [maxKeys] keys are kept (expired ones go first,
 * then the oldest), so a flood of addresses cannot grow memory without bound.
 */
class FailureLimiter(
    private val maxFailures: Int,
    private val window: Duration,
    private val lockout: Duration,
    private val maxKeys: Int = 10_000,
    private val clock: Clock = Clock.System,
) {
    private class Entry(var windowStart: Instant, var failures: Int, var lockedUntil: Instant?)

    private val entries = LinkedHashMap<String, Entry>()

    /** How long [key] must still wait; null when it may try. */
    @Synchronized
    fun retryAfter(key: String): Duration? {
        val e = entries[key] ?: return null
        val until = e.lockedUntil ?: return null
        val left = until - clock.now()
        return if (left > Duration.ZERO) left else { e.lockedUntil = null; null }
    }

    @Synchronized
    fun failure(key: String) {
        val now = clock.now()
        val e = entries.getOrPut(key) { prune(now); Entry(now, 0, null) }
        if (now - e.windowStart >= window) { e.windowStart = now; e.failures = 0 }
        e.failures++
        if (e.failures >= maxFailures) {
            e.lockedUntil = now + lockout
            e.failures = 0
            e.windowStart = now
        }
    }

    @Synchronized
    fun success(key: String) { entries.remove(key) }

    private fun prune(now: Instant) {
        if (entries.size < maxKeys) return
        entries.entries.removeAll { (_, e) -> (e.lockedUntil == null || e.lockedUntil!! <= now) && now - e.windowStart >= window }
        val it = entries.entries.iterator()
        while (entries.size >= maxKeys && it.hasNext()) { val _ = it.next(); it.remove() }
    }
}
