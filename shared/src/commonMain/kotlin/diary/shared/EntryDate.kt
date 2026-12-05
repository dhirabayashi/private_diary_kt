package diary.shared

/**
 * The date of a diary entry, `yyyy-MM-dd` (PLAN.md 1.5). Validation follows the original exactly:
 * Go's `time.Parse("2006-01-02", s)` — four ASCII digits for the year (so year 0000 is accepted),
 * two each for month and day, the day within the month (year 0 is a leap year in Go's proleptic
 * calendar) — and then `s > today` as a string comparison rejects future dates.
 */
object EntryDate {
    enum class Check { OK, INVALID, FUTURE }

    fun check(s: String, today: String): Check {
        if (!isValid(s)) return Check.INVALID
        return if (s > today) Check.FUTURE else Check.OK
    }

    fun isValid(s: String): Boolean {
        if (s.length != 10 || s[4] != '-' || s[7] != '-') return false
        val year = digits(s, 0, 4) ?: return false
        val month = digits(s, 5, 2) ?: return false
        val day = digits(s, 8, 2) ?: return false
        if (month !in 1..12) return false
        return day in 1..daysIn(year, month)
    }

    private fun daysIn(year: Int, month: Int): Int = when (month) {
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    private fun digits(s: String, from: Int, n: Int): Int? {
        var v = 0
        for (i in from until from + n) {
            val c = s[i]
            if (c !in '0'..'9') return null
            v = v * 10 + (c - '0')
        }
        return v
    }
}
