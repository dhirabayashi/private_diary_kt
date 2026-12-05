package diary.web

import diary.lib.time.CivilDate

/** `2024-03-15` → `2024年03月15日`, as the original shows dates. */
fun formatDate(date: String): String {
    val parts = date.split('-')
    if (parts.size != 3) return date
    return "${parts[0]}年${parts[1]}月${parts[2]}日"
}

/** Today in Japan (`yyyy-MM-dd`), from epoch milliseconds. */
fun todayJst(epochMillis: Long): String =
    CivilDate.ofEpochDay(Math.floorDiv(epochMillis / 1000 + 9 * 3600, 86_400L)).toIsoString()

private object Math {
    fun floorDiv(a: Long, b: Long): Long = (if (a >= 0) a else a - b + 1) / b
}
