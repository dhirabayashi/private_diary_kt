package diary.lib.time

import kotlin.time.Instant

/** HTTP dates (RFC 9110 5.6.7): only the IMF-fixdate form is produced. */
object HttpDate {
    private val DAYS = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MONTHS = arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** e.g. `Sun, 06 Nov 1994 08:49:37 GMT` */
    fun format(instant: Instant): String {
        val t = DateTime.ofInstant(instant, 0)
        return buildString(29) {
            append(DAYS[t.date.dayOfWeek - 1]); append(", ")
            pad(t.date.day, 2); append(' '); append(MONTHS[t.date.month - 1]); append(' '); pad(t.date.year, 4); append(' ')
            pad(t.hour, 2); append(':'); pad(t.minute, 2); append(':'); pad(t.second, 2); append(" GMT")
        }
    }
}
