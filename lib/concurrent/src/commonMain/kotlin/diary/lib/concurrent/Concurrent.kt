package diary.lib.concurrent

/**
 * A mutual-exclusion lock (PLAN.md 2.3: the DB's single writer). It is not reentrant and not tied
 * to a thread: whoever holds it may release it. On the JVM it is a `java.util.concurrent`
 * semaphore; on JS, which runs one thread, it only tracks whether it is held.
 */
expect class Lock() {
    fun lock()

    /** Waits up to [timeoutMillis] for the lock. Returns false if it is still held by someone else. */
    fun tryLock(timeoutMillis: Long): Boolean

    fun unlock()
}

inline fun <T> Lock.withLock(block: () -> T): T {
    lock()
    try {
        return block()
    } finally {
        unlock()
    }
}

/** A reference that other threads see as soon as it is set (a volatile field on the JVM). */
expect class AtomicRef<T>(initial: T) {
    fun get(): T
    fun set(value: T)
    fun compareAndSet(expected: T, value: T): Boolean
}
