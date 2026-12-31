package diary.framework.ui

import diary.framework.ui.test.TestApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppFrameworkTest {
    private fun app(start: String = "/", extra: Ui.(Router) -> Unit = {}): Pair<TestApp, Router> {
        val t = TestApp(start)
        lateinit var router: Router
        var builds = 0
        t.render {
            router = Router(t.navigation, t.dialogs, listOf(
                Route("/") { p { text("top") }; link("/2024-03-15", cls("go")) { text("go") } },
                Route("/search") { builds++; p { text { "q=" + (router().query("q") ?: "") } }; p(cls("builds")) { text("$builds") } },
                Route("/boom") { p { text("half") }; error("broken page") },
                Route("/:date") { params -> p { text("day " + params.getValue("date")) } },
                Route("/:date/edit") { params ->
                    val dirty = signal(true)
                    router().guardLeave { if (dirty()) "未保存の変更があります" else null }
                    p { text("edit " + params.getValue("date")) }
                    button(cls("save"), on("click") { dirty.set(false) }) { text("save") }
                },
            ))
            routes(router, notFound = { p { text("not found") } }, error = { e -> p { text("error: " + e.message) } })
            extra(router)
        }
        return t to router
    }

    @Test
    fun routesMatchAndLinksNavigate() {
        val (t, r) = app()
        assertEquals("topgo", t.text)
        val a = t.first("a.go")
        assertEquals("/2024-03-15", a.attributes["href"])
        val modifiedClick = TestEvent("click")
        t.click(a)
        assertEquals("day 2024-03-15", t.text)
        assertEquals(listOf("/", "/2024-03-15"), t.navigation.history)
        r.navigate("/2024-03-15/edit")
        assertEquals("edit 2024-03-15save", t.text)
        r.navigate("/nope/x/y")
        assertEquals("not found", t.text)
        assertFalse(modifiedClick.defaultPrevented)
    }

    @Test
    fun queryChangesUpdateThePageWithoutRebuildingIt() {
        val (t, r) = app("/search?q=a")
        assertEquals("q=a1", t.text)
        r.navigate("/search?q=%E6%97%A5%E8%A8%98")
        assertEquals("q=日記1", t.text)
        r.navigate("/search?q=x+y")
        assertEquals("q=x y1", t.text)
    }

    @Test
    fun aThrowingPageShowsTheErrorScreen() {
        val (t, r) = app()
        r.navigate("/boom")
        assertEquals("error: broken page", t.text)
        r.navigate("/")
        assertEquals("topgo", t.text)
    }

    @Test
    fun leavingIsGuarded() {
        val (t, r) = app("/2024-03-15/edit")
        assertTrue(t.navigation.wouldWarnOnClose)
        t.dialogs.answers += false
        r.navigate("/")
        assertEquals(listOf("未保存の変更があります"), t.dialogs.asked)
        assertTrue(t.text.startsWith("edit"), "stayed")
        t.dialogs.answers += true
        r.navigate("/")
        assertEquals("topgo", t.text)
        assertFalse(t.navigation.wouldWarnOnClose, "the guard went with the page")
    }

    @Test
    fun theBackButtonIsGuardedToo() {
        val (t, r) = app("/")
        r.navigate("/2024-03-15/edit")
        t.dialogs.answers += false
        t.navigation.back()
        assertTrue(t.text.startsWith("edit"))
        assertEquals("/2024-03-15/edit", t.navigation.location, "the page we stay on is current in history again")
        t.click(t.first("button.save"))
        t.navigation.back()
        assertEquals("topgo", t.text)
        assertEquals(1, t.dialogs.asked.size, "no question once saved")
    }

    @Test
    fun queriesAreCachedSharedAndInvalidated() {
        val t = TestApp()
        val client = QueryClient(now = { t.timers.now })
        val page = signal(1)
        val shown = signal(true)
        t.render {
            provide(QUERY_CLIENT, client)
            fun list() = client.query({ listOf("entries", page()) }) { k -> t.http.send(HttpRequest("GET", "/api/entries?page=${k[1]}")).map { it.body } }
            show({ shown() }) {
                val a = list()
                val b = list()
                p(cls("a")) { text { if (a.loading()) "loading" else a.data() ?: "-" } }
                p(cls("b")) { text { b.data() ?: "-" } }
            }
        }
        assertEquals(1, t.http.requests.size, "two components, one request")
        assertEquals("loading-", t.text)
        t.http.last().respond(200, "page1")
        assertEquals("page1page1", t.text)

        page.set(2)
        assertEquals(2, t.http.requests.size)
        t.http.last().respond(200, "page2")
        page.set(1)
        assertEquals("page1page1", t.text)
        assertEquals(2, t.http.requests.size, "page 1 is still fresh")

        // Leaving and coming back within the fresh time uses the cache; after it, fetches again.
        shown.set(false); shown.set(true)
        assertEquals(2, t.http.requests.size)
        t.timers.advance(31_000)
        shown.set(false); shown.set(true)
        assertEquals(3, t.http.requests.size)
        assertEquals("page1page1", t.text, "old data stays while refetching")
        t.http.last().respond(200, "page1b")

        client.invalidate(listOf("entries"))
        assertEquals(4, t.http.requests.size, "invalidated and on screen: fetched now")
        assertEquals("/api/entries?page=1", t.http.last().request.url)
        t.http.last().respond(500, "x")
        assertEquals("x", t.first("p.b").text)
    }

    @Test
    fun timeAloneNeverRefetches() {
        val t = TestApp()
        val client = QueryClient(now = { t.timers.now })
        t.render {
            val q = client.query({ listOf("e") }) { t.http.send(HttpRequest("GET", "/e")).map { it.body } }
            p { text { q.data() ?: "" } }
        }
        t.http.last().respond(200, "v")
        t.timers.advance(10 * 60_000)
        assertEquals(1, t.http.requests.size, "no background or focus refetch (PLAN.md 2.5)")
    }

    @Test
    fun formsValidateBindAndSubmitOnce() {
        val t = TestApp()
        val body = Field("") { if (it.isBlank()) "本文を入力してください" else null }
        lateinit var state: FormState
        var submits = 0
        var pending: Task<Unit>? = null
        t.render {
            state = FormState(body)
            form({ state.submit { submits++; Task<Unit>().also { pending = it }.await() } }) {
                textarea(bind(body))
                p(cls("err")) { text { body.error() ?: "" } }
                button(prop("disabled") { state.submitting() }) { text("送信") }
            }
        }
        val form = t.first("form")
        t.submit(form)
        assertEquals("本文を入力してください", t.first("p.err").text)
        assertEquals(0, submits)
        t.type(t.first("textarea"), "書いた")
        assertEquals("", t.first("p.err").text, "editing clears the message")
        assertEquals("書いた", body.value.peek())
        t.submit(form); t.submit(form)
        assertEquals(1, submits, "no second submit while one is running")
        assertEquals(true, t.first("button").properties["disabled"])
        pending!!.succeed(Unit)
        assertEquals(false, t.first("button").properties["disabled"])
        body.set("外から")
        assertEquals("外から", t.first("textarea").properties["value"])
    }

    @Test
    fun timersStopWithTheirComponent() {
        val t = TestApp()
        val on = signal(true)
        var ticks = 0
        t.render { show({ on() }) { interval(1000) { ticks++ } } }
        t.timers.advance(3500)
        on.set(false)
        t.timers.advance(5000)
        assertEquals(3, ticks)
        assertEquals(0, t.timers.active)
    }

    @Test
    fun onlyHttpUrlsBecomeLinks() {
        assertEquals("https://example.com/a", safeHttpUrl("https://example.com/a"))
        assertEquals("HTTP://x", safeHttpUrl("HTTP://x"))
        for (bad in listOf("javascript:alert(1)", " javascript:x", "data:text/html,x", "/relative", "vbscript:x")) {
            assertEquals(null, safeHttpUrl(bad), bad)
        }
        val t = TestApp()
        t.render { externalLink("javascript:alert(1)"); externalLink("https://example.com") }
        assertEquals(1, t.find("a").size)
        assertEquals("noopener noreferrer", t.first("a").attributes["rel"])
    }

    @Test
    fun aQueryInvalidatedDuringItsFetchIsFetchedAgain() {
        val t = TestApp()
        val client = QueryClient(now = { t.timers.now })
        t.render {
            val q = client.query({ listOf("e") }) { t.http.send(HttpRequest("GET", "/e")).map { it.body } }
            p { text { q.data() ?: "" } }
        }
        client.invalidate(listOf("e"))
        client.invalidate(listOf("e"))
        assertEquals(1, t.http.requests.size, "not two at once")
        t.http.last().respond(200, "before the change")
        assertEquals(2, t.http.requests.size)
        t.http.last().respond(200, "after it")
        assertEquals("after it", t.text)
        assertEquals(2, t.http.requests.size, "once is enough")
    }

    @Test
    fun aFailedFetchIsTriedAgainWhenNextNeeded() {
        val t = TestApp()
        val client = QueryClient(now = { t.timers.now })
        val shown = signal(true)
        t.render {
            show({ shown() }) {
                val q = client.query({ listOf("e") }) { t.http.send(HttpRequest("GET", "/e")).map { check(it.status == 200); it.body } }
                p { text { "${q.data()}/${q.error() != null}/${q.loading()}" } }
            }
        }
        fun reopen() { shown.set(false); shown.set(true) }
        t.http.last().respond(500, "")
        assertEquals("null/true/false", t.text)
        assertEquals(1, t.http.requests.size, "no retry by itself")
        reopen()
        assertEquals(2, t.http.requests.size, "at once, not after the fresh time")
        assertEquals("null/false/true", t.text, "loading, not failed")
        t.http.last().respond(200, "old")
        reopen()
        assertEquals(2, t.http.requests.size, "a success is fresh")

        client.invalidate(listOf("e"))
        client.invalidate(listOf("e"))
        t.http.last().respond(500, "")
        assertEquals(4, t.http.requests.size, "invalidated meanwhile: once more")
        t.http.last().respond(500, "")
        assertEquals(4, t.http.requests.size, "and no endless retry")
        assertEquals("old/true/false", t.text, "the old data stays")
        reopen()
        t.http.last().respond(200, "new")
        assertEquals("new/false/false", t.text)
    }
}
