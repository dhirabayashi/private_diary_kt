package diary.lib.json

/**
 * Streaming JSON writer. String escaping matches Go's `encoding/json` (PLAN.md 1.5: same output as
 * Go even though comparisons ignore escaping): `<`, `>`, `&`, U+2028 and U+2029 as `\uXXXX`, the short
 * escapes `\" \\ \b \f \n \r \t`, other control characters as `\u00XX`, and unpaired surrogates as `�`.
 */
class JsonWriter(private val out: StringBuilder = StringBuilder()) {
    // One entry per open container: true while no element has been written yet.
    private val first = ArrayList<Boolean>()
    private var afterName = false

    private fun beforeValue() {
        if (afterName) { afterName = false; return }
        if (first.isNotEmpty()) {
            if (first[first.size - 1]) first[first.size - 1] = false else out.append(',')
        }
    }

    fun beginObject(): JsonWriter { beforeValue(); out.append('{'); first.add(true); return this }
    fun endObject(): JsonWriter { first.removeAt(first.size - 1); out.append('}'); return this }
    fun beginArray(): JsonWriter { beforeValue(); out.append('['); first.add(true); return this }
    fun endArray(): JsonWriter { first.removeAt(first.size - 1); out.append(']'); return this }

    fun name(name: String): JsonWriter {
        beforeValue()
        writeString(name)
        out.append(':')
        afterName = true
        return this
    }

    fun value(s: String): JsonWriter { beforeValue(); writeString(s); return this }
    fun value(n: Long): JsonWriter { beforeValue(); out.append(n); return this }
    fun value(n: Int): JsonWriter { beforeValue(); out.append(n); return this }
    fun value(b: Boolean): JsonWriter { beforeValue(); out.append(b); return this }
    fun nullValue(): JsonWriter { beforeValue(); out.append("null"); return this }

    fun value(v: JsonValue): JsonWriter {
        when (v) {
            JsonNull -> nullValue()
            is JsonBoolean -> value(v.value)
            is JsonNumber -> { beforeValue(); out.append(v.raw) }
            is JsonString -> value(v.value)
            is JsonArray -> { beginArray(); v.items.forEach { value(it) }; endArray() }
            is JsonObject -> { beginObject(); v.members.forEach { (k, x) -> name(k); value(x) }; endObject() }
        }
        return this
    }

    override fun toString(): String = out.toString()

    private fun writeString(s: String) {
        out.append('"')
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c == '\b' -> out.append("\\b")
                c == '\u000C' -> out.append("\\f")
                c < ' ' || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ' -> unicodeEscape(c)
                c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate() -> { out.append(c).append(s[i + 1]); i++ }
                c.isSurrogate() -> out.append("\\ufffd")
                else -> out.append(c)
            }
            i++
        }
        out.append('"')
    }

    private fun unicodeEscape(c: Char) {
        val hex = "0123456789abcdef"
        out.append("\\u")
        val v = c.code
        out.append(hex[v shr 12 and 15]).append(hex[v shr 8 and 15]).append(hex[v shr 4 and 15]).append(hex[v and 15])
    }
}

fun JsonValue.toJsonString(): String = JsonWriter().value(this).toString()
