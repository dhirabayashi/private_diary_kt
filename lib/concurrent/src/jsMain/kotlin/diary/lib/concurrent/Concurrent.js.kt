package diary.lib.concurrent

// JS runs one thread: a held lock can never be released while someone waits for it, so waiting is
// pointless and tryLock answers at once.
actual class Lock actual constructor() {
    private var held = false

    actual fun lock() {
        check(!held) { "lock is already held (it is not reentrant)" }
        held = true
    }

    actual fun tryLock(timeoutMillis: Long): Boolean {
        if (held) return false
        held = true
        return true
    }

    actual fun unlock() {
        check(held) { "unlock without lock" }
        held = false
    }
}

actual class AtomicRef<T> actual constructor(initial: T) {
    private var value = initial

    actual fun get(): T = value

    actual fun set(value: T) {
        this.value = value
    }

    actual fun compareAndSet(expected: T, value: T): Boolean {
        if (this.value !== expected) return false
        this.value = value
        return true
    }
}
