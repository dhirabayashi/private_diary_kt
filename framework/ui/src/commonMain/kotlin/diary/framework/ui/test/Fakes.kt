package diary.framework.ui.test

import diary.framework.ui.Cancel
import diary.framework.ui.Dialogs
import diary.framework.ui.HttpClient
import diary.framework.ui.HttpRequest
import diary.framework.ui.HttpResult
import diary.framework.ui.MemoryHost
import diary.framework.ui.Navigation
import diary.framework.ui.NetworkException
import diary.framework.ui.Owner
import diary.framework.ui.PLATFORM
import diary.framework.ui.Platform
import diary.framework.ui.Task
import diary.framework.ui.TestEvent
import diary.framework.ui.Timers
import diary.framework.ui.Ui
import diary.framework.ui.provide
import diary.framework.ui.render

/*
 * Test support (PLAN.md 2.5): a whole app runs on these fakes on Node or the JVM. Time moves only
 * when a test advances it, requests wait until the test answers them, and dialogs answer as told.
 */

/** Timers on a virtual clock. */
class FakeTimers : Timers {
    private class Timer(var due: Long, val every: Long?, val f: () -> Unit) { var cancelled = false }

    var now = 0L
        private set
    private val timers = ArrayList<Timer>()

    override fun timeout(ms: Int, f: () -> Unit): Cancel = add(Timer(now + ms, null, f))
    override fun interval(ms: Int, f: () -> Unit): Cancel = add(Timer(now + ms, ms.toLong(), f))

    private fun add(t: Timer): Cancel { timers += t; return Cancel { t.cancelled = true; timers.remove(t) } }

    /** Moves time forward, running every timer that comes due, in order. */
    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val t = timers.filter { !it.cancelled && it.due <= end }.minByOrNull { it.due } ?: break
            now = t.due
            if (t.every != null) t.due += t.every else timers.remove(t)
            t.f()
        }
        now = end
    }

    val active: Int get() = timers.size
}

/** HTTP that records requests and lets the test answer each one when it chooses. */
class FakeHttp : HttpClient {
    class Pending(val request: HttpRequest, val task: Task<HttpResult>) {
        fun respond(status: Int, body: String) = task.succeed(HttpResult(status, body, "application/json"))
        fun failNetwork() = task.fail(NetworkException())
    }

    val requests = ArrayList<Pending>()
    /** Answers requests at once when it returns a response (status to body); otherwise they wait. */
    var auto: ((HttpRequest) -> Pair<Int, String>?)? = null
    var cancelled = 0
        private set

    override fun send(request: HttpRequest): Task<HttpResult> {
        val t = Task.cancellable<HttpResult> { cancelled++ }
        val p = Pending(request, t)
        requests += p
        auto?.invoke(request)?.let { (s, b) -> p.respond(s, b) }
        return t
    }

    /** Requests not answered yet. */
    val open: List<Pending> get() = requests.filter { !it.task.isDone }

    fun last(): Pending = requests.last()
}

/** History in memory. */
class FakeNavigation(start: String = "/") : Navigation {
    val history = mutableListOf(start)
    var index = 0
        private set
    private var pop: ((String) -> Unit)? = null
    private var unloadCheck: (() -> Boolean)? = null

    override val location: String get() = history[index]

    override fun push(location: String) {
        while (history.size > index + 1) history.removeAt(history.size - 1)
        history += location
        index++
    }

    override fun replace(location: String) { history[index] = location }

    override fun back() {
        if (index == 0) return
        index--
        pop?.invoke(history[index])
    }

    override fun onPop(f: (String) -> Unit): Cancel { pop = f; return Cancel { pop = null } }

    override fun warnBeforeUnload(shouldWarn: () -> Boolean): Cancel { unloadCheck = shouldWarn; return Cancel { unloadCheck = null } }

    /** Whether closing the tab now would ask first. */
    val wouldWarnOnClose: Boolean get() = unloadCheck?.invoke() == true
}

/** Confirmations answered from a queue (true when empty), recorded for assertions. */
class FakeDialogs : Dialogs {
    val asked = ArrayList<String>()
    val answers = ArrayDeque<Boolean>()

    override fun confirm(message: String): Boolean {
        asked += message
        return answers.removeFirstOrNull() ?: true
    }
}

/** An app rendered on the fakes, with helpers to find and operate elements. */
class TestApp(start: String = "/", private val epochMillis: Long = 1_710_471_600_000L /* 2024-03-15T03:00:00Z = 12:00 JST */) {
    val host = MemoryHost()
    val root = MemoryHost.Element("body")
    val timers = FakeTimers()
    val http = FakeHttp()
    val navigation = FakeNavigation(start)
    val dialogs = FakeDialogs()
    val platform = Platform(host, timers, http, navigation, dialogs, clock = { epochMillis + timers.now })
    private var owner: Owner? = null

    fun render(app: Ui.() -> Unit): TestApp {
        owner = render(host, root) {
            provide(PLATFORM, platform)
            app()
        }
        return this
    }

    fun dispose() = owner?.dispose()

    val text: String get() = root.text

    fun find(selector: String) = root.find(selector)
    fun first(selector: String) = root.first(selector)

    /** The element whose text is [text] (exactly, ignoring surrounding spaces). */
    fun byText(text: String, selector: String = "*"): MemoryHost.Element =
        root.all().firstOrNull { (selector == "*" || it.matches(selector)) && it.text.trim() == text }
            ?: throw AssertionError("no element with text '$text' in:\n${root.dump()}")

    fun click(e: MemoryHost.Element) = e.dispatch(TestEvent("click"))

    /** Types into an input: sets its value as the browser would, then fires `input`. */
    fun type(e: MemoryHost.Element, value: String) {
        e.properties["value"] = value
        e.dispatch(TestEvent("input", targetValue = value))
    }

    fun submit(form: MemoryHost.Element) = form.dispatch(TestEvent("submit"))
}
