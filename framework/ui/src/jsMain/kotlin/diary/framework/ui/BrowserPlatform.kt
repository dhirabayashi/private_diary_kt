package diary.framework.ui

import kotlinx.browser.window
import org.w3c.dom.events.Event as DomEvent
import org.w3c.fetch.RequestInit
import org.w3c.fetch.Response

/** The browser's timers, fetch, history and dialogs as a [Platform] (PLAN.md 1.2). */
fun browserPlatform(): Platform =
    Platform(DomHost, BrowserTimers, FetchHttp, HistoryNavigation, Dialogs { window.confirm(it) }, clock = { kotlin.js.Date.now().toLong() })

private object BrowserTimers : Timers {
    override fun timeout(ms: Int, f: () -> Unit): Cancel {
        val id = window.setTimeout({ f() }, ms)
        return Cancel { window.clearTimeout(id) }
    }

    override fun interval(ms: Int, f: () -> Unit): Cancel {
        val id = window.setInterval({ f() }, ms)
        return Cancel { window.clearInterval(id) }
    }
}

/** `fetch` with an AbortController per request: cancelling the task aborts the request. */
private object FetchHttp : HttpClient {
    override fun send(request: HttpRequest): Task<HttpResult> {
        val controller = js("new AbortController()")
        val task = Task.cancellable<HttpResult> { controller.abort() }
        val headers = js("({})")
        for ((k, v) in request.headers) headers[k] = v
        val body: dynamic = when {
            request.form != null -> {
                // FormData: the browser writes the multipart body and its Content-Type with the boundary.
                val fd = js("new FormData()")
                for (f in request.form) when (f) {
                    is FormField.Text -> fd.append(f.name, f.value)
                    is FormField.File -> fd.append(f.name, f.file.native, f.file.name)
                }
                fd
            }
            request.body != null -> { headers["Content-Type"] = "application/json"; request.body }
            else -> null
        }
        val init = RequestInit(method = request.method, headers = headers, body = body)
        init.asDynamic().signal = controller.signal
        // The app's own origin only; credentials (the session cookie, from S1) go with same-origin requests.
        init.asDynamic().credentials = "same-origin"
        // The outcome goes to the task; the promises the chain returns are not needed.
        val _ = window.fetch(request.url, init).then(
            onFulfilled = { res: Response ->
                res.text().then(
                    onFulfilled = { text -> task.succeed(HttpResult(res.status.toInt(), text, res.headers.get("Content-Type"))) },
                    onRejected = { e -> task.fail(NetworkException(e)) },
                )
            },
            // A TypeError of the browser, which is not a Kotlin Exception.
            onRejected = { e -> task.fail(NetworkException(e)) },
        )
        return task
    }
}

private object HistoryNavigation : Navigation {
    override val location: String get() = window.location.pathname + window.location.search

    override fun push(location: String) {
        window.history.pushState(null, "", location)
        window.scrollTo(0.0, 0.0)
    }

    override fun replace(location: String) = window.history.replaceState(null, "", location)

    override fun back() = window.history.back()

    override fun onPop(f: (String) -> Unit): Cancel {
        val listener: (DomEvent) -> Unit = { f(location) }
        window.addEventListener("popstate", listener)
        return Cancel { window.removeEventListener("popstate", listener) }
    }

    override fun warnBeforeUnload(shouldWarn: () -> Boolean): Cancel {
        val listener: (DomEvent) -> Unit = { e ->
            if (shouldWarn()) {
                e.preventDefault()
                e.asDynamic().returnValue = "" // older browsers need this to show the prompt
            }
        }
        window.addEventListener("beforeunload", listener)
        return Cancel { window.removeEventListener("beforeunload", listener) }
    }
}
