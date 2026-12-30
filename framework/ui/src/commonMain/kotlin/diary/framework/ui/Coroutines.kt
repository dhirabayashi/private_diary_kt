package diary.framework.ui

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.startCoroutine
import kotlin.coroutines.suspendCoroutine

/*
 * Coroutines for the screen (PLAN.md 2.5, M9-9), on the stdlib's kotlin.coroutines alone: steps that
 * wait for a [Task] are written top to bottom instead of in callbacks.
 *
 * There is no dispatcher and no queue. [Scope.launch] runs its block at once up to the first wait,
 * and a wait ends right where its task is completed, so things happen in the same order as with
 * callbacks, and tests need nothing beyond the fake timers and HTTP.
 */

/**
 * Runs coroutines and cancels those still running when its owner goes. Take one while a component
 * is built ([scope], [appScope]): event handlers have no current component.
 */
class Scope internal constructor(owner: Owner) {
    private val jobs = LinkedHashSet<Job>()

    /** False once the component is gone. */
    var active = !owner.disposed
        private set

    /** Coroutines that have not ended (for tests). */
    internal val running: Int get() = jobs.size

    init {
        owner.addCleanup {
            active = false
            // All are marked first: what one does in its `finally` must not let another go on.
            for (j in jobs) j.cancelled = true
            runAll(jobs.toList()) { it.cancel() }
        }
    }

    /**
     * Starts [block]; does nothing once the component is gone. Inside, signals are read without
     * subscribing, and there is no current component (no `onCleanup`, `inject`, …). Do not create effects or
     * memos here: nothing would ever end them.
     *
     * An exception [block] does not catch is thrown to whoever ran it: the caller here before the
     * first wait, the one completing the awaited task after it. Cancellation ends it quietly.
     */
    fun launch(block: suspend () -> Unit) {
        if (!active) return
        val job = Job { jobs -= it }
        jobs += job
        detached { block.startCoroutine(job) }
    }
}

/** One launched coroutine: the element of its context that [await] finds, and its completion. */
private class Job(private val onEnd: (Job) -> Unit) : AbstractCoroutineContextElement(Job), Continuation<Unit> {
    companion object Key : CoroutineContext.Key<Job>

    override val context: CoroutineContext get() = this
    var waitingFor: Task<*>? = null
    var cancelled = false

    fun cancel() {
        cancelled = true
        waitingFor?.cancel()
    }

    override fun resumeWith(result: Result<Unit>) {
        onEnd(this)
        result.onFailure { if (it !is CancelledException) throw it }
    }
}

/** Runs [fn] outside of any component or computation, whoever the caller is. */
private fun <T> detached(fn: () -> T): T {
    val prevOwner = Reactive.owner
    val prevObserver = Reactive.observer
    Reactive.owner = null
    Reactive.observer = null
    try {
        return fn()
    } finally {
        Reactive.owner = prevOwner
        Reactive.observer = prevObserver
    }
}

/** A scope that ends with the current component: for work nobody needs after leaving the screen. */
fun scope(): Scope = Scope(currentOwner() ?: error("scope outside of an owner"))

private val APP_SCOPE = ContextKey<Scope>("app scope")

/**
 * The scope of the whole app: for changes that must be followed to their end even when the user
 * leaves the page meanwhile (caches to refresh, a result to report).
 */
fun appScope(): Scope {
    var root = currentOwner() ?: error("appScope outside of an owner")
    while (true) root = root.parent ?: break
    return root.lookup(APP_SCOPE) ?: Scope(root).also { root.provide(APP_SCOPE, it) }
}

/**
 * Waits for the task: returns its value or throws its failure. Only inside [Scope.launch]. When the
 * coroutine is cancelled the task is cancelled too (even if others wait for it), and this throws
 * [CancelledException], as does every later wait. The task has already been started by then: in
 * `api.save().await()` the request is sent even when the coroutine was cancelled before.
 */
suspend fun <T> Task<T>.await(): T {
    val job = coroutineContext[Job] ?: error("await outside of Scope.launch")
    if (job.cancelled) throw CancelledException()
    return suspendCoroutine { c ->
        job.waitingFor = this
        onDone { r ->
            job.waitingFor = null
            // Another callback of the same task may have removed the component just before this one.
            detached { if (job.cancelled) c.resumeWithException(CancelledException()) else c.resumeWith(r) }
        }
    }
}
