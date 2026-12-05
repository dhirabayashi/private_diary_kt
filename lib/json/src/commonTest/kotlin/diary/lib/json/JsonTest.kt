package diary.lib.json

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JsonTest {
    private fun syntax(s: String): JsonSyntaxException = assertFailsWith<JsonSyntaxException> { JsonParser.parse(s) }
    private fun first(s: String): JsonSyntaxException = assertFailsWith<JsonSyntaxException> { JsonParser.parseFirst(s.encodeToByteArray()) }

    @Test
    fun parsesValues() {
        val v = JsonParser.parse(""" { "a" : [1, -0.5e+3, true, false, null, "x\"\u65e5\ud83d\ude00"], "b": {} } """) as JsonObject
        val a = v["a"] as JsonArray
        assertEquals(JsonNumber("1"), a.items[0])
        assertEquals(JsonNumber("-0.5e+3"), a.items[1])
        assertEquals(JsonBoolean(true), a.items[2])
        assertEquals(JsonNull, a.items[4])
        assertEquals(JsonString("x\"日😀"), a.items[5])
        assertEquals(JsonObject(emptyList()), v["b"])
    }

    @Test
    fun duplicateKeysKeepOrderAndLastWins() {
        val o = JsonParser.parse("""{"k":1,"k":2}""") as JsonObject
        assertEquals(2, o.members.size)
        assertEquals(JsonNumber("2"), o["k"])
    }

    @Test
    fun errorContextsFollowGo() {
        assertEquals(JsonSyntaxContext.EMPTY_INPUT, syntax("  ").context)
        assertEquals(JsonSyntaxContext.UNEXPECTED_END, syntax("{\"a\":").context)
        assertEquals(JsonSyntaxContext.UNEXPECTED_END, syntax("\"abc").context)
        syntax("x").let { assertEquals(JsonSyntaxContext.BEGIN_VALUE, it.context); assertEquals('x'.code, it.found); assertEquals(0, it.offset) }
        assertEquals(JsonSyntaxContext.BEGIN_OBJECT_KEY, syntax("{1:2}").context)
        assertEquals(JsonSyntaxContext.BEGIN_OBJECT_KEY, syntax("""{"a":1,}""").context)
        assertEquals(JsonSyntaxContext.BEGIN_VALUE, syntax("[1,]").context)
        assertEquals(JsonSyntaxContext.AFTER_OBJECT_KEY, syntax("""{"a" 1}""").context)
        assertEquals(JsonSyntaxContext.AFTER_OBJECT_VALUE, syntax("""{"a":1 "b":2}""").context)
        assertEquals(JsonSyntaxContext.AFTER_ARRAY_ELEMENT, syntax("[1 2]").context)
        assertEquals(JsonSyntaxContext.IN_STRING, syntax("\"a\nb\"").context)
        assertEquals(JsonSyntaxContext.IN_STRING_ESCAPE, syntax("\"\\x\"").context)
        assertEquals(JsonSyntaxContext.IN_UNICODE_ESCAPE, syntax("\"\\u12G4\"").context)
        assertEquals(JsonSyntaxContext.IN_NUMBER, syntax("-a").context)
        assertEquals(JsonSyntaxContext.AFTER_DECIMAL_POINT, syntax("1.e5").context)
        assertEquals(JsonSyntaxContext.UNEXPECTED_END, syntax("1e+").context)
        assertEquals(JsonSyntaxContext.IN_EXPONENT, syntax("[1e+]").context)
        syntax("trux").let { assertEquals(JsonSyntaxContext.IN_LITERAL, it.context); assertEquals("true", it.literal); assertEquals('e', it.expecting) }
        assertEquals(JsonSyntaxContext.AFTER_TOP_LEVEL, syntax("{} x").context)
        assertEquals(JsonSyntaxContext.AFTER_TOP_LEVEL, syntax("01").context)
    }

    @Test
    fun parseFirstIgnoresTrailingData() {
        assertEquals(JsonObject(emptyList()) to 2, JsonParser.parseFirst("{}garbage".encodeToByteArray()))
        assertEquals(JsonNumber("0") to 1, JsonParser.parseFirst("01".encodeToByteArray()))
        assertEquals(JsonSyntaxContext.EMPTY_INPUT, first("").context)
        assertEquals(JsonSyntaxContext.UNEXPECTED_END, first("{").context)
    }

    @Test
    fun maxDepth() {
        val limits = JsonLimits(maxDepth = 3)
        JsonParser.parse("[[[]]]", limits)
        assertEquals(JsonSyntaxContext.MAX_DEPTH, assertFailsWith<JsonSyntaxException> { JsonParser.parse("[[[[]]]]", limits) }.context)
    }

    @Test
    fun stringsReplaceInvalidUnicodeLikeGo() {
        val bad = byteArrayOf('"'.code.toByte(), 0xE3.toByte(), 0x81.toByte(), 'a'.code.toByte(), '"'.code.toByte())
        assertEquals(JsonString("\uFFFD\uFFFDa"), JsonParser.parse(bad))
        assertEquals(JsonString("\uFFFDx"), JsonParser.parse("\"\\ud800x\""))
        assertEquals(JsonString("\uFFFD\u0041"), JsonParser.parse("\"\\ud800\\u0041\""))
        assertEquals(JsonString("\uFFFD"), JsonParser.parse("\"\\udc00\""))
    }

    @Test
    fun writerEscapesLikeGo() {
        val s = JsonString("<a href=\"x\">&</a>\n\t\b\u000C\u0001\u2028😀\uD800")
        assertEquals("\"\\u003ca href=\\\"x\\\"\\u003e\\u0026\\u003c/a\\u003e\\n\\t\\b\\f\\u0001\\u2028😀\\ufffd\"", s.toJsonString())
        val o = JsonObject(listOf("a" to JsonArray(listOf(JsonNumber("1"), JsonNull)), "b" to JsonBoolean(false)))
        assertEquals("""{"a":[1,null],"b":false}""", o.toJsonString())
        assertEquals(o, JsonParser.parse(o.toJsonString()))
    }

    @Test
    fun numberToLong() {
        assertEquals(Long.MAX_VALUE, JsonNumber("9223372036854775807").toLongOrNull())
        assertEquals(Long.MIN_VALUE, JsonNumber("-9223372036854775808").toLongOrNull())
        assertNull(JsonNumber("9223372036854775808").toLongOrNull())
        assertNull(JsonNumber("1.0").toLongOrNull())
        assertNull(JsonNumber("1e2").toLongOrNull())
    }

    private data class Req(val date: String, val body: String, val version: Long, val tags: List<String>?)

    private val codec = JsonCodecs.obj<Req> {
        val date = field("date", JsonCodecs.STRING) { it.date }
        val body = field("body", JsonCodecs.STRING) { it.body }
        val version = field("version", JsonCodecs.LONG) { it.version }
        val tags = field("tags", JsonCodecs.nullable(JsonCodecs.list(JsonCodecs.STRING)), omitWhen = { it == null }) { it.tags }
        constructor { Req(date.required(), body.orDefault(""), version.orDefault(0), tags.orDefault(null)) }
    }

    @Test
    fun objectCodecRoundTrip() {
        val r = Req("2026-12-05", "本文", 3, listOf("a"))
        val s = codec.encodeToString(r)
        assertEquals("""{"date":"2026-12-05","body":"本文","version":3,"tags":["a"]}""", s)
        assertEquals(r, codec.decode(JsonParser.parse(s)))
        assertEquals("""{"date":"d","body":"","version":0}""", codec.encodeToString(Req("d", "", 0, null)))
    }

    @Test
    fun strictDecoding() {
        val e = assertFailsWith<JsonDecodeException> { codec.decode(JsonParser.parse("""{"date":"d","x":1}""")) }
        assertEquals("x", e.path.toString())
        val m = assertFailsWith<JsonDecodeException> { codec.decode(JsonParser.parse("""{"body":"b"}""")) }
        assertEquals("date", m.path.toString()); assertNull(m.actual)
        val t = assertFailsWith<JsonDecodeException> { codec.decode(JsonParser.parse("""{"date":"d","version":1.5}""")) }
        assertEquals(JsonExpected.INT64, t.expected); assertEquals(JsonNumber("1.5"), t.actual)
        val n = assertFailsWith<JsonDecodeException> { codec.decode(JsonParser.parse("""{"date":"d","tags":[1]}""")) }
        assertEquals("tags[0]", n.path.toString())
    }

    @Test
    fun goDecoding() {
        val go = JsonDecodeOptions.GO
        assertEquals(Req("d", "B", 0, null), codec.decode(JsonParser.parse("""{"DATE":"d","body":"a","Body":"B","x":1}"""), go))
        assertEquals(Req("d", "", 0, null), codec.decode(JsonParser.parse("""{"date":"d","body":null,"version":null}"""), go))
        val e = assertFailsWith<JsonDecodeException> { codec.decode(JsonParser.parse("""{"date":"d","body":1}"""), go) }
        assertEquals(JsonExpected.STRING, e.expected); assertEquals("body", e.path.lastKey)
    }
}
