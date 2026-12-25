package diary.server.entries

import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.data.DataStore
import diary.framework.data.SchemaMismatchException
import diary.framework.di.get
import diary.framework.web.TestClient
import diary.framework.web.WebApp
import diary.lib.db.Database
import diary.lib.db.open
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.AppConfig
import diary.server.appContainer
import diary.server.buildWebApp
import diary.server.openDataStore
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * What the compatibility scenario cannot pin down: a controlled clock, image rows (uploads come in
 * M4), limits, and the startup checks. The behaviour shared with the original is in compat-tests.
 */
class EntryApiTest {
    private class FixedClock(var now: Instant) : Clock {
        override fun now() = now
    }

    // 2024-03-14T15:30:00.123456789Z = 2024-03-15 00:30 in JST: the day has just changed in Japan, not in UTC.
    private val clock = FixedClock(Instant.parse("2024-03-14T15:30:00.123456789Z"))
    private val store: DataStore = openDataStore(Database.inMemory(), clock)

    /** Every request must release the DB snapshots it read (storage v2 cannot checkpoint past them). */
    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")
    private val imageDir = kotlin.io.path.createTempDirectory("entry-images")
    private val files = diary.server.images.ImageStore(imageDir)
    private val client = TestClient(diary.server.testWebApp(store, clock, files))

    @Test
    fun todayIsTheJapaneseDate() {
        assertEquals(201, client.post("/api/entries", """{"date":"2024-03-15","body":"x"}""").status)
        val r = client.post("/api/entries", """{"date":"2024-03-16","body":"x"}""")
        assertEquals(400, r.status)
        assertTrue(r.text.contains("FUTURE_DATE"))
    }

    @Test
    fun timestampsAreJstWithTheFractionOnlyWhenJustMade() {
        val created = client.post("/api/entries", """{"date":"2024-03-15","body":"x"}""").text
        assertTrue(created.contains("\"created_at\":\"2024-03-15T00:30:00.123456789+09:00\""), created)
        val read = client.get("/api/entries/2024-03-15").text
        assertTrue(read.contains("\"created_at\":\"2024-03-15T00:30:00+09:00\""), read)
        clock.now = Instant.parse("2024-03-14T16:00:00.5Z")
        val updated = client.put("/api/entries/2024-03-15", """{"body":"y","version":1}""").text
        assertTrue(updated.contains("\"created_at\":\"2024-03-15T00:30:00+09:00\""), updated)
        assertTrue(updated.contains("\"updated_at\":\"2024-03-15T01:00:00.5+09:00\""), updated)
    }

    @Test
    fun imagesAreListedInUploadOrderAndGoWithTheEntry() {
        client.post("/api/entries", """{"date":"2024-03-15","body":"x"}""")
        store.transaction {
            for ((name, order) in listOf("b.png" to 0L, "a.png" to 0L, "c.png" to -1L)) {
                insert(Images) {
                    it[Images.entryId] = 1
                    it[Images.filename] = "f-$name"
                    it[Images.originalName] = name
                    it[Images.sortOrder] = order
                    it[Images.createdAt] = "2024-03-15T00:30:00+09:00"
                }
            }
        }
        val text = client.get("/api/entries/2024-03-15").text
        assertTrue(Regex("c\\.png.*b\\.png.*a\\.png").containsMatchIn(text), text)
        assertTrue(text.contains("""{"id":3,"entry_id":1,"filename":"f-c.png","original_name":"c.png","order":-1,"created_at":"2024-03-15T00:30:00+09:00"}"""), text)
        assertEquals(204, client.delete("/api/entries/2024-03-15").status)
        assertEquals(0, store.read { count(Images) })
    }

    @Test
    fun anEntryWithoutImagesHasNoImagesMember() {
        client.post("/api/entries", """{"date":"2024-03-15","body":""}""")
        val text = client.get("/api/entries").text
        assertFalse(text.contains("images"), text)
        assertFalse(text.contains("preview"), "an empty preview is left out like Go's omitempty: $text")
    }

    private fun addEntries(vararg dates: String) = store.transaction {
        for (d in dates) insert(Entries) {
            it[Entries.date] = d
            it[Entries.body] = "body of $d"
            it[Entries.version] = 1
            it[Entries.createdAt] = "2024-03-15T00:30:00+09:00"
            it[Entries.updatedAt] = "2024-03-15T00:30:00+09:00"
        }
    }

    private fun past(date: String): List<String> {
        val r = client.get("/api/entries/$date/past")
        assertEquals(200, r.status, r.text)
        return Regex("\"entry_date\":\"([^\"]*)\"").findAll(r.text).map { it.groupValues[1] }.toList()
    }

    @Test
    fun pastListsTheSameDayOfEarlierYearsNewestFirst() {
        addEntries(
            "2024-03-15", "2023-03-15", "2020-03-15", "1999-03-15", "0000-03-15", // the day itself, and gaps between the years
            "2023-03-14", "2023-03-16", "2022-03-14", "2021-12-31", "2019-01-01", "2018-03-16", // neighbours and years without the day
        )
        assertEquals(listOf("2023-03-15", "2020-03-15", "1999-03-15", "0000-03-15"), past("2024-03-15"))
        assertEquals(listOf("2020-03-15", "1999-03-15", "0000-03-15"), past("2023-03-15"), "no later years")
        assertEquals(listOf("2023-03-16", "2018-03-16"), past("2024-03-16"), "the day itself needs no entry")
        assertEquals(emptyList(), past("0000-03-15"))
        assertEquals("""{"data":[]}""", client.get("/api/entries/2024-07-01/past").text.trim())
    }

    @Test
    fun pastOfALeapDayIsOnlyLeapDays() {
        addEntries("2020-02-29", "2023-02-28", "2023-03-01", "2022-02-28", "2016-02-29")
        assertEquals(listOf("2020-02-29", "2016-02-29"), past("2024-02-29"))
        assertEquals(listOf("2023-02-28", "2022-02-28"), past("2024-02-28"))
    }

    @Test
    fun pastEntriesLookLikeThoseOfTheList() {
        addEntries("2023-03-15")
        store.transaction {
            insert(Images) {
                it[Images.entryId] = 1
                it[Images.filename] = "f.png"
                it[Images.originalName] = "a.png"
                it[Images.sortOrder] = 0
                it[Images.createdAt] = "2024-03-15T00:30:00+09:00"
            }
        }
        val listed = client.get("/api/entries").text.substringAfter("[").substringBeforeLast("]")
        assertTrue(listed.contains("\"preview\":\"body of 2023-03-15\"") && listed.contains("f.png"), listed)
        assertEquals("""{"data":[$listed]}""", client.get("/api/entries/2024-03-15/past").text.trim())
    }

    @Test
    fun pastRejectsABadDate() {
        for (d in listOf("2023-02-29", "20240315", "x")) {
            val r = client.get("/api/entries/$d/past")
            assertEquals(400, r.status, d)
            assertEquals("""{"error":{"code":"INVALID_DATE","message":"日付の形式が正しくありません"}}""", r.text.trim())
        }
    }

    @Test
    fun requestBodiesHaveALimit() {
        val r = client.post("/api/entries", """{"date":"2024-03-15","body":"${"x".repeat(1_100_000)}"}""")
        assertEquals(413, r.status)
        assertEquals("""{"error":{"code":"PAYLOAD_TOO_LARGE","message":"リクエストが大きすぎます（上限1MB）"}}""" + "\n", r.text)
    }

    @Test
    fun internalErrorsHideTheirDetails() {
        store.transaction { execute("INSERT INTO entries (entry_date, body, version, created_at, updated_at) VALUES ('2024-01-01', '', 1, 'not a time', 'x')") }
        val r = client.get("/api/entries/2024-01-01")
        assertEquals(500, r.status)
        assertEquals("""{"error":{"code":"INTERNAL_ERROR","message":"内部エラーが発生しました"}}""" + "\n", r.text)
    }

    @Test
    fun headIsNotAnsweredOnApiRoutes() {
        assertEquals(405, client.request("HEAD", "/api/entries").status)
    }

    @Test
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun migrationsRunOnceAndDataSurvivesARestart() {
        val dir = createTempDirectory("entries")
        try {
            val path = dir.resolve("diary.db").toString()
            fun start() = appContainer(AppConfig(ConfigReader(ConfigSource(mapOf("DIARY_DB_PATH" to path, "DIARY_AUTH" to "off"), emptyList()))), Logger("t", MemoryLogSink()), clock)
            start().use { c ->
                assertEquals(201, TestClient(c.get<WebApp>()).post("/api/entries", """{"date":"2024-03-15","body":"残る"}""").status)
            }
            start().use { c ->
                assertTrue(TestClient(c.get<WebApp>()).get("/api/entries/2024-03-15").text.contains("残る"))
                val versions = c.get<DataStore>().read { query("SELECT version FROM schema_migrations") { it[0].toString() } }
                assertEquals(listOf("1", "2", "3"), versions)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun aSchemaThatDoesNotMatchStopsTheStart() {
        val dir = createTempDirectory("entries")
        try {
            val path = dir.resolve("diary.db")
            Database.open(path).use { db ->
                openDataStore(db, clock)
                db.withConnection { it.execute("CREATE INDEX entries_body ON entries (body)") }
            }
            val e = assertFailsWith<SchemaMismatchException> { openDataStore(Database.open(path).also { closeLater = it }, clock) }
            assertEquals(listOf("index entries_body on entries is not in the definition"), e.problems)
        } finally {
            closeLater?.close()
            dir.deleteRecursively()
        }
    }

    private var closeLater: Database? = null

    @Test
    fun atoiBehavesLikeGo() {
        val cases = mapOf(
            "" to 0L, "5" to 5L, "+5" to 5L, "-5" to -5L, "05" to 5L, "abc" to 0L, " 5" to 0L, "5 " to 0L, "2.0" to 0L, "1_0" to 0L,
            "0x10" to 0L, "+" to 0L, "-" to 0L, "9223372036854775807" to Long.MAX_VALUE, "9223372036854775808" to Long.MAX_VALUE,
            "-9223372036854775808" to Long.MIN_VALUE, "-9223372036854775809" to Long.MIN_VALUE, "99999999999999999999" to Long.MAX_VALUE,
            // Overflow of the unsigned value is reported before a later bad character is seen; below it, the bad character wins.
            "99999999999999999999x" to Long.MAX_VALUE, "9223372036854775808x" to 0L, "-99999999999999999999x" to Long.MIN_VALUE,
        )
        for ((s, want) in cases) assertEquals(want, GoStrconv.atoiIgnoringError(s), "'$s'")
    }

    @Test
    fun goQuoting() {
        assertEquals("'x'", GoJsonErrors.quoteRune('x'.code))
        assertEquals("'\\''", GoJsonErrors.quoteRune('\''.code))
        assertEquals("'\"'", GoJsonErrors.quoteRune('"'.code))
        assertEquals("'\\x01'", GoJsonErrors.quoteRune(1))
        assertEquals("'\\x7f'", GoJsonErrors.quoteRune(0x7f))
        assertEquals("'\\u0085'", GoJsonErrors.quoteRune(0x85))
        assertEquals("'\\u00a0'", GoJsonErrors.quoteRune(0xa0))
        assertEquals("'é'", GoJsonErrors.quoteRune(0xe9))
        assertEquals("'😀'", GoJsonErrors.quoteRune(0x1F600))
        assertEquals("'\\U000f0000'", GoJsonErrors.quoteRune(0xF0000))
    }
}
