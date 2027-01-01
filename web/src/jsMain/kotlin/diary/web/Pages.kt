package diary.web

import diary.framework.ui.Location
import diary.framework.ui.QUERY_CLIENT
import diary.framework.ui.QueryClient
import diary.framework.ui.Route
import diary.framework.ui.Router
import diary.framework.ui.Ui
import diary.framework.ui.appScope
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.each
import diary.framework.ui.effect
import diary.framework.ui.el
import diary.framework.ui.form
import diary.framework.ui.h1
import diary.framework.ui.h2
import diary.framework.ui.input
import diary.framework.ui.label
import diary.framework.ui.link
import diary.framework.ui.memo
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.prop
import diary.framework.ui.provide
import diary.framework.ui.queryClient
import diary.framework.ui.router
import diary.framework.ui.routes
import diary.framework.ui.scope
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.switch
import diary.framework.ui.text
import diary.framework.ui.untrack
import diary.shared.EntryDto
import diary.shared.EntryPage

const val PAGE_SIZE = 10

/** The whole app: routes, the query cache and the toasts (the original's App.tsx). */
fun Ui.diaryApp(http: diary.framework.ui.HttpClient) {
    val p = platform()
    val state = AuthState()
    provide(AUTH, state)
    val client = AuthHttp(http, state)
    val authApi = AuthApi(client)
    provide(AUTH_API, authApi)
    val api = EntriesApi(client)
    val toaster = Toaster()
    provide(TOASTER, toaster)
    val failed = signal(false)
    appScope().launch {
        val status = try { authApi.session().await() } catch (_: Exception) { failed.set(true); return@launch }
        state.update(status)
    }
    show({ failed() }) { div(cls("app")) { el("main", cls("main")) { notice("サーバーに接続できませんでした。再読み込みしてください。", error = true) } } }
    show({ state.status() != null && !state.entered() }) { loginPage(authApi, state) }
    show({ state.entered() }) {
        // A cache per login: nothing read before a logout is shown after it.
        provide(QUERY_CLIENT, QueryClient(now = p.clock))
        val router = Router(
            p.navigation, p.dialogs,
            listOf(
                Route("/") { topPage(api) },
                Route("/new") { newPage(api) },
                Route("/search") { searchPage(api) },
                Route("/stats") { statsPage(api) },
                Route("/import") { importPage(api) },
                Route("/export") { exportPage() },
                Route("/settings") { settingsPage(authApi) },
                Route("/:date") { params -> detailPage(api, params.getValue("date")) },
                Route("/:date/edit") { params -> editPage(api, params.getValue("date")) },
            ),
        )
        routes(
            router,
            notFound = { page { notice("ページが見つかりません。"); p(cls("center")) { link("/", cls("link")) { text("一覧へ戻る") } } } },
            error = { page { notice("画面を表示できませんでした。再読み込みしてください。", error = true) } },
        )
        show({ state.expired() }) { loginDialog(authApi, state) }
    }
    toasts(toaster)
}

/** The list of entries for [page]: shared by the top and search pages. */
private fun Ui.entryList(data: () -> EntryPage?, page: () -> Int, empty: String, onPage: (Int) -> Unit) {
    show({ data() != null }) {
        val entries = memo { data()?.entries ?: emptyList() }
        show({ entries().isEmpty() }, otherwise = {
            div(cls("cards")) { each({ entries() }, key = { it.id }) { e -> entryCard(e) } }
        }) { notice(empty) }
        pagination(page, { data()?.pageSize ?: PAGE_SIZE.toLong() }, { data()?.total ?: 0 }, onPage)
    }
}

/**
 * The entries of the same day in the years before [date] (PLAN.md 2.7). An extra: with none, while
 * loading and after a failure there is nothing here, so the page itself is not disturbed. The key
 * starts with "entries", so whatever refreshes the lists refreshes this too.
 */
private fun Ui.pastEntries(api: EntriesApi, date: String, title: String) {
    val q = queryClient().query({ listOf("entries", "past", date) }) { api.past(date) }
    show({ !q.data().isNullOrEmpty() }) {
        el("section", cls("past")) {
            h2(cls("section-title")) { text(title) }
            div(cls("cards")) {
                each({ q.data() ?: emptyList() }, key = { it.id }) { e ->
                    div {
                        el("h3", cls("past-years")) { text { yearsBefore(e().date, date) } }
                        entryCard(e)
                    }
                }
            }
        }
    }
}

private fun withPage(path: String, query: List<Pair<String, String>>, page: Int) =
    Location.build(path, query.filter { it.first != "page" } + if (page == 1) emptyList() else listOf("page" to page.toString()))

fun Ui.topPage(api: EntriesApi) {
    val r = router()
    val page = memo { pageParam(r.query("page")) }
    val today = todayJst(platform().clock())
    val q = queryClient().query({ listOf("entries", "list", page()) }) { api.list(page(), PAGE_SIZE) }
    page(null) {
        div(cls("page-head")) { h1(cls("page-title")) { text("日記一覧") } }
        show({ page() == 1 }) { pastEntries(api, today, "過去の今日") }
        show({ q.loading() }) { spinner() }
        show({ q.error() != null && q.data() == null }) { notice("読み込みに失敗しました。", error = true) }
        entryList({ q.data() }, { page() }, "まだ日記がありません。") { n -> r.navigate(withPage("/", r.location.peek().query, n)) }
    }
}

fun Ui.searchPage(api: EntriesApi) {
    val r = router()
    val loc = r.location
    val qParam = memo { loc().param("q") ?: "" }
    val fromParam = memo { loc().param("from") ?: "" }
    val toParam = memo { loc().param("to") ?: "" }
    val page = memo { pageParam(loc().param("page")) }
    // The inputs start from the URL; searching writes them back to the URL (page reset to 1).
    val q = signal(qParam.peek())
    val from = signal(fromParam.peek())
    val to = signal(toParam.peek())
    effect { q.set(qParam()); from.set(fromParam()); to.set(toParam()) }
    val result = queryClient().query({ listOf("entries", "search", qParam(), fromParam(), toParam(), page()) }) { k ->
        api.list(k[5] as Int, PAGE_SIZE, q = k[2] as String, from = k[3] as String, to = k[4] as String)
    }
    page("検索") {
        // Opened from a month of "振り返り": the way back to that year. Paging keeps the parameter, a new search drops it.
        switch({ loc().param("stats")?.takeIf { it.isNotEmpty() } }) { year ->
            if (year != null) div(cls("mb")) { link(Location.build("/stats", listOf("year" to year)), cls("btn", "btn-ghost", "btn-sm")) { text("← 振り返りへ戻る") } }
        }
        form({ r.navigate(Location.build("/search", listOf("q" to q.peek(), "from" to from.peek(), "to" to to.peek()))) }, cls("panel", "search-form")) {
            div(cls("field")) {
                label(attr("for", "q"), cls("label")) { text("キーワード") }
                input(attr("id", "q"), cls("input"), attr("placeholder", "本文を検索..."), prop("value") { q() }, on("input") { e -> q.set(e.targetValue ?: "") })
            }
            div(cls("row")) {
                div(cls("field", "grow")) {
                    label(attr("for", "from"), cls("label")) { text("開始日") }
                    input(attr("id", "from"), attr("type", "date"), cls("input"), prop("value") { from() }, on("input") { e -> from.set(e.targetValue ?: "") })
                }
                div(cls("field", "grow")) {
                    label(attr("for", "to"), cls("label")) { text("終了日") }
                    input(attr("id", "to"), attr("type", "date"), cls("input"), prop("value") { to() }, on("input") { e -> to.set(e.targetValue ?: "") })
                }
            }
            el("button", attr("type", "submit"), cls("btn", "btn-primary")) { text("検索する") }
        }
        show({ result.loading() }) { spinner() }
        show({ result.data() != null }) { p(cls("count")) { text { "${result.data()?.total ?: 0} 件見つかりました" } } }
        entryList({ result.data() }, { page() }, "該当する日記がありません。") { n -> r.navigate(withPage("/search", loc.peek().query, n)) }
    }
}

/** The entry query shared by the detail, edit and new pages. Never refetched in the background. */
private fun Ui.entryQuery(api: EntriesApi, date: () -> String) =
    queryClient().query({ listOf("entry", date()) }) { k -> api.get(k[1] as String) }

fun Ui.detailPage(api: EntriesApi, date: String) {
    val r = router()
    val q = entryQuery(api) { date }
    val queries = queryClient()
    val toast = toaster()
    val dialogs = platform().dialogs
    val here = scope()
    val app = appScope()
    page(null) {
        switch({ when { q.data() != null -> 2; q.error() != null -> 1; else -> 0 } }) { state ->
            when (state) {
                0 -> spinner()
                1 -> notice("日記が見つかりませんでした。", error = true)
                else -> {
                    val e = untrack { q.data()!! }
                    el("article", cls("article")) {
                        div(cls("mb")) { btn("← 戻る", Variant.GHOST, small = true) { r.back() } }
                        div(cls("article-head")) {
                            div {
                                el("time", cls("muted"), attr("datetime", e.date)) { text(formatDate(e.date)) }
                                h1(cls("page-title")) { text(formatDate(e.date) + "の日記") }
                            }
                            div(cls("actions")) {
                                // A plain link: the server answers with an attachment, so the browser downloads it.
                                el("a", attr("href", "/api/entries/${e.date}/export"), attr("download", ""), cls("btn", "btn-ghost", "btn-sm")) { text("ダウンロード") }
                                link("/${e.date}/edit", cls("btn", "btn-secondary", "btn-sm")) { text("編集") }
                                btn("削除", Variant.DANGER, small = true) {
                                    if (dialogs.confirm("この日記を削除しますか？")) {
                                        app.launch {
                                            try {
                                                api.delete(e.date).await()
                                            } catch (_: Exception) {
                                                toast.show("削除に失敗しました", error = true)
                                                return@launch
                                            }
                                            queries.remove(listOf("entry", e.date))
                                            queries.invalidate(listOf("entries"))
                                            toast.show("日記を削除しました")
                                            // Elsewhere the user stays, except on a page of the entry that is gone.
                                            val gone = r.location.peek().path in listOf("/${e.date}", "/${e.date}/edit")
                                            if (here.active || gone) r.navigate("/")
                                        }
                                    }
                                }
                            }
                        }
                        div(cls("panel")) { switch({ q.data()?.body ?: "" }) { body -> entryBody(body) } }
                        images(api, e.date) { q.data() }
                        div(cls("images")) {
                            h2(cls("section-title")) { text("画像を追加") }
                            imageUploader(api, e.date)
                        }
                        pastEntries(api, e.date, "過去の同じ日")
                    }
                }
            }
        }
    }
}

/** Attached images, each with a remove button (the original removed without asking; this asks first). */
private fun Ui.images(api: EntriesApi, date: String, entry: () -> EntryDto?) {
    val queries = queryClient()
    val toast = toaster()
    val dialogs = platform().dialogs
    val app = appScope()
    show({ (entry()?.images ?: emptyList()).isNotEmpty() }) {
        div(cls("images")) {
            h2(cls("section-title")) { text("添付画像") }
            div(cls("image-grid")) {
                each({ entry()?.images ?: emptyList() }, key = { it.id }) { img ->
                    div(cls("image-item")) {
                        el("img", cls("image"), attr("src") { imageUrl(img().filename) }, attr("alt") { img().originalName }, attr("loading", "lazy"))
                        el(
                            "button", attr("type", "button"), cls("image-remove"), attr("aria-label") { "画像を削除: " + img().originalName },
                            on("click") {
                                if (dialogs.confirm("この画像を削除しますか？")) {
                                    app.launch {
                                        try {
                                            api.deleteImage(img().id).await()
                                        } catch (e: Exception) {
                                            toast.show((e as? ApiError)?.message ?: "画像の削除に失敗しました", error = true)
                                            return@launch
                                        }
                                        queries.invalidate(listOf("entry", date))
                                        queries.invalidate(listOf("entries"))
                                    }
                                }
                            },
                        ) { text("×") }
                    }
                }
            }
        }
    }
}

fun Ui.newPage(api: EntriesApi) {
    val r = router()
    val clock = platform().clock
    val selected = signal(todayJst(clock()))
    val existing = entryQuery(api) { selected() }
    var form: AutoSave? = null
    // An entry already on the server for the chosen date is edited instead (the original's
    // behaviour) — but never one this page created itself by autosaving (AUTOSAVE_CONFLICT_DESIGN,
    // problem A). The query is not refetched in the background either.
    effect {
        val e = existing.data()
        if (e != null && untrack { form?.autoCreated?.invoke() } != true) r.navigate("/${e.date}/edit", replace = true)
    }
    val toast = toaster()
    page("新規投稿") {
        div(cls("narrow")) {
            form = entryForm(
                api,
                EntryFormOptions(
                    submitLabel = "投稿する",
                    onDateChange = { selected.set(it) },
                    onSaved = { date -> toast.show("日記を投稿しました"); r.navigate("/$date") },
                    failureMessage = "投稿に失敗しました",
                ),
            )
        }
    }
}

fun Ui.editPage(api: EntriesApi, date: String) {
    val r = router()
    val q = entryQuery(api) { date }
    val toast = toaster()
    page("日記を編集") {
        // The form is built once, from the entry as it was when the page opened; later cache
        // updates do not replace what is being typed.
        switch({ when { q.data() != null -> 2; q.error() != null -> 1; else -> 0 } }) { state ->
            when (state) {
                0 -> spinner()
                1 -> notice("日記が見つかりませんでした。", error = true)
                else -> {
                    val e = untrack { q.data()!! }
                    div(cls("narrow")) {
                        div(cls("mb")) { btn("← 戻る", Variant.GHOST, small = true) { r.back() } }
                        entryForm(
                            api,
                            EntryFormOptions(
                                submitLabel = "更新する",
                                initialDate = e.date,
                                initialBody = e.body,
                                dateReadOnly = true,
                                existingDate = e.date,
                                initialVersion = e.version,
                                onSaved = { d -> toast.show("日記を更新しました"); r.navigate("/$d") },
                                failureMessage = "更新に失敗しました",
                            ),
                        )
                    }
                }
            }
        }
    }
}
