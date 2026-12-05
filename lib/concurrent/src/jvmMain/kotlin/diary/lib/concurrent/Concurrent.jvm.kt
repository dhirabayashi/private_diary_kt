package diary.lib.concurrent

import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

// A semaphore rather than ReentrantLock: the DB's write lock belongs to a connection, not a thread,
// so a second connection on the same thread must wait (or time out) instead of re-entering.
actual class Lock actual constructor() {
    private val permits = Semaphore(1)

    actual fun lock() = permits.acquire()

    actual fun tryLock(timeoutMillis: Long): Boolean = permits.tryAcquire(timeoutMillis, TimeUnit.MILLISECONDS)

    actual fun unlock() = permits.release()
}

actual class AtomicRef<T> actual constructor(initial: T) {
    private val ref = AtomicReference(initial)

    actual fun get(): T = ref.get()

    actual fun set(value: T) = ref.set(value)

    actual fun compareAndSet(expected: T, value: T): Boolean = ref.compareAndSet(expected, value)
}
