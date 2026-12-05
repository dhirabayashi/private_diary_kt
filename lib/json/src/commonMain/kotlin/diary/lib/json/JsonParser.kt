package diary.lib.json

import diary.lib.text.Utf8

/**
 * Where the parser was when it met an unexpected byte. The names follow the states of Go's
 * `encoding/json` scanner so that the server can reproduce Go's error messages (PLAN.md 1.5).
 */
enum class JsonSyntaxContext {
    /** Input empty or whitespace only. */
    EMPTY_INPUT,
    /** Input ended inside a value. */
    UNEXPECTED_END,
    BEGIN_VALUE,
    BEGIN_OBJECT_KEY,
    AFTER_OBJECT_KEY,
    AFTER_OBJECT_VALUE,
    AFTER_ARRAY_ELEMENT,
    IN_STRING,
    IN_STRING_ESCAPE,
    IN_UNICODE_ESCAPE,
    IN_NUMBER,
    AFTER_DECIMAL_POINT,
    IN_EXPONENT,
    /** Inside `true` / `false` / `null`; see [JsonSyntaxException.literal] and [JsonSyntaxException.expecting]. */
    IN_LITERAL,
    AFTER_TOP_LEVEL,
    MAX_DEPTH,
}

class JsonSyntaxException(
    val context: JsonSyntaxContext,
    /** Byte offset of the offending byte (or of the end of input). */
    val offset: Int,
    /** The offending byte (0..255), or -1 at end of input / for [JsonSyntaxContext.MAX_DEPTH]. */
    val found: Int,
    val literal: String? = null,
    val expecting: Char? = null,
) : Exception("JSON syntax error at byte $offset: $context" + if (found >= 0) " (byte 0x${found.toString(16)})" else "")

data class JsonLimits(
    /** Maximum nesting of arrays and objects. Go's `encoding/json` uses 10000. */
    val maxDepth: Int = 10_000,
)

/**
 * RFC 8259 parser over UTF-8 bytes. Iterative (an explicit stack instead of recursion), so deep input
 * cannot overflow the thread stack.
 *
 * Strings: invalid UTF-8 bytes and unpaired `\u` surrogates become U+FFFD, as in Go. Control characters
 * below U+0020 must be escaped.
 */
object JsonParser {
    /** Parses exactly one value; anything but whitespace after it is an error. */
    fun parse(input: ByteArray, limits: JsonLimits = JsonLimits()): JsonValue {
        val p = Parser(input, limits)
        val v = p.parseValue()
        p.skipWs()
        if (p.pos < input.size) throw p.error(JsonSyntaxContext.AFTER_TOP_LEVEL)
        return v
    }

    fun parse(input: String, limits: JsonLimits = JsonLimits()): JsonValue = parse(input.encodeToByteArray(), limits)

    /**
     * Parses the first value and ignores whatever follows, like Go's `json.Decoder.Decode`
     * (PLAN.md 1.5). Returns the value and the offset just after it.
     */
    fun parseFirst(input: ByteArray, limits: JsonLimits = JsonLimits()): Pair<JsonValue, Int> {
        val p = Parser(input, limits)
        val v = p.parseValue()
        return v to p.pos
    }
}

private class Parser(private val b: ByteArray, private val limits: JsonLimits) {
    var pos = 0
    private val n = b.size

    private sealed class Frame {
        class Obj : Frame() {
            val members = ArrayList<Pair<String, JsonValue>>()
            var key: String = ""
        }
        class Arr : Frame() {
            val items = ArrayList<JsonValue>()
        }
    }

    fun error(ctx: JsonSyntaxContext, literal: String? = null, expecting: Char? = null): JsonSyntaxException =
        if (pos >= n) JsonSyntaxException(JsonSyntaxContext.UNEXPECTED_END, n, -1)
        else JsonSyntaxException(ctx, pos, b[pos].toInt() and 0xFF, literal, expecting)

    fun skipWs() {
        while (pos < n) {
            when (b[pos].toInt()) {
                0x20, 0x09, 0x0A, 0x0D -> pos++
                else -> return
            }
        }
    }

    private fun byteAt(i: Int): Int = b[i].toInt() and 0xFF

    fun parseValue(): JsonValue {
        skipWs()
        if (pos >= n) throw JsonSyntaxException(JsonSyntaxContext.EMPTY_INPUT, n, -1)
        val stack = ArrayList<Frame>()
        while (true) {
            // Parse the start of a value at pos (whitespace already skipped).
            if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
            var value: JsonValue
            when (byteAt(pos)) {
                '{'.code -> {
                    if (stack.size >= limits.maxDepth) throw JsonSyntaxException(JsonSyntaxContext.MAX_DEPTH, pos, -1)
                    pos++
                    skipWs()
                    if (pos < n && byteAt(pos) == '}'.code) {
                        pos++
                        value = JsonObject(emptyList())
                    } else {
                        val f = Frame.Obj()
                        f.key = readKey()
                        stack.add(f)
                        continue
                    }
                }
                '['.code -> {
                    if (stack.size >= limits.maxDepth) throw JsonSyntaxException(JsonSyntaxContext.MAX_DEPTH, pos, -1)
                    pos++
                    skipWs()
                    if (pos < n && byteAt(pos) == ']'.code) {
                        pos++
                        value = JsonArray(emptyList())
                    } else {
                        stack.add(Frame.Arr())
                        continue
                    }
                }
                '"'.code -> value = JsonString(readString())
                't'.code -> { literal("true"); value = JsonBoolean(true) }
                'f'.code -> { literal("false"); value = JsonBoolean(false) }
                'n'.code -> { literal("null"); value = JsonNull }
                '-'.code, in '0'.code..'9'.code -> value = readNumber()
                else -> throw error(JsonSyntaxContext.BEGIN_VALUE)
            }
            // A value is complete: hand it to the enclosing containers, closing those that end here.
            while (true) {
                val top = stack.lastOrNull() ?: return value
                skipWs()
                when (top) {
                    is Frame.Obj -> {
                        top.members.add(top.key to value)
                        if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
                        when (byteAt(pos)) {
                            ','.code -> { pos++; top.key = readKey(); break }
                            '}'.code -> { pos++; stack.removeAt(stack.size - 1); value = JsonObject(top.members) }
                            else -> throw error(JsonSyntaxContext.AFTER_OBJECT_VALUE)
                        }
                    }
                    is Frame.Arr -> {
                        top.items.add(value)
                        if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
                        when (byteAt(pos)) {
                            ','.code -> { pos++; skipWs(); break }
                            ']'.code -> { pos++; stack.removeAt(stack.size - 1); value = JsonArray(top.items) }
                            else -> throw error(JsonSyntaxContext.AFTER_ARRAY_ELEMENT)
                        }
                    }
                }
            }
        }
    }

    /** Reads `"key"` and the following `:`; leaves pos at the start of the member value. */
    private fun readKey(): String {
        skipWs()
        if (pos >= n || byteAt(pos) != '"'.code) throw error(JsonSyntaxContext.BEGIN_OBJECT_KEY)
        val key = readString()
        skipWs()
        if (pos >= n || byteAt(pos) != ':'.code) throw error(JsonSyntaxContext.AFTER_OBJECT_KEY)
        pos++
        skipWs()
        return key
    }

    private fun literal(word: String) {
        pos++ // first letter already checked
        for (k in 1 until word.length) {
            if (pos >= n || byteAt(pos) != word[k].code) throw error(JsonSyntaxContext.IN_LITERAL, word, word[k])
            pos++
        }
    }

    private fun isDigit(i: Int) = i < n && byteAt(i) in '0'.code..'9'.code

    private fun readNumber(): JsonNumber {
        val start = pos
        if (byteAt(pos) == '-'.code) {
            pos++
            if (!isDigit(pos)) throw error(JsonSyntaxContext.IN_NUMBER)
        }
        if (byteAt(pos) == '0'.code) pos++ else while (isDigit(pos)) pos++
        if (pos < n && byteAt(pos) == '.'.code) {
            pos++
            if (!isDigit(pos)) throw error(JsonSyntaxContext.AFTER_DECIMAL_POINT)
            while (isDigit(pos)) pos++
        }
        if (pos < n && (byteAt(pos) == 'e'.code || byteAt(pos) == 'E'.code)) {
            pos++
            if (pos < n && (byteAt(pos) == '+'.code || byteAt(pos) == '-'.code)) pos++
            if (!isDigit(pos)) throw error(JsonSyntaxContext.IN_EXPONENT)
            while (isDigit(pos)) pos++
        }
        return JsonNumber(b.decodeToString(start, pos))
    }

    private fun hex4(): Int {
        var v = 0
        repeat(4) {
            if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
            val d = when (val c = byteAt(pos)) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> c - 'a'.code + 10
                in 'A'.code..'F'.code -> c - 'A'.code + 10
                else -> throw error(JsonSyntaxContext.IN_UNICODE_ESCAPE)
            }
            v = v * 16 + d
            pos++
        }
        return v
    }

    private fun readString(): String {
        pos++ // opening quote
        val sb = StringBuilder()
        while (true) {
            if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
            val c = byteAt(pos)
            when {
                c == '"'.code -> { pos++; return sb.toString() }
                c == '\\'.code -> {
                    pos++
                    if (pos >= n) throw error(JsonSyntaxContext.UNEXPECTED_END)
                    when (byteAt(pos)) {
                        '"'.code -> sb.append('"')
                        '\\'.code -> sb.append('\\')
                        '/'.code -> sb.append('/')
                        'b'.code -> sb.append('\b')
                        'f'.code -> sb.append('\u000C')
                        'n'.code -> sb.append('\n')
                        'r'.code -> sb.append('\r')
                        't'.code -> sb.append('\t')
                        'u'.code -> {
                            pos++
                            val u = hex4()
                            appendEscapedUnit(sb, u)
                            continue
                        }
                        else -> throw error(JsonSyntaxContext.IN_STRING_ESCAPE)
                    }
                    pos++
                }
                c < 0x20 -> throw error(JsonSyntaxContext.IN_STRING)
                c < 0x80 -> { sb.append(c.toChar()); pos++ }
                else -> {
                    val len = Utf8.sequenceLength(b, pos, n)
                    if (len < 0) { sb.append('�'); pos++ } else {
                        appendCodePoint(sb, decodeUtf8(pos, len)); pos += len
                    }
                }
            }
        }
    }

    /** Handles a `\uXXXX` escape: pairs surrogates when a low one follows, else U+FFFD (as Go does). */
    private fun appendEscapedUnit(sb: StringBuilder, u: Int) {
        if (u in 0xD800..0xDBFF && pos + 1 < n && byteAt(pos) == '\\'.code && byteAt(pos + 1) == 'u'.code) {
            val save = pos
            pos += 2
            val lo = hex4()
            if (lo in 0xDC00..0xDFFF) {
                sb.append(u.toChar()); sb.append(lo.toChar())
                return
            }
            // Not a pair: the high surrogate alone is invalid; re-read the second escape on its own.
            sb.append('�')
            pos = save
            pos += 2
            appendEscapedUnit(sb, hex4())
            return
        }
        if (u in 0xD800..0xDFFF) sb.append('�') else sb.append(u.toChar())
    }

    private fun decodeUtf8(i: Int, len: Int): Int = when (len) {
        2 -> (byteAt(i) and 0x1F shl 6) or (byteAt(i + 1) and 0x3F)
        3 -> (byteAt(i) and 0x0F shl 12) or (byteAt(i + 1) and 0x3F shl 6) or (byteAt(i + 2) and 0x3F)
        else -> (byteAt(i) and 0x07 shl 18) or (byteAt(i + 1) and 0x3F shl 12) or (byteAt(i + 2) and 0x3F shl 6) or (byteAt(i + 3) and 0x3F)
    }
}

internal fun appendCodePoint(sb: StringBuilder, cp: Int) {
    if (cp < 0x10000) sb.append(cp.toChar()) else {
        val v = cp - 0x10000
        sb.append((0xD800 + (v shr 10)).toChar())
        sb.append((0xDC00 + (v and 0x3FF)).toChar())
    }
}
