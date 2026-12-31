package diary.web

import diary.framework.ui.ContextKey
import diary.framework.ui.Ui
import diary.framework.ui.appScope
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.button
import diary.framework.ui.classIf
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.each
import diary.framework.ui.el
import diary.framework.ui.externalLink
import diary.framework.ui.form
import diary.framework.ui.h1
import diary.framework.ui.inject
import diary.framework.ui.input
import diary.framework.ui.link
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.prop
import diary.framework.ui.router
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.span
import diary.framework.ui.switch
import diary.framework.ui.text
import diary.shared.EntryDto

// --- toasts ---

/** Short notices at the bottom right, gone after 3.5 s (as in the original). */
class Toaster {
    class Toast(val id: Int, val message: String, val error: Boolean)

    private var nextId = 0
    internal val toasts = signal(emptyList<Toast>())
    internal var schedule: (Int, () -> Unit) -> Unit = { _, _ -> }

    fun show(message: String, error: Boolean = false) {
        val t = Toast(nextId++, message, error)
        toasts.update { it + t }
        schedule(3500) { toasts.update { l -> l.filter { it.id != t.id } } }
    }
}

val TOASTER = ContextKey<Toaster>("toaster")

fun toaster(): Toaster = inject(TOASTER)

fun Ui.toasts(t: Toaster) {
    val timers = platform().timers
    t.schedule = { ms, f -> timers.timeout(ms, f) }
    div(cls("toasts"), attr("role", "status")) {
        each({ t.toasts() }, key = { it.id }) { toast ->
            div(cls("toast"), classIf("toast-error") { toast().error }) { text { toast().message } }
        }
    }
}

// --- layout ---

fun Ui.header() {
    val query = signal("")
    val r = router()
    el("header", cls("header")) {
        div(cls("header-inner")) {
            link("/", cls("brand")) { text("📓 私の日記") }
            el("nav", cls("nav")) {
                link("/", cls("nav-link")) { text("一覧") }
                link("/new", cls("nav-link")) { text("新規投稿") }
                link("/stats", cls("nav-link")) { text("振り返り") }
                link("/import", cls("nav-link")) { text("インポート") }
                link("/export", cls("nav-link")) { text("エクスポート") }
            }
            val state = inject(AUTH)
            show({ state.status()?.authRequired == true }) {
                link("/settings", cls("nav-link")) { text("設定") }
                val api = inject(AUTH_API)
                val app = appScope()
                button(cls("btn", "btn-ghost", "btn-sm", "logout"), on("click") {
                    // Unsaved changes ask first, as leaving the page would.
                    if (r.mayLeave()) app.launch {
                        // Whatever the answer: the login page is where to go from here.
                        try { api.logout().await() } catch (_: Exception) { }
                        state.loggedOut()
                        state.refresh(api)
                    }
                }) { text("ログアウト") }
            }
            form({ val q = query.peek().trim(); if (q.isNotEmpty()) r.navigate(diary.framework.ui.Location.build("/search", listOf("q" to q))) }, cls("header-search")) {
                input(attr("type", "search"), attr("placeholder", "キーワード検索..."), attr("aria-label", "キーワード検索"),
                    prop("value") { query() }, on("input") { e -> query.set(e.targetValue ?: "") })
                el("button", attr("type", "submit"), cls("btn", "btn-dark", "btn-sm")) { text("検索") }
            }
        }
    }
}

/** The frame of every page: header, then [content] under an optional [title]. */
fun Ui.page(title: String? = null, content: Ui.() -> Unit) {
    div(cls("app")) {
        header()
        el("main", cls("main")) {
            if (title != null) h1(cls("page-title")) { text(title) }
            content()
        }
    }
}

fun Ui.spinner() = div(cls("spinner-wrap")) { div(cls("spinner"), attr("aria-label", "読み込み中")) }

fun Ui.notice(message: String, error: Boolean = false) = p(cls("notice"), classIf("notice-error") { error }) { text(message) }

// --- buttons ---

enum class Variant(val cls: String) { PRIMARY("btn-primary"), SECONDARY("btn-secondary"), GHOST("btn-ghost"), DANGER("btn-danger") }

fun Ui.btn(label: String, variant: Variant = Variant.PRIMARY, small: Boolean = false, vararg mods: diary.framework.ui.Mod, onClick: () -> Unit) =
    button(cls("btn", variant.cls), classIf("btn-sm") { small }, on("click") { onClick() }, *mods) { text(label) }

// --- entries ---

fun imageUrl(filename: String) = "/data/images/" + diary.lib.text.PercentEncoding.encodeComponent(filename).replace("%2F", "/")

/** One entry in a list: date, preview, and the first image as a thumbnail. Opens the entry. */
fun Ui.entryCard(entry: () -> EntryDto) {
    val e = entry()
    link("/" + e.date, cls("card")) {
        // Follows the entry: a list shown from the cache gets its new images when the refetch arrives.
        switch({ entry().images.firstOrNull()?.let { it.filename to it.originalName } }) { img ->
            if (img != null) el("img", cls("thumb"), attr("src", imageUrl(img.first)), attr("alt", img.second), attr("loading", "lazy"))
        }
        div(cls("card-text")) {
            p(cls("card-date")) { text { formatDate(entry().date) } }
            p(cls("card-preview")) { text { entry().let { it.preview.ifEmpty { it.body } } } }
        }
    }
}

/**
 * The body text with URLs as links (the original's pattern `https?://[^\s<>"{}|\\^\[\]`]+`). Text
 * is only ever text; links open in a new tab without access to this one.
 */
fun Ui.entryBody(body: String) {
    div(cls("entry-body")) {
        var last = 0
        for (m in URL.findAll(body)) {
            if (m.range.first > last) span { text(body.substring(last, m.range.first)) }
            externalLink(m.value, cls("link"))
            last = m.range.last + 1
        }
        if (last < body.length) span { text(body.substring(last)) }
    }
}

private val URL = Regex("""https?://[^\s<>"{}|\\^\[\]`]+""")

/** Previous / next with "page / pages（全 n 件）"; nothing when everything fits on one page. */
fun Ui.pagination(page: () -> Int, pageSize: () -> Long, total: () -> Long, onChange: (Int) -> Unit) {
    val pages = { ((total() + pageSize() - 1) / pageSize()).toInt() }
    show({ pages() > 1 }) {
        div(cls("pagination")) {
            button(cls("btn", "btn-secondary", "btn-sm"), prop("disabled") { page() <= 1 }, on("click") { onChange(page() - 1) }) { text("前へ") }
            span(cls("pagination-text")) { text { "${page()} / ${pages()} ページ（全 ${total()} 件）" } }
            button(cls("btn", "btn-secondary", "btn-sm"), prop("disabled") { page() >= pages() }, on("click") { onChange(page() + 1) }) { text("次へ") }
        }
    }
}

/** The `page` query parameter as the original reads it: a finite number ≥ 1 (floored), else 1. */
fun pageParam(raw: String?): Int {
    val v = raw?.toDoubleOrNull() ?: return 1
    return if (v.isFinite() && v >= 1) kotlin.math.floor(v).coerceAtMost(Int.MAX_VALUE.toDouble()).toInt() else 1
}
