package diary.server.entries

import diary.lib.json.JsonArray
import diary.lib.json.JsonBoolean
import diary.lib.json.JsonNull
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.json.JsonSyntaxContext
import diary.lib.json.JsonSyntaxException
import diary.lib.json.JsonValue
import diary.lib.text.Utf8

/** A request body Go's decoder would reject; [message] is Go's error text (PLAN.md 1.5). */
class GoJsonException(message: String) : Exception(message)

/**
 * The request structs of the original handlers and how Go's `json.NewDecoder(r.Body).Decode(&req)`
 * fills them (PLAN.md 1.5). Only the first JSON value is read; keys match the field names exactly
 * or ignoring case (with Unicode simple folding, so `ſ` matches `s` and the Kelvin sign `K` matches
 * `k`); unknown keys and `null` values are ignored; a later duplicate wins; a missing field keeps
 * its zero value. The error texts are those of Go 1.27 as recorded in the golden data.
 */
class GoStruct(private val fields: List<Field>) {
    enum class Kind(val goName: String) { STRING("string"), INT("int") }

    class Field(val json: String, val goName: String, val kind: Kind)

    /** Go's `reflect.Type.String()` of the anonymous struct, as it appears in errors. */
    private val typeName: String =
        "struct { " + fields.joinToString("; ") { "${it.goName} ${it.kind.goName} \"json:\\\"${it.json}\\\"\"" } + " }"

    /** The decoded values: String for STRING fields, Long for INT fields. */
    class Values internal constructor(private val map: Map<String, Any>) {
        fun string(name: String): String = map[name] as String
        fun long(name: String): Long = map[name] as Long
    }

    fun decode(body: ByteArray): Values {
        val value = try {
            JsonParser.parseFirst(body).first
        } catch (e: JsonSyntaxException) {
            throw GoJsonException(GoJsonErrors.syntax(e, body))
        }
        val out = HashMap<String, Any>()
        for (f in fields) out[f.json] = if (f.kind == Kind.STRING) "" else 0L
        when (value) {
            JsonNull -> Unit
            is JsonObject -> {
                var firstError: String? = null
                for ((key, v) in value.members) {
                    val f = fields.firstOrNull { it.json == key } ?: fields.firstOrNull { fold(it.json) == fold(key) } ?: continue
                    if (v == JsonNull) continue
                    val decoded = convert(v, f)
                    if (decoded is Failure) {
                        if (firstError == null) firstError = "json: cannot unmarshal ${decoded.what} into Go struct field .${f.json} of type ${f.kind.goName}"
                    } else {
                        out[f.json] = decoded
                    }
                }
                firstError?.let { throw GoJsonException(it) }
            }
            else -> throw GoJsonException("json: cannot unmarshal ${kindOf(value)} into Go value of type $typeName")
        }
        return Values(out)
    }

    private class Failure(val what: String)

    private fun convert(v: JsonValue, f: Field): Any = when (f.kind) {
        Kind.STRING -> if (v is JsonString) v.value else Failure(kindOf(v))
        Kind.INT -> when (v) {
            is JsonNumber -> parseInt64(v.raw) ?: Failure("number ${v.raw}")
            else -> Failure(kindOf(v))
        }
    }

    private fun kindOf(v: JsonValue): String = when (v) {
        is JsonString -> "string"
        is JsonNumber -> "number"
        is JsonBoolean -> "bool"
        is JsonArray -> "array"
        is JsonObject -> "object"
        JsonNull -> "null"
    }

    /** Go's `strconv.ParseInt(s, 10, 64)` on a JSON number: integers only, within 64 bits. */
    private fun parseInt64(raw: String): Long? {
        val neg = raw.startsWith('-')
        val digits = if (neg) raw.substring(1) else raw
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        var v = 0L
        for (c in digits) {
            val d = c - '0'
            // Accumulate negatively: the negative range is one larger.
            if (v < (Long.MIN_VALUE + d) / 10) return null
            v = v * 10 - d
        }
        return if (neg) v else if (v == Long.MIN_VALUE) null else -v
    }

    /** Folds a key the way Go matches it to an ASCII field name. */
    private fun fold(s: String): String = buildString(s.length) {
        for (c in s) append(
            when (c) {
                in 'A'..'Z' -> c + 32
                'ſ' -> 's' // LATIN SMALL LETTER LONG S
                'K' -> 'k' // KELVIN SIGN
                else -> c
            },
        )
    }

    companion object {
        /** `POST /api/entries`. */
        val CREATE = GoStruct(listOf(Field("date", "Date", Kind.STRING), Field("body", "Body", Kind.STRING)))

        /** `PUT /api/entries/{date}`. */
        val UPDATE = GoStruct(listOf(Field("body", "Body", Kind.STRING), Field("version", "Version", Kind.INT)))
    }
}

/** Go's texts for JSON syntax errors, from lib/json's description of where parsing stopped. */
internal object GoJsonErrors {
    fun syntax(e: JsonSyntaxException, input: ByteArray): String {
        fun ch() = quoteAt(input, e.offset)
        return when (e.context) {
            JsonSyntaxContext.EMPTY_INPUT -> "EOF"
            JsonSyntaxContext.UNEXPECTED_END -> "unexpected EOF"
            JsonSyntaxContext.MAX_DEPTH -> "exceeded max depth"
            JsonSyntaxContext.BEGIN_VALUE -> "invalid character ${ch()} looking for beginning of value"
            JsonSyntaxContext.BEGIN_OBJECT_KEY -> "invalid character ${ch()} looking for beginning of object key string"
            JsonSyntaxContext.AFTER_OBJECT_KEY -> "invalid character ${ch()} after object key"
            JsonSyntaxContext.AFTER_OBJECT_VALUE -> "invalid character ${ch()} after object key:value pair"
            JsonSyntaxContext.AFTER_ARRAY_ELEMENT -> "invalid character ${ch()} after array element"
            JsonSyntaxContext.AFTER_TOP_LEVEL -> "invalid character ${ch()} after top-level value"
            JsonSyntaxContext.IN_STRING -> "invalid character ${ch()} in string"
            JsonSyntaxContext.IN_NUMBER, JsonSyntaxContext.AFTER_DECIMAL_POINT, JsonSyntaxContext.IN_EXPONENT ->
                "invalid character ${ch()} in numeric literal"
            JsonSyntaxContext.IN_LITERAL -> "invalid character ${ch()} in literal ${e.literal} (expecting ${quoteRune(e.expecting!!.code)})"
            JsonSyntaxContext.IN_STRING_ESCAPE -> "invalid escape sequence `\\${runeText(input, e.offset)}` in string"
            JsonSyntaxContext.IN_UNICODE_ESCAPE -> {
                // From the backslash: `\u` and four characters, as far as the input goes.
                var start = e.offset
                while (start > 0 && input[start].toInt() != '\\'.code) start--
                "invalid escape sequence `${input.decodeToString(start, minOf(input.size, start + 6))}` in string"
            }
        }
    }

    private fun runeText(b: ByteArray, i: Int): String {
        val len = Utf8.sequenceLength(b, i, b.size)
        return if (len < 0) "\\x" + hex2(b[i].toInt() and 0xFF) else b.decodeToString(i, i + len)
    }

    /** The character at [i] the way Go prints it: a valid UTF-8 sequence as `strconv.QuoteRune`, a bad byte as `'\xNN'`. */
    fun quoteAt(b: ByteArray, i: Int): String {
        val len = Utf8.sequenceLength(b, i, b.size)
        if (len < 0) return "'\\x" + hex2(b[i].toInt() and 0xFF) + "'"
        val s = b.decodeToString(i, i + len)
        val cp = if (s.length == 2) 0x10000 + ((s[0].code - 0xD800) shl 10) + (s[1].code - 0xDC00) else s[0].code
        return quoteRune(cp)
    }

    /** Go's `strconv.QuoteRune`. */
    fun quoteRune(cp: Int): String {
        val body = when (cp) {
            '\''.code -> "\\'"
            '\\'.code -> "\\\\"
            0x07 -> "\\a"
            0x08 -> "\\b"
            0x0C -> "\\f"
            '\n'.code -> "\\n"
            '\r'.code -> "\\r"
            '\t'.code -> "\\t"
            0x0B -> "\\v"
            else -> when {
                isPrint(cp) -> if (cp >= 0x10000) {
                    val v = cp - 0x10000
                    charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
                } else cp.toChar().toString()
                cp < 0x20 || cp == 0x7F -> "\\x" + hex2(cp)
                cp < 0x10000 -> "\\u" + cp.toString(16).padStart(4, '0')
                else -> "\\U" + cp.toString(16).padStart(8, '0')
            }
        }
        return "'$body'"
    }

    /**
     * Go's `strconv.IsPrint`: letters, marks, numbers, punctuation, symbols and the ASCII space.
     * Outside the BMP, where the common stdlib has no character categories, everything but private
     * use and tag characters counts as printable (only error messages for such input could differ).
     */
    private fun isPrint(cp: Int): Boolean {
        if (cp < 0x80) return cp in 0x20..0x7E
        if (cp >= 0x10000) return cp < 0xE0000 && cp !in 0xF0000..0x10FFFF
        return when (cp.toChar().category) {
            CharCategory.CONTROL, CharCategory.FORMAT, CharCategory.SURROGATE, CharCategory.PRIVATE_USE,
            CharCategory.UNASSIGNED, CharCategory.LINE_SEPARATOR, CharCategory.PARAGRAPH_SEPARATOR, CharCategory.SPACE_SEPARATOR -> false
            else -> true
        }
    }

    private fun hex2(v: Int) = v.toString(16).padStart(2, '0')
}
