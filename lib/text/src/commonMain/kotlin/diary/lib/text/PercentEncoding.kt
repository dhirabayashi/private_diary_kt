package diary.lib.text

/** RFC 3986 percent-encoding. Decoding is strict: malformed escapes or non-UTF-8 results give null. */
object PercentEncoding {
    private const val HEX = "0123456789ABCDEF"

    /** Decodes `%XX` escapes (and `+` as space when [plusAsSpace]); the result must be valid UTF-8. */
    fun decode(s: String, plusAsSpace: Boolean = false): String? {
        if ('%' !in s && !(plusAsSpace && '+' in s)) return s
        val out = ByteArray(s.length * 3)
        var n = 0
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '%' -> {
                    if (i + 2 >= s.length) return null
                    val h = Ascii.hexValue(s[i + 1])
                    val l = Ascii.hexValue(s[i + 2])
                    if (h < 0 || l < 0) return null
                    out[n++] = (h * 16 + l).toByte()
                    i += 3
                }
                plusAsSpace && c == '+' -> { out[n++] = ' '.code.toByte(); i++ }
                else -> {
                    // Copy the char as UTF-8 (the input is already a decoded String).
                    val end = if (c.isHighSurrogate() && i + 1 < s.length) i + 2 else i + 1
                    val bytes = s.substring(i, end).encodeToByteArray()
                    bytes.copyInto(out, n); n += bytes.size
                    i = end
                }
            }
        }
        return Utf8.decodeOrNull(out, 0, n)
    }

    /** Encodes everything except RFC 3986 unreserved characters. */
    fun encodeComponent(s: String): String = buildString {
        for (b in s.encodeToByteArray()) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (Ascii.isAlpha(c) || Ascii.isDigit(c) || c == '-' || c == '.' || c == '_' || c == '~') append(c)
            else { append('%'); append(HEX[v shr 4]); append(HEX[v and 15]) }
        }
    }
}
