package diary.web

import diary.framework.ui.HttpRequest
import diary.framework.ui.test.FakeHttp
import diary.framework.ui.test.TestApp
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.json.JsonNumber
import diary.lib.json.JsonWriter
import diary.lib.json.encodeToString
import diary.shared.ApiCodecs
import diary.shared.EntryDto
import diary.shared.EntryPage
import diary.shared.ImageDto
import diary.framework.ui.FileRef
import diary.framework.ui.TestEvent
import diary.shared.Preview
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** An in-memory stand-in for `/api/entries` with the server's rules (versions, 404, 409). */
class FakeServer {
    val entries = LinkedHashMap<String, EntryDto>()
    private var nextId = 1L
    private var nextImage = 1L
    var pastFails = false
    var stats = diary.shared.StatsDto(0, 0, null, diary.shared.Streaks(0, 0, null, null), emptyList(), List(7) { 0L })
    var statsFail = false
    var zipResult = """{"data":{"imported":2,"skipped":[{"date":"2024-01-05","reason":"already_exists"}],"images_imported":1,"images_skipped":[{"path":"images/20240109/x.png","reason":"no_entry"}]}}"""

    fun add(date: String, body: String, version: Long = 1): EntryDto {
        val e = EntryDto(nextId++, date, body, version, "", emptyList(), "2024-03-01T00:00:00+09:00", "2024-03-01T00:00:00+09:00")
        entries[date] = e
        return e
    }

    private fun err(status: Int, code: String, message: String, current: Long? = null): Pair<Int, String> {
        val w = JsonWriter().beginObject().name("error").beginObject().name("code").value(code)
        current?.let { w.name("current_version").value(it) }
        w.name("message").value(message).endObject().endObject()
        return status to w.toString()
    }

    private fun ok(status: Int, e: EntryDto) = status to ApiCodecs.data(ApiCodecs.ENTRY).encodeToString(e)

    /** With a login (PLAN.md S1): the password, the session, and the tokens sent with changes. */
    var authRequired = false
    var loggedIn = false
    val tokensSent = ArrayList<String?>()
    var password = "correct password"
    var totp = false
    val codesSent = ArrayList<String?>()
    var token = "tok"
    val sessions = mutableListOf(
        diary.shared.SessionInfo("mine", "2024-03-01T09:00:00+09:00", "2024-03-01T10:00:00+09:00", "192.0.2.1", true),
        diary.shared.SessionInfo("phone", "2024-02-28T21:00:00+09:00", "2024-02-29T08:30:00+09:00", "198.51.100.7", false),
    )

    private fun status() = 200 to ApiCodecs.data(ApiCodecs.AUTH_STATUS).encodeToString(
        diary.shared.AuthStatus(authRequired, !authRequired || loggedIn, if (authRequired && loggedIn) token else null, totpRequired = authRequired && totp))

    fun handle(r: HttpRequest): Pair<Int, String> {
        val path = r.url.substringBefore('?')
        if (path == "/api/auth/session") return status()
        if (path == "/api/auth/login") {
            if (totp) {
                val code = Regex("\"code\":\"([^\"]*)\"").find(r.body!!)?.groupValues?.get(1)
                codesSent += code
                if ("\"password\":\"$password\"" !in r.body!! || code != "123456") return err(401, "INVALID_PASSWORD", "パスワードまたは確認コードが正しくありません")
            }
            if ("\"password\":\"$password\"" !in r.body!!) return err(401, "INVALID_PASSWORD", "パスワードが正しくありません")
            loggedIn = true
            return status()
        }
        if (path == "/api/auth/logout") { tokensSent += r.headers.firstOrNull { it.first == "X-CSRF-Token" }?.second; loggedIn = false; return 204 to "" }
        if (path in listOf("/api/auth/password", "/api/auth/sessions", "/api/auth/sessions/end") && authRequired && !loggedIn) {
            return err(401, "UNAUTHORIZED", "ログインしてください")
        }
        if (path == "/api/auth/password") {
            tokensSent += r.headers.firstOrNull { it.first == "X-CSRF-Token" }?.second
            if ("\"current\":\"$password\"" !in r.body!!) return err(401, "INVALID_PASSWORD", "パスワードが正しくありません")
            password = Regex("\"new\":\"([^\"]*)\"").find(r.body!!)!!.groupValues[1]
            token = "tok2"
            sessions.retainAll { it.current }
            return status()
        }
        if (path == "/api/auth/sessions") return 200 to ApiCodecs.data(ApiCodecs.SESSIONS).encodeToString(sessions.toList())
        if (path == "/api/auth/sessions/end") {
            if ("\"password\":\"$password\"" !in r.body!!) return err(401, "INVALID_PASSWORD", "パスワードが正しくありません")
            val handle = Regex("\"handle\":\"([^\"]*)\"").find(r.body!!)?.groupValues?.get(1)
            val before = sessions.size
            sessions.removeAll { !it.current && (handle == null || it.handle == handle) }
            return 200 to """{"data":{"ended":${before - sessions.size}}}"""
        }
        if (authRequired && !loggedIn) return err(401, "UNAUTHORIZED", "ログインしてください")
        if (r.method != "GET") tokensSent += r.headers.firstOrNull { it.first == "X-CSRF-Token" }?.second
        val query = diary.framework.ui.Location.parse(r.url)
        val body = r.body?.let { JsonParser.parse(it) as JsonObject }
        fun str(k: String) = (body?.get(k) as? JsonString)?.value ?: ""
        return when {
            r.method == "GET" && path == "/api/entries" -> {
                val q = query.param("q") ?: ""
                val page = query.param("page")!!.toInt()
                val size = query.param("page_size")!!.toInt()
                val all = entries.values.filter { q.isEmpty() || it.body.contains(q) }.sortedByDescending { it.date }
                val slice = all.drop((page - 1) * size).take(size).map { EntryDto(it.id, it.date, it.body, it.version, Preview.of(it.body), it.images, it.createdAt, it.updatedAt) }
                200 to ApiCodecs.data(ApiCodecs.PAGE).encodeToString(EntryPage(slice, page.toLong(), size.toLong(), all.size.toLong()))
            }
            r.method == "GET" && path.startsWith("/api/entries/") && path.endsWith("/past") -> {
                if (pastFails) return err(500, "INTERNAL_ERROR", "内部エラーが発生しました")
                val d = path.removePrefix("/api/entries/").removeSuffix("/past")
                val same = entries.values.filter { it.date < d && it.date.substring(4) == d.substring(4) }.sortedByDescending { it.date }
                200 to ApiCodecs.data(ApiCodecs.ENTRIES).encodeToString(same)
            }
            r.method == "GET" && path == "/api/stats" ->
                if (statsFail) err(500, "INTERNAL_ERROR", "内部エラーが発生しました") else 200 to ApiCodecs.data(ApiCodecs.STATS).encodeToString(stats)
            r.method == "POST" && path == "/api/entries" -> {
                val d = str("date")
                if (d in entries) err(409, "DUPLICATE_DATE", "その日付にはすでに日記が存在します") else ok(201, add(d, str("body")))
            }
            r.method == "POST" && path == "/api/import" -> {
                val file = r.form!!.filterIsInstance<diary.framework.ui.FormField.File>().single().file
                val overwrite = r.form!!.filterIsInstance<diary.framework.ui.FormField.Text>().any { it.name == "overwrite" && it.value == "true" }
                val d = file.name.removeSuffix(".txt").let { "${it.substring(0, 4)}-${it.substring(4, 6)}-${it.substring(6)}" }
                val e = entries[d]
                when {
                    e != null && !overwrite -> err(409, "ALREADY_EXISTS", "その日付にはすでに日記が存在します。上書きしますか？")
                    e != null -> ok(200, EntryDto(e.id, d, "上書き", e.version + 1, "", e.images, e.createdAt, e.updatedAt).also { entries[d] = it })
                    else -> ok(200, add(d, "取り込み"))
                }
            }
            r.method == "POST" && path == "/api/import/zip" ->
                200 to zipResult
            r.method == "POST" && path.startsWith("/api/entries/") && path.endsWith("/images") -> {
                val d = path.removePrefix("/api/entries/").removeSuffix("/images")
                val e = entries[d] ?: return err(404, "NOT_FOUND", "日記が見つかりません")
                val file = (r.form?.single() as diary.framework.ui.FormField.File).file
                if (!file.name.endsWith(".png")) return err(400, "INVALID_IMAGE", "対応していない画像形式です")
                val img = ImageDto(nextImage++, e.id, "00000000-0000-4000-8000-00000000000${nextImage - 1}.png", file.name, 0, "2024-03-01T00:00:00+09:00")
                entries[d] = EntryDto(e.id, e.date, e.body, e.version, "", e.images + img, e.createdAt, e.updatedAt)
                201 to ApiCodecs.data(ApiCodecs.IMAGE).encodeToString(img)
            }
            r.method == "DELETE" && path.startsWith("/api/images/") -> {
                val id = path.removePrefix("/api/images/").toLong()
                val owner = entries.values.firstOrNull { e -> e.images.any { it.id == id } } ?: return err(404, "NOT_FOUND", "日記が見つかりません")
                entries[owner.date] = EntryDto(owner.id, owner.date, owner.body, owner.version, "", owner.images.filter { it.id != id }, owner.createdAt, owner.updatedAt)
                204 to ""
            }
            path.startsWith("/api/entries/") -> {
                val d = path.removePrefix("/api/entries/")
                val e = entries[d] ?: return err(404, "NOT_FOUND", "日記が見つかりません")
                when (r.method) {
                    "GET" -> ok(200, e)
                    "DELETE" -> { entries.remove(d); 204 to "" }
                    "PUT" -> {
                        val v = (body?.get("version") as JsonNumber).toLongOrNull()!!
                        if (v != e.version) err(409, "VERSION_CONFLICT", "他の変更と競合しました。最新の内容を確認してください", e.version)
                        else ok(200, EntryDto(e.id, e.date, str("body"), e.version + 1, "", e.images, e.createdAt, e.updatedAt).also { entries[d] = it })
                    }
                    else -> 405 to ""
                }
            }
            else -> 404 to "404 page not found"
        }
    }
}

class WebTest {
    private val server = FakeServer()

    /** The app at [start]; requests are answered by [server] unless [manual] (then only those for past years are). */
    private fun app(start: String, manual: Boolean = false): TestApp {
        val t = TestApp(start)
        t.http.auto = { if (!manual || it.url.endsWith("/past")) server.handle(it) else null }
        t.render { diaryApp(t.http) }
        // The app first asks whether a login is needed; manual tests start after that.
        if (manual) t.http.open.single().also { assertEquals("/api/auth/session", it.request.url) }.answer(server)
        return t
    }

    private fun FakeHttp.Pending.answer(server: FakeServer) { val (s, b) = server.handle(request); respond(s, b) }

    private fun TestApp.toasts() = find(".toast").map { it.text }

    // --- list and detail ---

    @Test
    fun theListShowsEntriesAndPages() {
        for (d in 1..12) server.add("2024-03-%02d".format2(d), "本文 $d")
        val t = app("/")
        assertEquals(10, t.find(".card").size)
        assertEquals("2024年03月12日", t.find(".card-date").first().text)
        assertTrue(t.text.contains("1 / 2 ページ（全 12 件）"))
        t.click(t.byText("次へ", "button"))
        assertEquals("/?page=2", t.navigation.location)
        assertEquals(listOf("本文 2", "本文 1"), t.find(".card-preview").map { it.text })
        t.click(t.byText("前へ", "button"))
        assertEquals("/", t.navigation.location, "page 1 has no parameter")
    }

    @Test
    fun anEmptyListSaysSo() {
        val t = app("/")
        assertTrue(t.text.contains("まだ日記がありません。"))
        assertTrue(t.find(".pagination").isEmpty())
    }

    @Test
    fun theDetailPageShowsTheBodyWithSafeLinks() {
        server.add("2024-03-10", "見て https://example.com/a?b=1 と javascript:alert(1) <b>太字</b>")
        val t = app("/2024-03-10")
        assertTrue(t.text.contains("2024年03月10日の日記"))
        val links = t.find("a.link")
        assertEquals(listOf("https://example.com/a?b=1"), links.map { it.attributes["href"] })
        assertEquals("_blank", links[0].attributes["target"])
        assertTrue(t.first(".entry-body").text.contains("<b>太字</b>"), "markup stays text")
        assertTrue(t.find("b").isEmpty())
    }

    // --- the same day in past years (today is 2024-03-15) ---

    private fun TestApp.pastYears() = find(".past-years").map { it.text }
    private fun TestApp.pastDates() = find(".past").flatMap { it.find(".card-date") }.map { it.text }

    @Test
    fun theFirstPageShowsTodayInPastYears() {
        for (d in 1..12) server.add("2024-02-%02d".format2(d), "本文 $d")
        server.add("2023-03-15", "去年"); server.add("2020-03-15", "四年前"); server.add("2023-03-14", "別の日")
        val t = app("/")
        assertTrue(t.text.contains("過去の今日"))
        assertEquals(listOf("1年前", "4年前"), t.pastYears())
        assertEquals(listOf("2023年03月15日", "2020年03月15日"), t.pastDates())
        t.click(t.byText("次へ", "button"))
        assertEquals("/?page=2", t.navigation.location)
        assertFalse(t.text.contains("過去の今日"), "only on the first page")
    }

    @Test
    fun theDetailPageShowsTheSameDayInEarlierYears() {
        server.add("2022-07-01", "二年前"); server.add("2023-07-01", "去年の本文"); server.add("2024-07-01", "後の年")
        val t = app("/2023-07-01")
        assertTrue(t.text.contains("過去の同じ日"))
        assertEquals(listOf("1年前"), t.pastYears())
        assertEquals(listOf("2022年07月01日"), t.pastDates())
        t.click(t.find(".past").single().find(".card").single())
        assertEquals("/2022-07-01", t.navigation.location)
        assertTrue(t.first(".entry-body").text.contains("二年前"))
        assertFalse(t.text.contains("過去の同じ日"), "nothing earlier: no section at all")
    }

    @Test
    fun aFailureToLoadPastEntriesLeavesThePageAlone() {
        server.add("2023-03-15", "去年"); server.add("2024-03-15", "今日の本文")
        server.pastFails = true
        for (path in listOf("/", "/2024-03-15")) {
            val t = app(path)
            assertTrue(t.text.contains("今日の本文"))
            assertTrue(t.find(".past").isEmpty() && t.find(".notice-error").isEmpty() && t.toasts().isEmpty(), path)
        }
    }

    @Test
    fun pastEntriesFollowChanges() {
        server.add("2023-03-15", "去年の本文")
        val t = app("/")
        assertEquals(listOf("2023年03月15日"), t.pastDates())
        t.click(t.find(".past").single().find(".card").single())
        t.click(t.byText("編集", "a"))
        t.type(t.first("#body"), "書き直した")
        t.submit(t.first("form.entry-form"))
        t.click(t.byText("一覧", "a"))
        assertTrue(t.first(".past").text.contains("書き直した"), "an edit shows")
        t.click(t.find(".past").single().find(".card").single())
        t.dialogs.answers += true
        t.click(t.byText("削除", "button"))
        assertEquals("/", t.navigation.location)
        assertTrue(t.find(".past").isEmpty(), "a deleted entry is gone")
    }

    // --- 振り返り (PLAN.md 2.8) ---

    private fun someStats(total: Long = 1234) = diary.shared.StatsDto(
        total, 2_000_001, "2022-02-05", diary.shared.Streaks(3, 40, "2023-12-01", "2024-01-09"),
        listOf(
            diary.shared.MonthStats("2022-02", 2, 1500), diary.shared.MonthStats("2024-01", 9, 900), diary.shared.MonthStats("2024-02", 29, 12_345),
        ),
        listOf(1, 2, 3, 4, 5, 6, 0),
    )

    private fun TestApp.monthRows() = find(".panel")[2].find(".bar-row")
    private fun TestApp.selectedYear() = find(".year-selected").single().text

    @Test
    fun theStatsPageShowsTheFigures() {
        server.stats = someStats()
        val t = app("/")
        t.click(t.byText("振り返り", "a"))
        assertEquals("/stats", t.navigation.location)
        assertEquals(listOf("1,234 件", "2,000,001 文字", "1,621 文字", "2022年02月05日", "3 日", "40 日"), t.find(".figure-value").map { it.text })
        assertEquals("2023年12月01日 〜 2024年01月09日", t.first(".figure-note").text)
        val week = t.find(".panel")[3].find(".bar-row")
        assertEquals(listOf("月1 件", "火2 件", "水3 件", "木4 件", "金5 件", "土6 件", "日0 件"), week.map { it.text })
        assertEquals(listOf("6"), week.map { it.find(".bar").single().attributes["max"] }.distinct())
        assertTrue(t.find(".bar").all { it.attributes["aria-hidden"] == "true" })
    }

    @Test
    fun theMonthsOfAYearLinkToTheirEntries() {
        server.stats = someStats()
        val t = app("/stats")
        assertEquals(listOf("2024年", "2022年"), t.find(".years").single().find("button").map { it.text }, "only years with entries")
        assertEquals("2024年", t.selectedYear())
        assertEquals(12, t.monthRows().size)
        assertEquals(listOf("1月9 件・900 文字", "2月29 件・12,345 文字", "3月0 件"), t.monthRows().take(3).map { it.text })
        assertEquals(listOf("9/31", "29/31", "0/31"), t.monthRows().take(3).map { r -> r.find(".bar").single().attributes.let { "${it["value"]}/${it["max"]}" } })
        assertEquals(2, t.find("a.bar-link").size, "an empty month leads nowhere")
        assertEquals("/search?from=2024-02-01&to=2024-02-29&stats=2024", t.find("a.bar-link")[1].attributes["href"])

        t.click(t.byText("2022年", "button"))
        assertEquals("/stats?year=2022", t.navigation.location)
        assertEquals("2022年", t.selectedYear())
        assertEquals("true", t.find(".year-selected").single().attributes["aria-pressed"])
        assertEquals("/search?from=2022-02-01&to=2022-02-28&stats=2022", t.find("a.bar-link").single().attributes["href"])
        assertEquals(1, t.http.requests.count { it.request.url == "/api/stats" }, "another year needs no request")
        assertEquals(listOf("/stats?year=2022"), t.navigation.history, "choosing a year is no step back")
        t.click(t.find("a.bar-link").single())
        assertEquals("/search?from=2022-02-01&to=2022-02-28&stats=2022", t.navigation.location)
        t.navigation.back()
        assertEquals("2022年", t.selectedYear(), "back from the search")
    }

    private fun TestApp.wayBack() = find("a").filter { it.text == "← 振り返りへ戻る" }

    @Test
    fun aMonthsEntriesLeadBackToItsYear() {
        server.stats = someStats()
        for (d in 1..12) server.add("2022-02-${d.toString().padStart(2, '0')}", "二月 $d")
        val t = app("/stats?year=2022")
        t.click(t.find("a.bar-link").single())
        assertTrue(t.text.contains("12 件見つかりました"))
        t.click(t.byText("次へ", "button"))
        assertEquals("/search?from=2022-02-01&to=2022-02-28&stats=2022&page=2", t.navigation.location)
        assertEquals("/stats?year=2022", t.wayBack().single().attributes["href"], "still there on the next page")
        t.click(t.find("a.card").first())
        t.click(t.byText("← 戻る", "button"))
        t.click(t.wayBack().single())
        assertEquals("/stats?year=2022", t.navigation.location)
        assertEquals("2022年", t.selectedYear())
    }

    @Test
    fun onlyASearchFromTheStatsPageLeadsBackThere() {
        for (path in listOf("/search", "/search?from=2022-02-01&to=2022-02-28", "/search?stats=")) assertTrue(app(path).wayBack().isEmpty(), path)
        val month = "/search?from=2022-02-01&to=2022-02-28&stats=2022"
        val t = app(month)
        assertEquals(1, t.wayBack().size, "also when opened directly")
        val before = t.http.requests.size
        t.submit(t.first("form.search-form"))
        assertEquals("/search?from=2022-02-01&to=2022-02-28", t.navigation.location)
        assertTrue(t.wayBack().isEmpty(), "a search of its own")
        assertEquals(before, t.http.requests.size, "the same entries: nothing to fetch")
        val h = app(month)
        h.type(h.first(".header-search").find("input").single(), "晴れ")
        h.submit(h.first(".header-search"))
        assertEquals("/search?q=%E6%99%B4%E3%82%8C", h.navigation.location)
        assertTrue(h.wayBack().isEmpty(), "the header's search too")
    }

    @Test
    fun theWayBackFollowsTheUrl() {
        val t = app("/search?from=2022-02-01&to=2022-02-28&stats=2022")
        // Jumping through the history from one month's search to another's: only the query changes.
        t.navigation.push("/search?from=2024-02-01&to=2024-02-29&stats=2024")
        t.navigation.push("/search")
        t.navigation.back()
        assertEquals("/stats?year=2024", t.wayBack().single().attributes["href"])
        t.navigation.back()
        assertEquals("/stats?year=2022", t.wayBack().single().attributes["href"])
    }

    @Test
    fun theYearComesFromTheUrlIfItHasEntries() {
        server.stats = someStats()
        assertEquals("2022年", app("/stats?year=2022").selectedYear())
        for (y in listOf("2023", "x", "")) assertEquals("2024年", app("/stats?year=$y").selectedYear(), y)
    }

    @Test
    fun theStatsPageWithoutEntriesOrWithAFailureSaysSo() {
        val empty = app("/stats")
        assertTrue(empty.text.contains("まだ日記がありません。"))
        assertTrue(empty.find(".panel").isEmpty())
        server.statsFail = true
        assertEquals("読み込みに失敗しました。", app("/stats").find(".notice-error").single().text)
    }

    @Test
    fun theStatsFollowChanges() {
        server.add("2024-03-10", "本文")
        server.stats = someStats()
        val t = app("/stats")
        t.click(t.byText("一覧", "a"))
        t.click(t.first(".card"))
        t.dialogs.answers += true
        server.stats = someStats(total = 1233)
        t.click(t.byText("削除", "button"))
        t.click(t.byText("振り返り", "a"))
        assertEquals("1,233 件", t.find(".figure-value").first().text)
    }

    @Test
    fun aFailedRefreshKeepsTheStatsAndIsTriedAgain() {
        server.stats = someStats()
        val t = app("/stats")
        t.click(t.byText("一覧", "a"))
        t.timers.advance(31_000)
        server.statsFail = true
        t.click(t.byText("振り返り", "a"))
        assertEquals("1,234 件", t.find(".figure-value").first().text)
        assertTrue(t.find(".notice-error").isEmpty())
        t.click(t.byText("一覧", "a"))
        server.statsFail = false
        server.stats = someStats(total = 1235)
        t.click(t.byText("振り返り", "a"))
        assertEquals("1,235 件", t.find(".figure-value").first().text)
    }

    @Test
    fun anUnchangedRefreshLeavesThePageAsItIs() {
        server.stats = someStats()
        val t = app("/stats")
        t.click(t.byText("一覧", "a"))
        t.timers.advance(31_000)
        t.http.auto = { if (it.url == "/api/stats") null else server.handle(it) }
        t.click(t.byText("振り返り", "a"))
        val button = t.byText("2022年", "button")
        t.http.open.single().answer(server)
        assertTrue(button === t.byText("2022年", "button"), "the focus would be lost")
    }

    @Test
    fun theStatsShowThatTheyAreLoading() {
        val t = app("/stats", manual = true)
        assertEquals(1, t.find(".spinner").size)
        t.http.open.single().answer(server)
        assertTrue(t.find(".spinner").isEmpty())
    }

    @Test
    fun theStatsAreFetchedAnewOnAnotherDay() {
        server.stats = someStats()
        val t = app("/stats")
        t.timers.advance(12 * 3_600_000L - 10_000) // 23:59:50
        t.click(t.byText("一覧", "a"))
        t.click(t.byText("振り返り", "a"))
        val before = t.http.requests.count { it.request.url == "/api/stats" }
        t.timers.advance(15_000)
        t.click(t.byText("一覧", "a"))
        t.click(t.byText("振り返り", "a"))
        assertEquals(before + 1, t.http.requests.count { it.request.url == "/api/stats" }, "still fresh, but the day has changed")
    }

    @Test
    fun deletingAsksFirst() {
        server.add("2024-03-10", "消す")
        val t = app("/2024-03-10")
        t.dialogs.answers += false
        t.click(t.byText("削除", "button"))
        assertEquals(listOf("この日記を削除しますか？"), t.dialogs.asked)
        assertTrue("2024-03-10" in server.entries)
        t.click(t.byText("削除", "button"))
        assertFalse("2024-03-10" in server.entries)
        assertEquals("/", t.navigation.location)
        assertEquals(listOf("日記を削除しました"), t.toasts())
        assertTrue(t.text.contains("まだ日記がありません。"), "the list was fetched again")
        t.timers.advance(3500)
        assertEquals(emptyList(), t.toasts())
    }

    @Test
    fun anUnknownEntryIsNotFound() {
        val t = app("/2024-01-01")
        assertTrue(t.text.contains("日記が見つかりませんでした。"))
    }

    @Test
    fun searchWritesTheUrlAndShowsTheCount() {
        server.add("2024-03-01", "晴れの日"); server.add("2024-03-02", "雨の日"); server.add("2024-03-03", "晴れ")
        val t = app("/")
        t.type(t.first("input[type=search]"), "  晴れ ")
        t.submit(t.first("form.header-search"))
        assertEquals("/search?q=%E6%99%B4%E3%82%8C", t.navigation.location)
        assertTrue(t.text.contains("2 件見つかりました"))
        assertEquals("晴れ", t.first("#q").properties["value"])
        t.type(t.first("#q"), "雨")
        t.submit(t.first("form.search-form"))
        assertTrue(t.text.contains("1 件見つかりました"))
        t.type(t.first("#q"), "なし")
        t.submit(t.first("form.search-form"))
        assertTrue(t.text.contains("該当する日記がありません。"))
    }

    // --- new entry ---

    @Test
    fun newEntryValidatesAndPosts() {
        val t = app("/new")
        assertEquals("2024-03-15", t.first("#date").properties["value"], "today in JST")
        t.submit(t.first("form.entry-form"))
        assertTrue(t.text.contains("本文を入力してください"))
        t.type(t.first("#date"), "2024-03-16")
        t.type(t.first("#body"), "明日の日記")
        t.submit(t.first("form.entry-form"))
        assertTrue(t.text.contains("未来の日付は選択できません"))
        t.type(t.first("#date"), "2024-03-14")
        t.submit(t.first("form.entry-form"))
        assertEquals("明日の日記", server.entries.getValue("2024-03-14").body)
        assertEquals("/2024-03-14", t.navigation.location)
        assertEquals(listOf("日記を投稿しました"), t.toasts())
        assertTrue(t.text.contains("明日の日記"), "the detail page shows the saved entry from the cache")
    }

    @Test
    fun anExistingEntryForTheDateOpensTheEditor() {
        server.add("2024-03-15", "もうある")
        val t = app("/new")
        assertEquals("/2024-03-15/edit", t.navigation.location)
        assertEquals("もうある", t.first("#body").properties["value"])
    }

    /** AUTOSAVE_CONFLICT_DESIGN problem A: the page's own autosaved entry must not switch the screen. */
    @Test
    fun theAutosavedEntryDoesNotReplaceTheEditor() {
        val t = app("/new")
        t.type(t.first("#body"), "今日は晴れ")
        t.timers.advance(30_000)
        assertEquals("今日は晴れ", server.entries.getValue("2024-03-15").body)
        assertTrue(t.text.contains("自動保存しました"))
        assertEquals(true, t.first("#date").properties["readOnly"], "the date is fixed once the entry exists")
        t.type(t.first("#body"), "今日は晴れ。散歩に行った。")
        t.timers.advance(10 * 60_000) // time passes (the original refetched on focus here)
        assertEquals("/new", t.navigation.location, "still on the new-entry page")
        assertEquals("今日は晴れ。散歩に行った。", t.first("#body").properties["value"])
        assertEquals("今日は晴れ。散歩に行った。", server.entries.getValue("2024-03-15").body, "the next autosave updated it")
        assertEquals(2L, server.entries.getValue("2024-03-15").version)
    }

    // --- autosave queue (AUTOSAVE_CONFLICT_DESIGN problem B) ---

    @Test
    fun overlappingSavesBecomeOneFollowUpWithTheLatestText() {
        server.add("2024-03-10", "元", version = 3)
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        t.type(t.first("#body"), "一")
        t.timers.advance(30_000) // autosave starts
        assertEquals(1, t.http.open.size)
        t.type(t.first("#body"), "一二")
        t.timers.advance(30_000) // a tick while saving: joins the next round
        t.type(t.first("#body"), "一二三")
        t.submit(t.first("form.entry-form")) // the button too
        assertEquals(1, t.http.open.size, "still one request in flight")
        t.http.open.single().answer(server)
        val follow = t.http.open.single()
        assertTrue(follow.request.body!!.contains("一二三") && follow.request.body!!.contains("\"version\":4"), follow.request.body)
        follow.answer(server)
        assertEquals("一二三", server.entries.getValue("2024-03-10").body)
        assertEquals(4, t.http.requests.count { !it.request.url.endsWith("/past") }, "the login state, get, first save, one follow-up")
        assertEquals("/2024-03-10", t.navigation.location, "the submit resolved with its round")
    }

    @Test
    fun aFailedRoundFailsOnlyItsOwnCallers() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        t.type(t.first("#body"), "一")
        t.timers.advance(30_000)
        t.type(t.first("#body"), "一二")
        t.submit(t.first("form.entry-form"))
        t.http.open.single().answer(server) // the autosave's round succeeds
        t.http.open.single().failNetwork() // the submit's round fails
        assertEquals(listOf("更新に失敗しました"), t.toasts())
        assertEquals("/2024-03-10/edit", t.navigation.location)
        assertTrue(t.text.contains("自動保存に失敗しました"))
    }

    @Test
    fun aConflictStopsAutosaveUntilResolved() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit")
        server.entries["2024-03-10"] = server.entries.getValue("2024-03-10").let { EntryDto(it.id, it.date, "別のタブ", 2, "", it.images, it.createdAt, it.updatedAt) }
        t.type(t.first("#body"), "自分の")
        t.timers.advance(30_000)
        assertTrue(t.text.contains("他のタブ/端末での変更を検知しました。"))
        assertEquals(true, t.first("button.submit").properties["disabled"])
        val requests = t.http.requests.size
        t.timers.advance(5 * 30_000)
        assertEquals(requests, t.http.requests.size, "no autosave while in conflict")

        // Save mine anyway: asks, then saves over version 2.
        t.dialogs.answers += true
        t.click(t.first("button.force"))
        assertEquals(listOf("サーバー上の他の変更を上書きして保存します。よろしいですか？"), t.dialogs.asked)
        assertEquals("自分の", server.entries.getValue("2024-03-10").body)
        assertEquals(3L, server.entries.getValue("2024-03-10").version)
        assertFalse(t.text.contains("他のタブ"))
    }

    @Test
    fun reloadingTakesTheServersText() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit")
        server.entries["2024-03-10"] = server.entries.getValue("2024-03-10").let { EntryDto(it.id, it.date, "別のタブ", 2, "", it.images, it.createdAt, it.updatedAt) }
        t.type(t.first("#body"), "自分の")
        t.timers.advance(30_000)
        t.click(t.first("button.reload"))
        assertEquals("別のタブ", t.first("#body").properties["value"])
        assertFalse(t.text.contains("他のタブ/端末"))
        assertFalse(t.navigation.wouldWarnOnClose, "the reloaded text counts as saved")
        t.type(t.first("#body"), "別のタブ＋追記")
        t.timers.advance(30_000)
        assertEquals("別のタブ＋追記", server.entries.getValue("2024-03-10").body)
    }

    private fun otherTabSaves(date: String, body: String) {
        server.entries[date] = server.entries.getValue(date).let { EntryDto(it.id, it.date, body, it.version + 1, "", it.images, it.createdAt, it.updatedAt) }
    }

    @Test
    fun aConflictFailsTheWaitingSaveWithoutSendingIt() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        otherTabSaves("2024-03-10", "別のタブ")
        t.type(t.first("#body"), "自分の")
        t.timers.advance(30_000)
        t.submit(t.first("form.entry-form")) // waits for the autosave
        t.http.open.single().answer(server)
        assertTrue(t.http.open.isEmpty(), "nothing more is sent until the conflict is resolved")
        assertEquals(listOf("他の変更と競合しました。最新の内容を確認してください"), t.toasts(), "the submit learns that it failed")
        assertFalse(t.text.contains("送信中..."))
        t.dialogs.answers += true
        t.click(t.first("button.force"))
        t.http.open.single().answer(server)
        assertEquals("自分の", server.entries.getValue("2024-03-10").body, "saving works again")
    }

    @Test
    fun reloadedTextIsShownByTheOtherPages() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10")
        t.click(t.byText("編集", "a"))
        otherTabSaves("2024-03-10", "別のタブ")
        t.type(t.first("#body"), "自分の")
        t.submit(t.first("form.entry-form"))
        t.click(t.first("button.reload"))
        t.click(t.byText("← 戻る", "button"))
        assertEquals("/2024-03-10", t.navigation.location)
        assertTrue(t.first(".entry-body").text.contains("別のタブ"))
        t.click(t.byText("編集", "a"))
        assertEquals("別のタブ", t.first("#body").properties["value"])
        t.type(t.first("#body"), "続き")
        t.submit(t.first("form.entry-form"))
        assertEquals("続き", server.entries.getValue("2024-03-10").body, "no second conflict")
    }

    @Test
    fun theDateIsFixedWhileTheEntryIsBeingCreated() {
        val t = app("/new", manual = true)
        t.http.open.single().answer(server) // nothing for today yet
        assertEquals(false, t.first("#date").properties["readOnly"])
        t.type(t.first("#body"), "本文")
        t.timers.advance(30_000)
        assertEquals(true, t.first("#date").properties["readOnly"], "the request already carries the date")
        t.http.open.single().failNetwork()
        assertEquals(false, t.first("#date").properties["readOnly"], "not created: the date can change again")
        t.timers.advance(30_000)
        t.http.open.single().answer(server)
        assertEquals(true, t.first("#date").properties["readOnly"])
    }

    /** Chrome: a calendar left open still picks a date after the input became read-only. */
    @Test
    fun aDatePickedWhileTheDateIsFixedIsPutBack() {
        server.add("2024-03-13", "別の日")
        val t = app("/new", manual = true)
        t.http.open.single().answer(server)
        t.type(t.first("#date"), "2024-03-14")
        t.http.open.single().answer(server)
        t.type(t.first("#body"), "本文")
        t.timers.advance(30_000)
        t.type(t.first("#date"), "2024-03-13") // while the entry is being created
        assertEquals("2024-03-14", t.first("#date").properties["value"])
        t.http.open.single().answer(server) // only the save: the other date was not asked for
        t.type(t.first("#date"), "2024-03-13") // and after it was created
        assertEquals("2024-03-14", t.first("#date").properties["value"])
        assertTrue(t.http.open.isEmpty())
        assertEquals("/new", t.navigation.location, "the other entry's editor does not open")
        assertEquals("本文", server.entries.getValue("2024-03-14").body)
        assertEquals("別の日", server.entries.getValue("2024-03-13").body)
    }

    @Test
    fun aDeletedEntryCanBeWrittenAgain() {
        server.add("2024-03-15", "消した本文")
        val t = app("/2024-03-15")
        t.dialogs.answers += true
        t.click(t.byText("削除", "button"))
        t.click(t.find("a").first { it.attributes["href"] == "/new" })
        assertEquals("/new", t.navigation.location, "the deleted entry does not open the editor")
        t.type(t.first("#body"), "書き直し")
        t.submit(t.first("form.entry-form"))
        assertEquals("書き直し", server.entries.getValue("2024-03-15").body)
    }

    @Test
    fun leavingWithUnsavedTextAsksAndCancelsTheRequestInFlight() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        assertFalse(t.navigation.wouldWarnOnClose)
        t.type(t.first("#body"), "書きかけ")
        assertTrue(t.navigation.wouldWarnOnClose)
        t.dialogs.answers += false
        t.click(t.byText("一覧", "a"))
        assertEquals(listOf(LEAVE_WARNING), t.dialogs.asked)
        assertEquals("/2024-03-10/edit", t.navigation.location)
        t.timers.advance(30_000) // a save starts
        t.dialogs.answers += true
        t.click(t.byText("一覧", "a"))
        assertEquals("/", t.navigation.location)
        assertEquals(1, t.http.cancelled, "the save in flight was aborted")
        t.timers.advance(5 * 30_000)
        assertTrue(t.http.requests.none { it.request.method == "PUT" && !it.task.isDone }, "no autosave after leaving")
    }

    @Test
    fun savedTextDoesNotAsk() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit")
        t.type(t.first("#body"), "保存済み")
        t.submit(t.first("form.entry-form"))
        assertEquals("/2024-03-10", t.navigation.location)
        assertEquals(emptyList(), t.dialogs.asked)
        assertEquals(listOf("日記を更新しました"), t.toasts())
        assertTrue(t.text.contains("保存済み"))
    }

    // --- images ---

    private fun file(name: String, type: String = "image/png", size: Long = 1000) = FileRef(name, size, type, null)

    @Test
    fun droppedImagesAreCheckedThenUploadedOneByOne() {
        server.add("2024-03-10", "写真の日")
        val t = app("/2024-03-10", manual = true)
        t.http.last().answer(server)
        val zone = t.first("label.dropzone")
        zone.dispatch(TestEvent("drop", files = listOf(file("memo.txt", "text/plain"))))
        assertTrue(t.text.contains("memo.txt: 画像ファイルのみ対応しています"))
        zone.dispatch(TestEvent("drop", files = listOf(file("huge.png", size = MAX_IMAGE_BYTES + 1))))
        assertTrue(t.text.contains("huge.png: ファイルサイズが大きすぎます（最大20MB）"))
        assertTrue(t.http.open.isEmpty(), "nothing was sent")

        zone.dispatch(TestEvent("drop", files = listOf(file("a.png"), file("b.png"))))
        assertTrue(t.text.contains("アップロード中..."))
        assertEquals(1, t.http.open.size, "one at a time")
        val first = t.http.open.single()
        assertEquals("/api/entries/2024-03-10/images", first.request.url)
        assertEquals("image", first.request.form!!.single().name)
        first.answer(server)
        t.http.open.single().answer(server)
        t.http.open.single().answer(server) // the entry is fetched again
        assertFalse(t.text.contains("アップロード中..."))
        assertEquals(listOf("a.png", "b.png"), t.find("img.image").map { it.attributes["alt"] })
        assertEquals("/data/images/00000000-0000-4000-8000-000000000001.png", t.find("img.image").first().attributes["src"])
    }

    @Test
    fun aRejectedUploadIsReported() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10")
        t.first("input[type=file]").dispatch(TestEvent("change", files = listOf(file("photo.jpg", "image/jpeg"))))
        assertEquals(listOf("対応していない画像形式です"), t.toasts())
    }

    @Test
    fun imagesAreRemovedAfterAsking() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10")
        t.first("label.dropzone").dispatch(TestEvent("drop", files = listOf(file("a.png"))))
        assertEquals(1, t.find("img.image").size)
        t.dialogs.answers += false
        t.click(t.first("button.image-remove"))
        assertEquals(1, t.find("img.image").size)
        t.click(t.first("button.image-remove"))
        assertEquals(listOf("この画像を削除しますか？", "この画像を削除しますか？"), t.dialogs.asked)
        assertTrue(t.find("img.image").isEmpty())
        assertTrue(server.entries.getValue("2024-03-10").images.isEmpty())
    }

    // --- import / export ---

    @Test
    fun theHeaderLinksToImportAndExport() {
        val t = app("/")
        assertEquals("/import", t.byText("インポート", "a").attributes["href"])
        t.click(t.byText("エクスポート", "a"))
        assertEquals("/export", t.navigation.location)
        assertEquals("/api/export", t.first("a.download").attributes["href"])
        t.type(t.first("#from"), "2024-01-01")
        t.type(t.first("#to"), "2024-03-31")
        assertEquals("/api/export?from=2024-01-01&to=2024-03-31", t.first("a.download").attributes["href"])
        assertEquals("", t.first("a.download").attributes["download"])
    }

    @Test
    fun theDetailPageDownloadsTheEntry() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10")
        assertEquals("/api/entries/2024-03-10/export", t.byText("ダウンロード", "a").attributes["href"])
    }

    @Test
    fun importingATextFileAsksBeforeOverwriting() {
        server.add("2024-03-10", "元")
        val t = app("/import")
        val input = t.find("input[type=file]")[1]
        input.dispatch(TestEvent("change", files = listOf(file("memo.md", "text/markdown"))))
        assertEquals(listOf(".txt ファイルのみ対応しています"), t.toasts())
        input.dispatch(TestEvent("change", files = listOf(file("20240310.txt", "text/plain"))))
        assertTrue(t.text.contains("20240310.txt"))
        t.click(t.byText("インポートする", "button"))
        assertTrue(t.text.contains("この日付にはすでに日記が存在します。上書きしますか？"))
        assertEquals("元", server.entries.getValue("2024-03-10").body)
        t.click(t.first("button.overwrite"))
        assertEquals("上書き", server.entries.getValue("2024-03-10").body)
        assertEquals("/2024-03-10", t.navigation.location)
        assertTrue(t.text.contains("上書き"), "the entry page shows the new text, not a cached old one")
    }

    @Test
    fun aZipImportReportsTextsAndImages() {
        val t = app("/import")
        val zone = t.find("label.dropzone")[0]
        zone.dispatch(TestEvent("drop", files = listOf(file("backup.tar", "application/x-tar"))))
        assertEquals(listOf(".zip ファイルのみ対応しています"), t.toasts())
        zone.dispatch(TestEvent("drop", files = listOf(file("backup.zip", "application/zip"))))
        t.click(t.byText("一括インポートする", "button"))
        assertTrue(t.text.contains("2件 インポートしました。"), t.text)
        assertTrue(t.text.contains("画像 1 枚を取り込みました。"))
        assertTrue(t.text.contains("2024-01-05"))
        assertTrue(t.text.contains("images/20240109/x.png：同じ日付のテキストがありません"))
        t.click(t.byText("別のファイルをインポート", "button"))
        assertFalse(t.text.contains("インポートしました。"))
    }

    @Test
    fun apiErrorsAreShownAsTheServerWordsThem() {
        val t = app("/new")
        server.add("2024-03-15", "別のタブで作った") // created after the page checked
        t.type(t.first("#body"), "x")
        t.submit(t.first("form.entry-form"))
        assertEquals(listOf("その日付にはすでに日記が存在します"), t.toasts())
    }

    // --- login (PLAN.md S1) ---

    @Test
    fun aLoginIsAskedForFirstWhenNeeded() {
        server.authRequired = true
        server.add("2024-03-10", "秘密の日記")
        val t = app("/2024-03-10")
        assertTrue(t.find(".header").isEmpty(), "no page before the login")
        assertFalse(t.text.contains("秘密の日記"))
        t.type(t.first("#password"), "wrong password")
        t.submit(t.first("form.login-form"))
        assertTrue(t.text.contains("パスワードが正しくありません"))
        t.type(t.first("#password"), "correct password")
        t.submit(t.first("form.login-form"))
        assertTrue(t.text.contains("秘密の日記"), "the page that was asked for")
        assertEquals("/2024-03-10", t.navigation.location)
        t.dialogs.answers += true
        t.click(t.byText("削除", "button"))
        assertEquals(listOf<String?>("tok"), server.tokensSent, "changes carry the CSRF token")
    }

    @Test
    fun anExpiredSessionKeepsWhatIsBeingWritten() {
        server.authRequired = true
        server.loggedIn = true
        server.add("2024-03-10", "本文")
        val t = app("/2024-03-10/edit")
        t.type(t.first("#body"), "本文と続き")
        server.loggedIn = false // the session ran out on the server
        t.timers.advance(30_000) // the autosave gets 401
        assertTrue(t.find(".overlay").isNotEmpty(), "a login dialog over the page")
        assertEquals("本文と続き", t.first("#body").properties["value"], "the text is still there")
        t.type(t.find("#password").single(), "correct password")
        t.submit(t.first("form.login-form"))
        assertTrue(t.find(".overlay").isEmpty())
        t.type(t.first("#body"), "本文と続きとまた続き")
        t.timers.advance(30_000)
        assertEquals("本文と続きとまた続き", server.entries.getValue("2024-03-10").body, "saving works again")
    }

    @Test
    fun loggingOutReturnsToTheLoginPage() {
        server.authRequired = true
        server.loggedIn = true
        server.add("2024-03-10", "本文")
        val t = app("/")
        assertTrue(t.text.contains("本文"))
        t.click(t.byText("ログアウト", "button"))
        assertFalse(server.loggedIn)
        assertTrue(t.find("form.login-form").isNotEmpty())
        assertFalse(t.text.contains("本文"))
    }

    @Test
    fun withTotpTheLoginAsksForTheCode() {
        server.authRequired = true
        server.totp = true
        server.add("2024-03-10", "秘密の日記")
        val t = app("/2024-03-10")
        val code = t.first("#code")
        assertEquals("one-time-code", code.attributes["autocomplete"])
        assertEquals("numeric", code.attributes["inputmode"])
        t.type(t.first("#password"), "correct password")
        t.type(code, "654321")
        t.submit(t.first("form.login-form"))
        assertTrue(t.text.contains("パスワードまたは確認コードが正しくありません"))
        assertEquals("", t.first("#code").properties["value"], "a used code is cleared")
        t.type(t.first("#code"), " 123456 ")
        t.submit(t.first("form.login-form"))
        assertEquals(listOf<String?>("654321", "123456"), server.codesSent)
        assertTrue(t.text.contains("秘密の日記"))
    }

    @Test
    fun withTotpTheCodeIsAskedAgainAfterALogout() {
        server.authRequired = true
        server.totp = true
        server.loggedIn = true
        server.add("2024-03-10", "秘密の日記")
        val t = app("/")
        t.click(t.byText("ログアウト", "button"))
        assertTrue(t.find("form.login-form").isNotEmpty())
        t.type(t.first("#password"), "correct password")
        t.type(t.first("#code"), "123456")
        t.submit(t.first("form.login-form"))
        assertEquals(listOf<String?>("123456"), server.codesSent)
        assertTrue(t.text.contains("秘密の日記"))
    }

    @Test
    fun theExpiryDialogAsksForACodeSetUpSinceThePageWasLoaded() {
        server.authRequired = true
        server.loggedIn = true
        server.add("2024-03-10", "本文")
        val t = app("/2024-03-10/edit")
        // `diary totp` and a restart while the page stays open: the session is gone, a code is needed.
        server.totp = true
        server.loggedIn = false
        t.type(t.first("#body"), "本文と続き")
        t.timers.advance(30_000)
        assertTrue(t.find(".overlay").isNotEmpty())
        t.type(t.first("#password"), "correct password")
        t.type(t.first("#code"), "123456")
        t.submit(t.first("form.login-form"))
        assertTrue(t.find(".overlay").isEmpty())
        assertEquals("本文と続き", t.first("#body").properties["value"])
    }

    @Test
    fun withoutTotpThereIsNoCodeField() {
        server.authRequired = true
        val t = app("/")
        assertTrue(t.find("#code").isEmpty())
    }

    @Test
    fun thePasswordIsChangedWithTheCurrentOne() {
        server.authRequired = true
        server.loggedIn = true
        val t = app("/settings")
        assertTrue(t.text.contains("パスワードの変更"))
        t.type(t.first("#current-password"), "correct password")
        t.type(t.first("#new-password"), "a new long password")
        t.type(t.first("#new-password-again"), "a new long passwordX")
        t.submit(t.first("form.password-form"))
        assertTrue(t.text.contains("新しいパスワードが一致しません"))
        assertEquals("correct password", server.password, "nothing was sent")
        t.type(t.first("#current-password"), "wrong")
        t.type(t.first("#new-password-again"), "a new long password")
        t.submit(t.first("form.password-form"))
        assertTrue(t.text.contains("パスワードが正しくありません"))
        t.type(t.first("#current-password"), "correct password")
        t.submit(t.first("form.password-form"))
        assertEquals("a new long password", server.password)
        assertTrue(t.toasts().contains("パスワードを変更しました"))
        assertEquals("", t.first("#current-password").properties["value"], "the fields are cleared")
        t.click(t.byText("ログアウト", "button"))
        assertEquals("tok2", server.tokensSent.last(), "the new session's token is used from now on")
    }

    @Test
    fun otherSessionsAreEndedWithThePasswordAgain() {
        server.authRequired = true
        server.loggedIn = true
        val t = app("/settings")
        assertEquals(2, t.find(".session").size)
        assertTrue(t.text.contains("198.51.100.7") && t.text.contains("この端末"))
        assertTrue(t.text.contains("2024年02月28日 21:00"))
        assertEquals(1, t.find(".end-session").size, "this session is ended by logging out, not here")
        t.click(t.first(".end-session"))
        assertTrue(t.text.contains("パスワードを入力してください"))
        t.type(t.first("#session-password"), "wrong")
        t.click(t.first(".end-session"))
        assertTrue(t.text.contains("パスワードが正しくありません"))
        assertEquals(2, server.sessions.size)
        t.type(t.first("#session-password"), "correct password")
        t.click(t.first(".end-session"))
        assertEquals(1, server.sessions.size)
        assertEquals(1, t.find(".session").size, "the list is read again")
        assertTrue(t.toasts().contains("1件のログインを終了しました"))
    }

    @Test
    fun anExpiredSessionOnTheSettingsPageAsksForTheLogin() {
        server.authRequired = true
        server.loggedIn = true
        val t = app("/settings")
        server.loggedIn = false // the session ran out on the server
        t.type(t.first("#current-password"), "correct password")
        t.type(t.first("#new-password"), "a new long password")
        t.type(t.first("#new-password-again"), "a new long password")
        t.submit(t.first("form.password-form"))
        assertTrue(t.find(".overlay").isNotEmpty(), "a login dialog over the page")
        assertEquals("correct password", server.password)
    }

    @Test
    fun aWrongPasswordOnTheSettingsPageIsNoExpiry() {
        server.authRequired = true
        server.loggedIn = true
        val t = app("/settings")
        t.type(t.first("#session-password"), "wrong")
        t.click(t.first(".end-session"))
        assertTrue(t.text.contains("パスワードが正しくありません"))
        assertTrue(t.find(".overlay").isEmpty(), "still logged in")
    }

    @Test
    fun withoutALoginTheSettingsPageSaysThereAreNone() {
        val t = app("/settings")
        assertTrue(t.text.contains("ログインなしで動かしているので、設定はありません"))
        assertTrue(t.find("form.password-form").isEmpty() && t.find(".session").isEmpty())
    }

    @Test
    fun withoutALoginThereIsNoLogoutButton() {
        val t = app("/")
        assertTrue(t.find(".logout").isEmpty())
        assertTrue(t.find("a").none { it.text.trim() == "設定" }, "and no settings")
        assertTrue(t.find("form.login-form").isEmpty())
    }

    // --- found by a review (2026-12-27) ---

    /** An editor in conflict: "元" was opened, another tab saved "別のタブ". */
    private fun conflicted(): TestApp {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit")
        otherTabSaves("2024-03-10", "別のタブ")
        t.type(t.first("#body"), "自分の")
        t.timers.advance(30_000)
        assertTrue(t.text.contains("他のタブ/端末"))
        return t
    }

    @Test
    fun forcingSavesEvenTheTextFromBeforeTheEdit() {
        val t = conflicted()
        t.type(t.first("#body"), "元")
        t.dialogs.answers += true
        t.click(t.first("button.force"))
        assertEquals("元", server.entries.getValue("2024-03-10").body)
        assertFalse(t.text.contains("他のタブ/端末"))
        t.type(t.first("#body"), "元＋追記")
        t.timers.advance(30_000)
        assertEquals("元＋追記", server.entries.getValue("2024-03-10").body, "autosave works again")
    }

    @Test
    fun aForcedSaveThatFailsIsSentAgain() {
        val t = conflicted()
        t.type(t.first("#body"), "元")
        val answer = t.http.auto
        t.http.auto = { 500 to "" }
        t.dialogs.answers += true
        t.click(t.first("button.force"))
        assertEquals("別のタブ", server.entries.getValue("2024-03-10").body)
        t.http.auto = answer
        t.timers.advance(30_000)
        assertEquals("元", server.entries.getValue("2024-03-10").body)
    }

    @Test
    fun forcingAnEmptyTextAsksForOneAndKeepsTheConflict() {
        val t = conflicted()
        t.type(t.first("#body"), " ")
        t.click(t.first("button.force"))
        assertTrue(t.dialogs.asked.isEmpty())
        assertTrue(t.text.contains("本文を入力してください"))
        t.type(t.first("#body"), "書き直し")
        t.dialogs.answers += true
        t.click(t.first("button.force"))
        assertEquals("書き直し", server.entries.getValue("2024-03-10").body)
    }

    @Test
    fun aCachedListGetsItsThumbnailsWhenTheRefetchArrives() {
        server.add("2024-03-10", "x")
        val t = app("/", manual = true)
        fun answerAll() { while (t.http.open.isNotEmpty()) t.http.open.first().answer(server) }
        answerAll()
        t.click(t.first("a.card")); answerAll()
        t.first("label.dropzone").dispatch(TestEvent("drop", files = listOf(file("a.png")))); answerAll()
        t.click(t.byText("一覧", "a"))
        assertTrue(t.find("img.thumb").isEmpty(), "the cached list")
        answerAll()
        assertEquals(listOf<String?>("a.png"), t.find("img.thumb").map { it.attributes["alt"] })
    }

    @Test
    fun aZipWithTheSameDateOrPathTwiceIsReported() {
        val skipped = """{"date":"2024-01-05","reason":"already_exists"}"""
        val image = """{"path":"images/x.png","reason":"unreadable"}"""
        server.zipResult = """{"data":{"imported":1,"skipped":[$skipped,$skipped],"images_imported":0,"images_skipped":[$image,$image]}}"""
        val t = app("/import")
        // Larger than the server's default limit: the page leaves the decision to the server.
        t.find("label.dropzone")[0].dispatch(TestEvent("drop", files = listOf(file("backup.zip", "application/zip", 3L shl 30))))
        t.click(t.byText("一括インポートする", "button"))
        assertEquals(listOf("1件インポートしました"), t.toasts())
        assertEquals(1, t.text.split("2024-01-05").size - 1)
        assertEquals(2, t.text.split("images/x.png：画像を読み込めません").size - 1)
    }

    // --- coroutines (PLAN.md 2.5, M9-9) ---

    @Test
    fun aSaveAskedForByACallerOfTheLastRoundIsNotSentBesideTheWaitingOne() {
        server.add("2024-03-10", "元")
        val t = TestApp("/")
        t.http.auto = null
        var body = "一"
        lateinit var auto: AutoSave
        t.render {
            auto = AutoSave(EntriesApi(t.http), diary.framework.ui.QueryClient(now = { 0 }), { "2024-03-10" }, { body },
                existingDate = "2024-03-10", initialBody = "元", initialVersion = 1)
        }
        val done = ArrayList<String>()
        auto.save().onDone { body = "三"; auto.save().onDone { done += "again" } }
        body = "二"
        auto.save().onDone { done += "waiting" }
        assertEquals(1, t.http.open.size)
        t.http.open.single().answer(server)
        assertEquals(1, t.http.open.size, "one request at a time")
        t.http.open.single().answer(server)
        assertEquals(0, t.http.open.size)
        assertEquals("三", server.entries.getValue("2024-03-10").body)
        assertEquals(setOf("again", "waiting"), done.toSet())
    }

    @Test
    fun uploadsGoOnAfterLeavingThePage() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10", manual = true)
        t.http.last().answer(server)
        t.first("label.dropzone").dispatch(TestEvent("drop", files = listOf(file("a.png"), file("b.png"))))
        t.click(t.byText("一覧", "a"))
        while (t.http.open.isNotEmpty()) t.http.open.first().answer(server)
        assertEquals(listOf("a.png", "b.png"), server.entries.getValue("2024-03-10").images.map { it.originalName })
        assertEquals(0, t.http.cancelled)
        assertEquals(listOf<String?>("a.png"), t.find("img.thumb").map { it.attributes["alt"] }, "the list shows them")
    }

    @Test
    fun aFailedUploadStopsTheRestAndShowsThoseBefore() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10")
        t.first("label.dropzone").dispatch(TestEvent("drop", files = listOf(file("a.png"), file("bad.gif"), file("c.png"))))
        assertEquals(listOf("対応していない画像形式です"), t.toasts())
        assertEquals(1, t.find(".image-item").size)
        assertFalse(t.text.contains("アップロード中"))
    }

    @Test
    fun aDeleteThatEndsAfterLeavingDoesNotMoveThePage() {
        server.add("2024-03-10", "x")
        val t = app("/2024-03-10", manual = true)
        t.http.last().answer(server)
        t.click(t.byText("削除", "button"))
        val delete = t.http.last()
        assertEquals("DELETE", delete.request.method)
        t.click(t.byText("新規投稿", "a"))
        delete.answer(server)
        assertEquals("/new", t.navigation.location)
        assertEquals(listOf("日記を削除しました"), t.toasts())
    }

    @Test
    fun aTextImportThatEndsAfterLeavingDoesNotMoveThePage() {
        val t = app("/import", manual = true)
        t.find("label.dropzone")[1].dispatch(TestEvent("drop", files = listOf(file("20240310.txt", "text/plain"))))
        t.click(t.byText("インポートする", "button"))
        val import = t.http.last()
        assertEquals("/api/import", import.request.url)
        t.click(t.byText("新規投稿", "a"))
        import.answer(server)
        assertEquals("/new", t.navigation.location)
        assertEquals(listOf("20240310.txt をインポートしました"), t.toasts())
    }

    @Test
    fun leavingDuringASubmitReportsNothing() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        t.type(t.first("#body"), "変更")
        t.submit(t.first("form.entry-form"))
        t.dialogs.answers += true
        t.click(t.byText("一覧", "a"))
        assertEquals("/", t.navigation.location)
        assertEquals(1, t.http.cancelled)
        assertEquals(emptyList(), t.toasts())
    }

    @Test
    fun aPasswordChangeIsFollowedToItsEndAfterLeaving() {
        server.authRequired = true
        server.loggedIn = true
        server.add("2024-03-10", "x")
        val t = app("/settings")
        t.type(t.first("#current-password"), "correct password")
        t.type(t.first("#new-password"), "another password")
        t.type(t.first("#new-password-again"), "another password")
        val auto = t.http.auto
        t.http.auto = { if (it.url == "/api/auth/password") null else server.handle(it) }
        t.submit(t.first("form.password-form"))
        val change = t.http.open.single()
        t.http.auto = auto
        t.click(t.byText("一覧", "a"))
        change.answer(server)
        t.click(t.first("a.card"))
        t.click(t.byText("削除", "button"))
        assertEquals("tok2", server.tokensSent.last(), "the new token is used")
    }

    // --- found by a review (2026-12-30) ---

    @Test
    fun textGivenUpWhenLeavingIsNotSavedAfterwards() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        t.type(t.first("#body"), "一")
        t.submit(t.first("form.entry-form"))
        t.type(t.first("#body"), "捨てる文")
        t.timers.advance(30_000) // joins the round after the submit
        t.dialogs.answers += true
        t.http.open.single().answer(server)
        assertEquals(listOf(LEAVE_WARNING), t.dialogs.asked)
        assertEquals("/2024-03-10", t.navigation.location)
        assertEquals(1, t.http.requests.count { it.request.method == "PUT" })
        assertEquals("一", server.entries.getValue("2024-03-10").body)
    }

    @Test
    fun aDeletedEntryIsLeftWhereverItIsShown() {
        for (link in listOf("編集", "一覧")) {
            server.add("2024-03-10", "x")
            val t = app("/2024-03-10", manual = true)
            t.http.last().answer(server)
            t.click(t.byText("削除", "button"))
            val delete = t.http.last()
            t.click(t.byText(link, "a"))
            if (link == "一覧") {
                t.http.open.first { it.request.url.startsWith("/api/entries?") }.answer(server)
                t.click(t.first("a.card"))
                assertEquals("/2024-03-10", t.navigation.location)
            }
            delete.answer(server)
            assertEquals("/", t.navigation.location, link)
        }
    }

    @Test
    fun aSaveThatFailsWithAJsErrorIsShownAndTriedAgain() {
        server.add("2024-03-10", "元")
        val t = app("/2024-03-10/edit", manual = true)
        t.http.last().answer(server)
        t.type(t.first("#body"), "変更")
        t.timers.advance(30_000)
        t.http.open.single().task.fail(Throwable("js error"))
        assertTrue(t.text.contains("自動保存に失敗しました"))
        t.timers.advance(30_000)
        t.http.open.single().answer(server)
        assertEquals("変更", server.entries.getValue("2024-03-10").body)
    }

    @Test
    fun theConflictButtonsWaitForTheReload() {
        val t = conflicted()
        t.http.auto = null
        t.click(t.first("button.reload"))
        val get = t.http.open.single()
        assertEquals(true, t.first("button.force").properties["disabled"])
        assertEquals(true, t.first("button.reload").properties["disabled"])
        get.failNetwork()
        assertEquals(false, t.first("button.force").properties["disabled"], "usable again after a failure")
        t.dialogs.answers += true
        t.click(t.first("button.reload"))
        t.http.open.single().answer(server)
        assertEquals("別のタブ", t.first("#body").properties["value"])
        assertFalse(t.text.contains("他のタブ/端末"))
    }
}

private fun String.format2(d: Int) = replace("%02d", d.toString().padStart(2, '0'))
