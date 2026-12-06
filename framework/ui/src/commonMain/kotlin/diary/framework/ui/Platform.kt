package diary.framework.ui

/*
 * What the framework needs from the browser besides the document (PLAN.md 2.5). Each has a browser
 * implementation in jsMain and a fake in diary.framework.ui.test, so pages are tested on Node and
 * the JVM: timers that tests advance by hand, HTTP that tests answer, history kept in memory.
 */

/** Stops something that was started (a timer, a request, a listener). */
fun interface Cancel {
    fun cancel()
}

interface Timers {
    fun timeout(ms: Int, f: () -> Unit): Cancel
    fun interval(ms: Int, f: () -> Unit): Cancel
}

class CancelledException : Exception("cancelled")

/**
 * A result that arrives later, single-threaded (PLAN.md 5.9: no coroutine runtime yet). Callbacks
 * run once, in the order they were added; adding one to a finished task runs it at once.
 * [cancel] finishes the task with [CancelledException] and calls the canceller (e.g. aborts a fetch).
 */
class Task<T> {
    private var result: Result<T>? = null
    private var callbacks: MutableList<(Result<T>) -> Unit>? = ArrayList()
    internal var canceller: (() -> Unit)? = null

    val isDone: Boolean get() = result != null

    fun complete(r: Result<T>) {
        if (result != null) return
        result = r
        val cs = callbacks!!
        callbacks = null
        canceller = null
        for (c in cs) c(r)
    }

    fun succeed(v: T) = complete(Result.success(v))
    fun fail(e: Throwable) = complete(Result.failure(e))

    fun onDone(f: (Result<T>) -> Unit): Task<T> {
        val r = result
        if (r != null) f(r) else callbacks!!.add(f)
        return this
    }

    fun onSuccess(f: (T) -> Unit): Task<T> = onDone { r -> r.onSuccess(f) }
    fun onFailure(f: (Throwable) -> Unit): Task<T> = onDone { r -> r.onFailure(f) }

    fun cancel() {
        if (result != null) return
        val c = canceller
        complete(Result.failure(CancelledException()))
        c?.invoke()
    }

    fun <R> map(f: (T) -> R): Task<R> {
        val out = Task<R>()
        out.canceller = { cancel() }
        onDone { r -> out.complete(r.mapCatching(f)) }
        return out
    }

    /** Runs [f] on success and continues with the task it returns. */
    fun <R> then(f: (T) -> Task<R>): Task<R> {
        val out = Task<R>()
        out.canceller = { cancel() }
        onDone { r ->
            r.fold(
                onSuccess = { v ->
                    val next = try { f(v) } catch (e: Throwable) { failed(e) }
                    out.canceller = { next.cancel() }
                    next.onDone { out.complete(it) }
                },
                onFailure = { out.fail(it) },
            )
        }
        return out
    }

    companion object {
        fun <T> succeeded(v: T) = Task<T>().also { it.succeed(v) }
        fun <T> failed(e: Throwable) = Task<T>().also { it.fail(e) }

        /** A task whose cancellation calls [cancel]. */
        fun <T> cancellable(cancel: () -> Unit) = Task<T>().also { it.canceller = cancel }
    }
}

/**
 * A request. [body] is sent as JSON; [form] instead as `multipart/form-data` (files and fields;
 * the browser chooses the boundary).
 */
class HttpRequest(
    val method: String,
    val url: String,
    val body: String? = null,
    val headers: List<Pair<String, String>> = emptyList(),
    val form: List<FormField>? = null,
)

sealed class FormField(val name: String) {
    class Text(name: String, val value: String) : FormField(name)
    class File(name: String, val file: FileRef) : FormField(name)
}

class HttpResult(val status: Int, val body: String, val contentType: String? = null)

/** Sends requests; the task fails only when there is no response at all (network error, cancel). */
fun interface HttpClient {
    fun send(request: HttpRequest): Task<HttpResult>
}

/** The address bar and session history. Locations are `path?query`. */
interface Navigation {
    val location: String
    fun push(location: String)
    fun replace(location: String)
    fun back()
    /** Called when the user moves through history (back/forward), with the new location. */
    fun onPop(f: (String) -> Unit): Cancel
    /**
     * Closing or reloading the tab asks first whenever [shouldWarn] returns true at that moment (the
     * browser shows its own text).
     */
    fun warnBeforeUnload(shouldWarn: () -> Boolean): Cancel
}

fun interface Dialogs {
    /** A yes/no question; true when the user agreed. */
    fun confirm(message: String): Boolean
}

/** The services a running app uses, provided to all components through [PLATFORM]. */
class Platform(
    val host: Host,
    val timers: Timers,
    val http: HttpClient,
    val navigation: Navigation,
    val dialogs: Dialogs,
    /** Milliseconds since the Unix epoch. */
    val clock: () -> Long,
)

val PLATFORM = ContextKey<Platform>("platform")

fun platform(): Platform = inject(PLATFORM)

/** A timer owned by the current component: it stops when the component goes. */
fun interval(ms: Int, f: () -> Unit) {
    val c = platform().timers.interval(ms, f)
    onCleanup { c.cancel() }
}

fun timeout(ms: Int, f: () -> Unit) {
    val c = platform().timers.timeout(ms, f)
    onCleanup { c.cancel() }
}
