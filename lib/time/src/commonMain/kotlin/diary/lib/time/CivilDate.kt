package diary.lib.time

/**
 * A calendar date in the proleptic Gregorian calendar, years 0..9999 (PLAN.md 2.2): year 0 is a
 * leap year, and an entry may be dated in it, as in the original (PLAN.md 1.5).
 * Arithmetic uses Howard Hinnant's days-from-civil algorithm (epoch day 0 = 1970-01-01).
 */
class CivilDate private constructor(val year: Int, val month: Int, val day: Int) : Comparable<CivilDate> {

    val epochDay: Long get() = daysFromCivil(year, month, day)

    /** ISO weekday: 1 = Monday … 7 = Sunday. */
    val dayOfWeek: Int get() = (Math2.floorMod(epochDay + 3, 7) + 1).toInt()

    fun plusDays(n: Long): CivilDate = ofEpochDay(epochDay + n)

    /** `yyyy-MM-dd` */
    fun toIsoString(): String = buildString(10) {
        pad(year, 4); append('-'); pad(month, 2); append('-'); pad(day, 2)
    }

    /** `yyyyMMdd` */
    fun toCompactString(): String = buildString(8) { pad(year, 4); pad(month, 2); pad(day, 2) }

    override fun compareTo(other: CivilDate): Int = epochDay.compareTo(other.epochDay)
    override fun equals(other: Any?): Boolean =
        other is CivilDate && year == other.year && month == other.month && day == other.day
    override fun hashCode(): Int = (year * 13 + month) * 32 + day
    override fun toString(): String = toIsoString()

    companion object {
        const val MIN_YEAR = 0
        const val MAX_YEAR = 9999

        fun isLeapYear(y: Int): Boolean = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)

        fun lengthOfMonth(y: Int, m: Int): Int = when (m) {
            2 -> if (isLeapYear(y)) 29 else 28
            4, 6, 9, 11 -> 30
            else -> 31
        }

        /** Returns null for an invalid date (e.g. 2023-02-29) or a year outside 0..9999. */
        fun ofOrNull(year: Int, month: Int, day: Int): CivilDate? =
            if (year in MIN_YEAR..MAX_YEAR && month in 1..12 && day in 1..lengthOfMonth(year, month)) CivilDate(year, month, day)
            else null

        fun of(year: Int, month: Int, day: Int): CivilDate =
            ofOrNull(year, month, day) ?: throw IllegalArgumentException("invalid date: $year-$month-$day")

        fun ofEpochDay(epochDay: Long): CivilDate {
            val z = epochDay + 719468
            val era = Math2.floorDiv(z, 146097)
            val doe = z - era * 146097
            val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
            val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
            val mp = (5 * doy + 2) / 153
            val d = (doy - (153 * mp + 2) / 5 + 1).toInt()
            val m = (if (mp < 10) mp + 3 else mp - 9).toInt()
            val y = (yoe + era * 400 + if (m <= 2) 1 else 0).toInt()
            return ofOrNull(y, m, d) ?: throw IllegalArgumentException("epoch day out of range: $epochDay")
        }

        /** Parses exactly `yyyy-MM-dd` (ASCII digits only). */
        fun parseIsoOrNull(s: String): CivilDate? {
            if (s.length != 10 || s[4] != '-' || s[7] != '-') return null
            return ofOrNull(digits(s, 0, 4) ?: return null, digits(s, 5, 2) ?: return null, digits(s, 8, 2) ?: return null)
        }

        /** Parses exactly `yyyyMMdd` (ASCII digits only). */
        fun parseCompactOrNull(s: String): CivilDate? {
            if (s.length != 8) return null
            return ofOrNull(digits(s, 0, 4) ?: return null, digits(s, 4, 2) ?: return null, digits(s, 6, 2) ?: return null)
        }

        internal fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
            val y = (if (m <= 2) y0 - 1 else y0).toLong()
            val era = Math2.floorDiv(y, 400)
            val yoe = y - era * 400
            val mp = (m + 9) % 12
            val doy = (153 * mp + 2) / 5 + d - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146097 + doe - 719468
        }

        internal fun digits(s: String, from: Int, n: Int): Int? {
            var v = 0
            for (i in from until from + n) {
                val c = s[i]
                if (c !in '0'..'9') return null
                v = v * 10 + (c - '0')
            }
            return v
        }
    }
}

internal fun StringBuilder.pad(v: Int, width: Int) {
    val s = v.toString()
    repeat(width - s.length) { append('0') }
    append(s)
}

internal object Math2 {
    fun floorDiv(a: Long, b: Long): Long = (if (a >= 0) a else a - b + 1) / b
    fun floorMod(a: Long, b: Long): Long = a - floorDiv(a, b) * b
}
