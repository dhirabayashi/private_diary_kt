package diary.lib.time

import kotlin.time.Instant

/**
 * A date and time at a fixed UTC offset. There is no time-zone database (PLAN.md 2.2): the app
 * always uses [JST] (+09:00).
 */
class DateTime(
    val date: CivilDate,
    val hour: Int,
    val minute: Int,
    val second: Int,
    val nanosecond: Int,
    val offsetSeconds: Int,
) {
    init {
        require(hour in 0..23 && minute in 0..59 && second in 0..59 && nanosecond in 0..999_999_999) { "invalid time" }
        require(offsetSeconds % 60 == 0 && offsetSeconds in -18 * 3600..18 * 3600) { "invalid offset" }
    }

    val epochSeconds: Long get() = date.epochDay * 86400 + hour * 3600 + minute * 60 + second - offsetSeconds

    fun toInstant(): Instant = Instant.fromEpochSeconds(epochSeconds, nanosecond)

    /**
     * RFC 3339 with the fraction formatted like Go's `time.RFC3339Nano` (what Go's `time.Time` marshals
     * to JSON): trailing zeros removed, no fraction at all when it is zero; `Z` for UTC.
     */
    fun formatRfc3339Nano(): String = format(fraction = true)

    /** RFC 3339 without a fraction (Go's `time.RFC3339`). */
    fun formatRfc3339(): String = format(fraction = false)

    private fun format(fraction: Boolean): String = buildString(35) {
        append(date.toIsoString()); append('T')
        pad(hour, 2); append(':'); pad(minute, 2); append(':'); pad(second, 2)
        if (fraction && nanosecond != 0) {
            append('.')
            append(buildString { pad(nanosecond, 9) }.trimEnd('0'))
        }
        if (offsetSeconds == 0) append('Z') else {
            append(if (offsetSeconds < 0) '-' else '+')
            val abs = if (offsetSeconds < 0) -offsetSeconds else offsetSeconds
            pad(abs / 3600, 2); append(':'); pad(abs / 60 % 60, 2)
        }
    }

    override fun equals(other: Any?): Boolean =
        other is DateTime && date == other.date && hour == other.hour && minute == other.minute &&
            second == other.second && nanosecond == other.nanosecond && offsetSeconds == other.offsetSeconds
    override fun hashCode(): Int = epochSeconds.hashCode() * 31 + nanosecond
    override fun toString(): String = formatRfc3339Nano()

    companion object {
        const val JST: Int = 9 * 3600

        fun ofInstant(instant: Instant, offsetSeconds: Int): DateTime {
            val local = instant.epochSeconds + offsetSeconds
            val day = Math2.floorDiv(local, 86400)
            val sod = (local - day * 86400).toInt()
            return DateTime(CivilDate.ofEpochDay(day), sod / 3600, sod / 60 % 60, sod % 60, instant.nanosecondsOfSecond, offsetSeconds)
        }

        /**
         * Parses RFC 3339 `yyyy-MM-ddTHH:mm:ss[.fraction](Z|±HH:MM)`. Accepts `t`/`z` in lower case as the
         * RFC allows; rejects leap seconds and anything else.
         */
        fun parseRfc3339OrNull(s: String): DateTime? {
            if (s.length < 20) return null
            val date = CivilDate.parseIsoOrNull(s.substring(0, 10)) ?: return null
            if (s[10] != 'T' && s[10] != 't' || s[13] != ':' || s[16] != ':') return null
            val h = CivilDate.digits(s, 11, 2) ?: return null
            val mi = CivilDate.digits(s, 14, 2) ?: return null
            val se = CivilDate.digits(s, 17, 2) ?: return null
            var i = 19
            var nanos = 0
            if (s[i] == '.') {
                val start = ++i
                while (i < s.length && s[i] in '0'..'9') i++
                val n = i - start
                if (n == 0 || n > 9) return null
                nanos = CivilDate.digits(s, start, n)!!
                repeat(9 - n) { nanos *= 10 }
            }
            if (i >= s.length) return null
            val offset = when (s[i]) {
                'Z', 'z' -> { if (i + 1 != s.length) return null; 0 }
                '+', '-' -> {
                    if (i + 6 != s.length || s[i + 3] != ':') return null
                    val oh = CivilDate.digits(s, i + 1, 2) ?: return null
                    val om = CivilDate.digits(s, i + 4, 2) ?: return null
                    if (oh > 23 || om > 59) return null
                    (oh * 3600 + om * 60) * (if (s[i] == '-') -1 else 1)
                }
                else -> return null
            }
            if (h > 23 || mi > 59 || se > 59) return null
            return DateTime(date, h, mi, se, nanos, offset)
        }
    }
}
