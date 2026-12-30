package diary.framework.ui

/*
 * State (PLAN.md 2.5): signals, derived values (memos) and effects, with ownership for cleanup.
 *
 * Propagation is push-then-pull: writing a signal marks its direct observers DIRTY and everything
 * further down CHECK; an observer in CHECK first brings its sources up to date and re-runs only if
 * one of them really changed. So an effect runs at most once per change, never sees a half-updated
 * state, and does not run when a memo it reads recomputes to the same value.
 *
 * Single-threaded, like the browser: everything runs on the caller's thread.
 */

/**
 * Runs [f] on every item even when some throw, then throws the first exception: one faulty cleanup
 * or callback must not keep the others from running.
 */
internal fun <T> runAll(items: List<T>, f: (T) -> Unit) {
    var first: Throwable? = null
    for (i in items) {
        try { f(i) } catch (e: Throwable) { if (first == null) first = e else first.addSuppressed(e) }
    }
    first?.let { throw it }
}

/** Something computations can depend on. */
internal interface Source {
    val observers: MutableSet<Computation>
    /** Brings the value up to date (memos); a plain signal is always current. */
    fun refresh() = Unit
}

class ContextKey<T : Any>(val name: String) {
    override fun toString() = name
}

/**
 * Owns computations, child owners, cleanups and context values. Disposing an owner disposes all it
 * owns: this is how a component's timers, listeners and requests end when it leaves the screen.
 */
open class Owner internal constructor(internal val parent: Owner?) {
    private var children: MutableList<Owner>? = null
    private var cleanups: MutableList<() -> Unit>? = null
    private var context: MutableMap<ContextKey<*>, Any>? = null
    var disposed = false
        private set

    init {
        parent?.let { p -> (p.children ?: ArrayList<Owner>().also { p.children = it }) += this }
    }

    internal fun addCleanup(f: () -> Unit) {
        (cleanups ?: ArrayList<() -> Unit>().also { cleanups = it }) += f
    }

    internal fun <T : Any> provide(key: ContextKey<T>, value: T) {
        (context ?: HashMap<ContextKey<*>, Any>().also { context = it })[key] = value
    }

    @Suppress("UNCHECKED_CAST")
    internal fun <T : Any> lookup(key: ContextKey<T>): T? = (context?.get(key) as T?) ?: parent?.lookup(key)

    /** Disposes what this owner owns but keeps the owner usable (before a computation re-runs). */
    internal fun clean() {
        try {
            children?.let { cs -> children = null; runAll(cs.asReversed()) { it.dispose() } }
        } finally {
            cleanups?.let { cs -> cleanups = null; runAll(cs.asReversed()) { it() } }
        }
    }

    open fun dispose() {
        if (disposed) return
        disposed = true
        try {
            clean()
        } finally {
            parent?.children?.remove(this)
            onDispose()
        }
    }

    internal open fun onDispose() = Unit
}

internal enum class State { CLEAN, CHECK, DIRTY }

/** A memo or an effect: re-runs its function when what it read changes. */
abstract class Computation internal constructor(parent: Owner?) : Owner(parent) {
    internal val sources = ArrayList<Source>()
    internal var state = State.DIRTY

    internal abstract fun execute()

    /** Marks this computation; memos pass CHECK on to their observers, effects queue themselves. */
    internal abstract fun mark(s: State)

    internal fun run() {
        clean()
        for (s in sources) s.observers.remove(this)
        sources.clear()
        val prevObserver = Reactive.observer
        val prevOwner = Reactive.owner
        Reactive.observer = this
        Reactive.owner = this
        // Clean before running: a write to something already read during the run marks it again.
        state = State.CLEAN
        Reactive.runDepth++
        try {
            execute()
        } finally {
            Reactive.observer = prevObserver
            Reactive.owner = prevOwner
            Reactive.runDepth--
        }
        Reactive.flush()
    }

    internal fun updateIfNecessary() {
        if (state == State.CHECK) {
            try {
                for (s in sources.toList()) {
                    s.refresh()
                    if (state == State.DIRTY) break
                }
            } catch (t: Throwable) {
                // As after a failure in run(): the next change must reach this computation again.
                state = State.CLEAN
                throw t
            }
        }
        if (state == State.DIRTY) run() else state = State.CLEAN
    }

    override fun onDispose() {
        for (s in sources) s.observers.remove(this)
        sources.clear()
        Reactive.pending.remove(this)
    }
}

internal object Reactive {
    var observer: Computation? = null
    var owner: Owner? = null
    var batchDepth = 0
    /** Computations running now; effects queued meanwhile run when the outermost one ends. */
    var runDepth = 0
    val pending = LinkedHashSet<Computation>()
    private var flushing = false

    fun track(s: Source) {
        val o = observer ?: return
        if (s.observers.add(o)) o.sources += s
    }

    fun flush() {
        if (batchDepth > 0 || runDepth > 0 || flushing) return
        flushing = true
        // An effect that throws does not keep the others from running; the first exception is thrown at the end.
        var first: Throwable? = null
        try {
            var rounds = 0
            while (pending.isNotEmpty()) {
                if (++rounds > 100_000) {
                    pending.clear()
                    error("effects keep changing the signals they depend on (an update loop)")
                }
                val e = pending.first()
                pending.remove(e)
                try {
                    if (!e.disposed) e.updateIfNecessary()
                } catch (t: Throwable) {
                    if (first == null) first = t else first.addSuppressed(t)
                }
            }
        } finally {
            flushing = false
        }
        first?.let { throw it }
    }
}

/** A value that can be read reactively: reading it inside a computation subscribes to it. */
interface ReadSignal<T> {
    operator fun invoke(): T
    /** Reads without subscribing. */
    fun peek(): T
}

/** A writable value. Setting an equal value (by `==`) does nothing. */
class Signal<T> internal constructor(private var value: T) : ReadSignal<T>, Source {
    override val observers: MutableSet<Computation> = LinkedHashSet()

    override fun invoke(): T {
        Reactive.track(this)
        return value
    }

    override fun peek(): T = value

    fun set(v: T) {
        if (v == value) return
        value = v
        for (o in observers.toList()) o.mark(State.DIRTY)
        Reactive.flush()
    }

    fun update(f: (T) -> T) = set(f(value))
}

private class Memo<T>(parent: Owner?, private val fn: () -> T) : Computation(parent), ReadSignal<T>, Source {
    override val observers: MutableSet<Computation> = LinkedHashSet()
    private var value: T? = null
    private var initialized = false

    override fun execute() {
        val v = fn()
        if (!initialized || v != value) {
            value = v
            initialized = true
            for (o in observers) o.state = State.DIRTY
        }
    }

    override fun mark(s: State) {
        if (state >= s) return
        state = s
        for (o in observers.toList()) o.mark(State.CHECK)
    }

    override fun refresh() = updateIfNecessary()

    @Suppress("UNCHECKED_CAST")
    override fun invoke(): T {
        if (disposed) return value as T
        updateIfNecessary()
        Reactive.track(this)
        return value as T
    }

    @Suppress("UNCHECKED_CAST")
    override fun peek(): T {
        updateIfNecessary()
        return value as T
    }
}

private class Effect(parent: Owner?, private val fn: () -> Unit) : Computation(parent) {
    override fun execute() = fn()

    override fun mark(s: State) {
        if (state >= s) return
        val wasClean = state == State.CLEAN
        state = s
        if (wasClean) Reactive.pending += this
    }
}

fun <T> signal(initial: T): Signal<T> = Signal(initial)

/** A derived value, recomputed when what it reads changes, and only when read. */
fun <T> memo(fn: () -> T): ReadSignal<T> = Memo(Reactive.owner, fn)

/** Runs [fn] now and again whenever what it read changes. Owned by the current owner. */
fun effect(fn: () -> Unit) {
    val e = Effect(Reactive.owner, fn)
    e.run()
}

/** Runs [fn] when the current owner is disposed or its computation re-runs. */
fun onCleanup(fn: () -> Unit) {
    val o = Reactive.owner ?: error("onCleanup outside of an owner")
    o.addCleanup(fn)
}

/** Applies several writes, then runs the affected effects once. */
fun <T> batch(fn: () -> T): T {
    Reactive.batchDepth++
    try {
        return fn()
    } finally {
        Reactive.batchDepth--
        Reactive.flush()
    }
}

/** Reads inside [fn] do not subscribe the current computation. */
fun <T> untrack(fn: () -> T): T {
    val prev = Reactive.observer
    Reactive.observer = null
    try {
        return fn()
    } finally {
        Reactive.observer = prev
    }
}

/** A new owner with no parent; dispose it to end everything created inside [fn]. */
fun <T> createRoot(fn: (Owner) -> T): T {
    val root = Owner(null)
    return runWithOwner(root) { fn(root) }
}

/** Runs [fn] with [owner] as the current owner (and no observer). */
fun <T> runWithOwner(owner: Owner, fn: () -> T): T {
    val prevOwner = Reactive.owner
    val prevObserver = Reactive.observer
    Reactive.owner = owner
    Reactive.observer = null
    try {
        return fn()
    } finally {
        Reactive.owner = prevOwner
        Reactive.observer = prevObserver
    }
}

/** A child owner of the current one, for a part of the screen that can be removed on its own. */
fun childOwner(): Owner = Owner(Reactive.owner)

fun currentOwner(): Owner? = Reactive.owner

fun <T : Any> provide(key: ContextKey<T>, value: T) {
    (Reactive.owner ?: error("provide outside of an owner")).provide(key, value)
}

fun <T : Any> inject(key: ContextKey<T>): T =
    Reactive.owner?.lookup(key) ?: error("no $key provided above this component")

fun <T : Any> injectOrNull(key: ContextKey<T>): T? = Reactive.owner?.lookup(key)
