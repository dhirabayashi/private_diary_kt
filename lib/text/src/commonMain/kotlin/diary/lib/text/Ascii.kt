package diary.lib.text

/** ASCII-only character helpers (locale-independent, unlike some stdlib functions on the JVM). */
object Ascii {
    fun isDigit(c: Char): Boolean = c in '0'..'9'
    fun isAlpha(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'
    fun isHexDigit(c: Char): Boolean = isDigit(c) || c in 'a'..'f' || c in 'A'..'F'
    fun hexValue(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    fun toLower(c: Char): Char = if (c in 'A'..'Z') c + 32 else c
    fun toLower(s: String): String = buildString(s.length) { s.forEach { append(toLower(it)) } }
    fun equalsIgnoreCase(a: String, b: String): Boolean =
        a.length == b.length && a.indices.all { toLower(a[it]) == toLower(b[it]) }

    /** Parses a non-negative decimal of ASCII digits only (no sign, no spaces); null on overflow or junk. */
    fun parseNonNegativeLong(s: String): Long? {
        if (s.isEmpty() || s.length > 19) return null
        var n = 0L
        for (c in s) {
            if (!isDigit(c)) return null
            val d = c - '0'
            if (n > (Long.MAX_VALUE - d) / 10) return null
            n = n * 10 + d
        }
        return n
    }
}
