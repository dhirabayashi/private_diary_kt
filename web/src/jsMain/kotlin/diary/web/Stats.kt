package diary.web

import diary.framework.ui.Location
import diary.framework.ui.Ui
import diary.framework.ui.attr
import diary.framework.ui.button
import diary.framework.ui.classIf
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.each
import diary.framework.ui.el
import diary.framework.ui.h2
import diary.framework.ui.link
import diary.framework.ui.memo
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.queryClient
import diary.framework.ui.router
import diary.framework.ui.show
import diary.framework.ui.span
import diary.framework.ui.switch
import diary.framework.ui.text
import diary.lib.time.CivilDate
import diary.shared.MonthStats
import diary.shared.StatsDto

private val WEEKDAYS = listOf("月", "火", "水", "木", "金", "土", "日")

/** The "振り返り" page (PLAN.md 2.8). The key starts with "entries", so whatever refreshes the lists refreshes this too. */
fun Ui.statsPage(api: EntriesApi) {
    val clock = platform().clock
    val q = queryClient().query({ listOf("entries", "stats", todayJst(clock())) }) { api.stats() }
    page("振り返り") {
        show({ q.loading() }) { spinner() }
        show({ q.error() != null && q.data() == null }) { notice("読み込みに失敗しました。", error = true) }
        switch({ q.data() }) { s ->
            if (s != null) {
                if (s.total == 0L) notice("まだ日記がありません。") else stats(s)
            }
        }
    }
}

private fun Ui.stats(s: StatsDto) {
    section("全体") {
        el("dl", cls("figures")) {
            figure("日記", "${formatCount(s.total)} 件")
            figure("文字数の合計", "${formatCount(s.characters)} 文字")
            figure("1 件あたり", "${formatCount((s.characters + s.total / 2) / s.total)} 文字")
            s.firstDate?.let { figure("最初の日記", formatDate(it)) }
        }
    }
    section("続けて書いた日数") {
        el("dl", cls("figures")) {
            figure("今の連続", "${formatCount(s.streaks.current)} 日")
            val from = s.streaks.longestFrom
            val to = s.streaks.longestTo
            figure("最長の連続", "${formatCount(s.streaks.longest)} 日", if (from != null && to != null) "${formatDate(from)} 〜 ${formatDate(to)}" else null)
        }
    }
    section("月ごと") { months(s.months) }
    section("曜日ごと") {
        val max = s.weekdays.max()
        div(cls("bars")) {
            s.weekdays.forEachIndexed { i, n ->
                div(cls("bar-row")) { bar(WEEKDAYS[i], n, max, "${formatCount(n)} 件") }
            }
        }
    }
}

/** One year's months. The year is in the URL, and a month's link hands it to the search page for its way back. */
private fun Ui.months(months: List<MonthStats>) {
    val r = router()
    val years = months.map { it.month.substring(0, 4) }.distinct().reversed()
    val year = memo { r.query("year")?.takeIf { it in years } ?: years.first() }
    div(cls("years"), attr("role", "group"), attr("aria-label", "年")) {
        each({ years }, key = { it }) { y ->
            button(cls("btn", "btn-secondary", "btn-sm"), classIf("year-selected") { year() == y() }, attr("aria-pressed") { (year() == y()).toString() },
                on("click") { r.navigate(Location.build("/stats", listOf("year" to y())), replace = true) }) { text { "${y()}年" } }
        }
    }
    switch({ year() }) { y ->
        val byMonth = months.associateBy { it.month }
        div(cls("bars")) {
            for (m in 1..12) {
                val month = "$y-${m.toString().padStart(2, '0')}"
                val found = byMonth[month]
                // At most one entry a day, so 31 is a full bar in every year.
                if (found == null) {
                    div(cls("bar-row")) { bar("${m}月", 0, 31, "0 件") }
                } else {
                    val last = CivilDate.lengthOfMonth(y.toInt(), m)
                    link(Location.build("/search", listOf("from" to "$month-01", "to" to "$month-$last", "stats" to y)), cls("bar-row", "bar-link")) {
                        bar("${m}月", found.entries, 31, "${formatCount(found.entries)} 件・${formatCount(found.characters)} 文字")
                    }
                }
            }
        }
    }
}

private fun Ui.section(title: String, content: Ui.() -> Unit) =
    el("section", cls("panel")) {
        h2(cls("section-title")) { text(title) }
        content()
    }

private fun Ui.figure(name: String, value: String, note: String? = null) =
    div(cls("figure")) {
        el("dt", cls("figure-name")) { text(name) }
        el("dd", cls("figure-value")) { text(value) }
        if (note != null) el("dd", cls("figure-note")) { text(note) }
    }

/** A label, a bar and the figure. The bar is a `<progress>`: its length needs no inline style, which the CSP forbids. */
private fun Ui.bar(label: String, value: Long, max: Long, figure: String) {
    span(cls("bar-label")) { text(label) }
    el("progress", cls("bar"), attr("max", max.toString()), attr("value", value.toString()), attr("aria-hidden", "true"))
    p(cls("bar-figure")) { text(figure) }
}
