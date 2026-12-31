package diary.server.stats

import diary.framework.data.DataStore
import diary.framework.web.TestClient
import diary.lib.db.Database
import diary.lib.time.CivilDate
import diary.server.entries.Entries
import diary.server.openDataStore
import diary.server.testWebApp
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** `GET /api/stats` (PLAN.md 2.8). */
class StatsApiTest {
    private class FixedClock(var now: Instant) : Clock {
        override fun now() = now
    }

    // 2024-03-15 00:30 in JST; still the 14th in UTC.
    private val clock = FixedClock(Instant.parse("2024-03-14T15:30:00Z"))
    private val store: DataStore = openDataStore(Database.inMemory(), clock)
    private val client = TestClient(testWebApp(store, clock))

    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")

    private fun add(vararg entries: Pair<String, String>) = store.transaction {
        for ((d, b) in entries) insert(Entries) {
            it[Entries.date] = d
            it[Entries.body] = b
            it[Entries.version] = 1
            it[Entries.createdAt] = "2024-03-15T00:30:00+09:00"
            it[Entries.updatedAt] = "2024-03-15T00:30:00+09:00"
        }
    }

    private fun stats(): String = client.get("/api/stats").also { assertEquals(200, it.status, it.text) }.text.trim()
    private fun current() = Regex("\"current\":(\\d+)").find(stats())!!.groupValues[1].toInt()

    @Test
    fun withoutEntriesEverythingIsZero() {
        assertEquals("""{"data":{"total":0,"characters":0,"streaks":{"current":0,"longest":0},"months":[],"weekdays":[0,0,0,0,0,0,0]}}""", stats())
    }

    @Test
    fun countsEntriesAndCodePoints() {
        // Fri, Thu, Thu (a leap day), Wed, Sun; not inserted in order. An empty text is an entry too.
        add("2024-03-15" to "日記\n 𠮷", "2024-03-14" to "", "2024-02-29" to "abc", "2024-02-28" to "de", "2022-12-25" to "x")
        assertEquals(
            """{"data":{"total":5,"characters":11,"first_date":"2022-12-25",""" +
                """"streaks":{"current":2,"longest":2,"longest_from":"2024-03-14","longest_to":"2024-03-15"},""" +
                """"months":[{"month":"2022-12","entries":1,"characters":1},{"month":"2024-02","entries":2,"characters":5},{"month":"2024-03","entries":2,"characters":5}],""" +
                """"weekdays":[0,0,1,2,1,0,1]}}""",
            stats(),
        )
    }

    @Test
    fun theCurrentStreakWaitsForTodaysEntry() {
        add("2024-03-12" to "x", "2024-03-13" to "x", "2024-03-14" to "x")
        assertEquals(3, current(), "today is still to be written")
        add("2024-03-15" to "x")
        assertEquals(4, current())
        clock.now = Instant.parse("2024-03-15T15:00:00Z")
        assertEquals(4, current(), "the next day in Japan")
        clock.now = Instant.parse("2024-03-16T15:00:00Z")
        assertEquals(0, current(), "a day was missed")
    }

    @Test
    fun streaksCrossMonthsYearsAndLeapDays() {
        add("0000-02-29" to "x", "0000-03-01" to "x", "2023-12-31" to "x", "2024-01-01" to "x", "2024-02-28" to "x", "2024-02-29" to "x", "2024-03-01" to "x")
        assertEquals("""{"current":0,"longest":3,"longest_from":"2024-02-28","longest_to":"2024-03-01"}""", stats().substringAfter("\"streaks\":").substringBefore(",\"months\""))
    }

    @Test
    fun yearZeroCountsLikeAnyOther() {
        add("0000-12-30" to "x", "0000-12-31" to "x", "0001-01-01" to "x")
        val s = stats()
        assertTrue(s.contains(""""streaks":{"current":0,"longest":3,"longest_from":"0000-12-30","longest_to":"0001-01-01"}"""), s)
        assertTrue(s.contains(""""weekdays":[1,0,0,0,0,1,1]"""), s)
    }

    /** Entries of the future come only from outside the API, or a clock set back. */
    @Test
    fun entriesOfTheFutureDoNotCountAsCurrent() {
        add("2024-03-15" to "x", "2024-03-16" to "x", "2024-03-17" to "x")
        assertEquals(1, current())
        assertTrue(stats().contains("\"longest\":3"))
    }

    @Test
    fun theFiguresAgreeWhileEntriesAreAdded() {
        val start = CivilDate.of(2020, 1, 1)
        val writer = thread { for (i in 0L until 300) add(start.plusDays(i).toIsoString() to "x") }
        var checks = 0
        while (writer.isAlive || checks == 0) {
            val s = stats()
            val total = Regex("\"total\":(\\d+)").find(s)!!.groupValues[1].toLong()
            assertEquals(total, s.substringAfter("\"weekdays\":[").substringBefore("]").split(",").sumOf { it.toLong() }, s)
            checks++
        }
        writer.join()
    }

    /** Against a plain definition: walk back day by day from every end. */
    @Test
    fun streaksMatchTheDefinition() {
        val random = Random(5)
        val today = CivilDate.of(2024, 3, 15)
        repeat(2000) {
            val days = (-30L..2L).filter { random.nextInt(4) > 0 }.map { today.plusDays(it) }
            val set = days.map { it.epochDay }.toSet()
            fun back(from: Long) = generateSequence(from) { it - 1 }.takeWhile { it in set }.count().toLong()
            val s = StatsService.streaks(days, today)
            assertEquals(back(today.epochDay).takeIf { it > 0 } ?: back(today.epochDay - 1), s.current)
            val end = days.maxWithOrNull(compareBy({ back(it.epochDay) }, { it }))
            assertEquals(end?.let { back(it.epochDay) } ?: 0L, s.longest)
            assertEquals(end?.toIsoString(), s.longestTo)
            assertEquals(end?.plusDays(1 - s.longest)?.toIsoString(), s.longestFrom)
        }
    }

    @Test
    fun onlyGetIsAnswered() {
        assertEquals(405, client.post("/api/stats", "{}").status)
    }
}
