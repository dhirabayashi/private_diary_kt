package diary.lib.time

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

class TimeTest {
    @Test
    fun epochDayRoundTrip() {
        assertEquals(0L, CivilDate.of(1970, 1, 1).epochDay)
        assertEquals(-719528L, CivilDate.of(0, 1, 1).epochDay)
        assertEquals(-719162L, CivilDate.of(1, 1, 1).epochDay)
        assertEquals(2932896L, CivilDate.of(9999, 12, 31).epochDay)
        var d = CivilDate.of(0, 1, 1)
        val last = CivilDate.of(9999, 12, 31)
        var expected = d.epochDay
        while (d < last) {
            assertEquals(expected, d.epochDay)
            assertEquals(d, CivilDate.ofEpochDay(expected))
            d = d.plusDays(1); expected++
        }
    }

    @Test
    fun leapYearsAndMonthEnds() {
        assertEquals("2024-02-29", CivilDate.of(2024, 2, 28).plusDays(1).toIsoString())
        assertEquals("2023-03-01", CivilDate.of(2023, 2, 28).plusDays(1).toIsoString())
        assertEquals("2000-02-29", CivilDate.of(2000, 3, 1).plusDays(-1).toIsoString())
        assertEquals("1900-02-28", CivilDate.of(1900, 3, 1).plusDays(-1).toIsoString())
        assertNull(CivilDate.ofOrNull(2023, 2, 29))
        assertNull(CivilDate.ofOrNull(2024, 4, 31))
        assertNull(CivilDate.ofOrNull(-1, 12, 31))
        assertEquals("0000-02-29", CivilDate.of(0, 3, 1).plusDays(-1).toIsoString())
        assertNull(CivilDate.ofOrNull(2024, 13, 1))
    }

    @Test
    fun parsing() {
        assertEquals(CivilDate.of(2026, 12, 5), CivilDate.parseIsoOrNull("2026-12-05"))
        assertEquals(CivilDate.of(2026, 12, 5), CivilDate.parseCompactOrNull("20261205"))
        for (bad in listOf("2026-1-05", "2026/12/05", "2026-12-5 ", "２０２６-12-05", "2026-02-30", "+026-12-05", "")) {
            assertNull(CivilDate.parseIsoOrNull(bad), bad)
        }
        assertNull(CivilDate.parseCompactOrNull("2026125"))
        assertNull(CivilDate.parseCompactOrNull("20260230"))
    }

    @Test
    fun weekday() {
        assertEquals(4, CivilDate.of(1970, 1, 1).dayOfWeek) // Thursday
        assertEquals(6, CivilDate.of(2026, 12, 5).dayOfWeek) // Saturday
    }

    @Test
    fun rfc3339LikeGo() {
        val i = Instant.fromEpochSeconds(1764925200, 123_450_000) // 2025-12-05T09:00:00.12345Z
        assertEquals("2025-12-05T18:00:00.12345+09:00", DateTime.ofInstant(i, DateTime.JST).formatRfc3339Nano())
        assertEquals("2025-12-05T18:00:00+09:00", DateTime.ofInstant(i, DateTime.JST).formatRfc3339())
        assertEquals("2025-12-05T09:00:00Z", DateTime.ofInstant(Instant.fromEpochSeconds(1764925200), 0).formatRfc3339Nano())
        assertEquals("1969-12-31T23:59:59.999999999Z", DateTime.ofInstant(Instant.fromEpochSeconds(-1, 999_999_999), 0).formatRfc3339Nano())
    }

    @Test
    fun rfc3339Parse() {
        val t = DateTime.parseRfc3339OrNull("2025-12-05T18:00:00.12345+09:00")!!
        assertEquals(Instant.fromEpochSeconds(1764925200, 123_450_000), t.toInstant())
        assertEquals("2025-12-05T18:00:00.12345+09:00", t.formatRfc3339Nano())
        assertEquals(0, DateTime.parseRfc3339OrNull("2025-12-05T09:00:00Z")!!.offsetSeconds)
        assertEquals(-5 * 3600 - 30 * 60, DateTime.parseRfc3339OrNull("2025-12-05T09:00:00-05:30")!!.offsetSeconds)
        for (bad in listOf("2025-12-05T09:00:00", "2025-12-05 09:00:00Z", "2025-12-05T24:00:00Z", "2025-12-05T09:00:60Z",
            "2025-12-05T09:00:00.Z", "2025-12-05T09:00:00.1234567890Z", "2025-12-05T09:00:00+0900", "2025-12-05T09:00:00Zx")) {
            assertNull(DateTime.parseRfc3339OrNull(bad), bad)
        }
    }

    @Test
    fun httpDate() {
        assertEquals("Sun, 06 Nov 1994 08:49:37 GMT", HttpDate.format(Instant.fromEpochSeconds(784111777)))
    }
}
