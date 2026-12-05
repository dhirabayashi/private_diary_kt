package diary.shared

/**
 * Text functions with Go's definitions (PLAN.md 1.5), where Kotlin's differ: `trim()` uses another
 * notion of white space, and `String.length` counts UTF-16 units instead of code points.
 */
object GoText {
    /** Go's `unicode.IsSpace`: Latin-1 spaces plus the Unicode White_Space property. */
    fun isSpace(cp: Int): Boolean = when (cp) {
        '\t'.code, '\n'.code, 0x0B, 0x0C, '\r'.code, ' '.code, 0x85, 0xA0 -> true
        0x1680, 0x2028, 0x2029, 0x202F, 0x205F, 0x3000 -> true
        else -> cp in 0x2000..0x200A
    }

    /** Go's `strings.TrimSpace`. */
    fun trimSpace(s: String): String {
        var start = 0
        while (start < s.length) {
            val cp = codePointAt(s, start)
            if (!isSpace(cp)) break
            start += charCount(cp)
        }
        var end = s.length
        while (end > start) {
            val cp = codePointBefore(s, end)
            if (!isSpace(cp)) break
            end -= charCount(cp)
        }
        return s.substring(start, end)
    }

    /** Go's `utf8.RuneCountInString` for valid text: the number of code points. */
    fun runeCount(s: String): Int {
        var n = 0
        var i = 0
        while (i < s.length) { i += charCount(codePointAt(s, i)); n++ }
        return n
    }

    /** The first [n] code points of [s]. */
    fun takeRunes(s: String, n: Int): String {
        var i = 0
        var k = 0
        while (i < s.length && k < n) { i += charCount(codePointAt(s, i)); k++ }
        return s.substring(0, i)
    }

    internal fun codePointAt(s: String, i: Int): Int {
        val c = s[i]
        if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
            return 0x10000 + ((c.code - 0xD800) shl 10) + (s[i + 1].code - 0xDC00)
        }
        return c.code
    }

    private fun codePointBefore(s: String, end: Int): Int {
        val c = s[end - 1]
        if (c.isLowSurrogate() && end >= 2 && s[end - 2].isHighSurrogate()) {
            return 0x10000 + ((s[end - 2].code - 0xD800) shl 10) + (c.code - 0xDC00)
        }
        return c.code
    }

    internal fun charCount(cp: Int) = if (cp >= 0x10000) 2 else 1
}

/** The list preview (PLAN.md 1.5): trimmed with Go's rules, at most 100 code points, then `...`. */
object Preview {
    const val LENGTH = 100

    fun of(body: String): String {
        val t = GoText.trimSpace(body)
        return if (GoText.runeCount(t) <= LENGTH) t else GoText.takeRunes(t, LENGTH) + "..."
    }
}
