package diary.web

import diary.lib.time.CivilDate

/** `2024-03-15` → `2024年03月15日`, as the original shows dates. */
fun formatDate(date: String): String {
    val parts = date.split('-')
    if (parts.size != 3) return date
    return "${parts[0]}年${parts[1]}月${parts[2]}日"
}

/** `2024-03-15T10:00:00+09:00` → `2024年03月15日 10:00` (the server writes times in JST). */
fun formatDateTime(time: String): String {
    if (time.length < 16 || time[10] != 'T') return time
    return formatDate(time.substring(0, 10)) + " " + time.substring(11, 16)
}

/** How many years [earlier] is before [date], both `yyyy-MM-dd` on the same day of the year: `3年前`. */
fun yearsBefore(earlier: String, date: String): String = "${date.substring(0, 4).toInt() - earlier.substring(0, 4).toInt()}年前"

/** `1234567` → `1,234,567` (for counts, so never negative). */
fun formatCount(n: Long): String = n.toString().reversed().chunked(3).joinToString(",").reversed()

/** Today in Japan (`yyyy-MM-dd`), from epoch milliseconds. */
fun todayJst(epochMillis: Long): String =
    CivilDate.ofEpochDay(Math.floorDiv(epochMillis / 1000 + 9 * 3600, 86_400L)).toIsoString()

private object Math {
    fun floorDiv(a: Long, b: Long): Long = (if (a >= 0) a else a - b + 1) / b
}
