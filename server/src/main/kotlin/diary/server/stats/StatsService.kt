package diary.server.stats

import diary.framework.data.DataStore
import diary.framework.data.asc
import diary.framework.data.select
import diary.framework.web.Responses
import diary.framework.web.RouteBuilder
import diary.lib.db.SqlValue
import diary.lib.time.CivilDate
import diary.lib.time.DateTime
import diary.server.entries.Entries
import diary.shared.ApiCodecs
import diary.shared.MonthStats
import diary.shared.StatsDto
import diary.shared.Streaks
import kotlin.time.Clock

/** The figures of the "振り返り" page (PLAN.md 2.8), computed on every request; nothing is stored. */
class StatsService(private val store: DataStore, private val clock: Clock = Clock.System) {
    fun stats(): StatsDto {
        val today = DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339().substring(0, 10)
        // One snapshot, so the months and the days agree.
        val (months, dates) = store.read {
            val months = query(
                "SELECT SUBSTR(entry_date, 1, 7) AS month, COUNT(*), SUM(LENGTH(body)) FROM entries GROUP BY SUBSTR(entry_date, 1, 7) ORDER BY month",
            ) { MonthStats((it[0] as SqlValue.Text).value, (it[1] as SqlValue.Int).value, (it[2] as SqlValue.Int).value) }
            months to list(Entries.select(Entries.date).orderBy(Entries.date.asc())) { it[Entries.date] }
        }
        val days = dates.mapNotNull(CivilDate::parseIsoOrNull)
        val weekdays = LongArray(7)
        for (d in days) weekdays[d.dayOfWeek - 1]++
        return StatsDto(
            total = months.sumOf { it.entries },
            characters = months.sumOf { it.characters },
            firstDate = dates.firstOrNull(),
            streaks = streaks(days, CivilDate.parseIsoOrNull(today)!!),
            months = months,
            weekdays = weekdays.toList(),
        )
    }

    companion object {
        /**
         * The runs of consecutive days in [days] (ascending, no duplicates). The current one ends on
         * [today], or on the day before while today has no entry yet. Of equally long ones the
         * newest is the longest.
         */
        internal fun streaks(days: List<CivilDate>, today: CivilDate): Streaks {
            var run = 0L
            var previous = Long.MIN_VALUE
            var toToday = 0L
            var toYesterday = 0L
            var longest = 0L
            var end = 0L
            for (d in days) {
                val day = d.epochDay
                run = if (day - 1 == previous) run + 1 else 1
                previous = day
                if (day == today.epochDay) toToday = run
                if (day == today.epochDay - 1) toYesterday = run
                if (run >= longest) { longest = run; end = day }
            }
            fun iso(epochDay: Long) = if (longest == 0L) null else CivilDate.ofEpochDay(epochDay).toIsoString()
            return Streaks(if (toToday > 0) toToday else toYesterday, longest, iso(end - longest + 1), iso(end))
        }
    }
}

private val STATS = ApiCodecs.data(ApiCodecs.STATS)

/** `GET /api/stats`: new in this version (PLAN.md 2.8). */
fun RouteBuilder.statsRoutes(service: StatsService) {
    get("/api/stats") { Responses.json(200, STATS, service.stats()) }
}
