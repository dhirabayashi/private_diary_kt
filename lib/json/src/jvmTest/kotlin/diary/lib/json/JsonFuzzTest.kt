package diary.lib.json

import diary.lib.fuzz.Fuzz
import kotlin.test.Test
import kotlin.test.assertEquals

/** Fuzzing of the JSON parser (PLAN.md S2): it accepts or refuses, and what it accepts writes back the same. */
class JsonFuzzTest {
    @Test
    fun parseAndWriteBack() {
        val seeds = listOf(
            """{"date":"2024-03-15","body":"一月一日\n\"引用\" \\ \u0001 😀","version":3}""",
            """{"data":[{"id":1,"images":[],"created_at":"2024-03-15T10:00:00.123456789+09:00"}],"total":1,"page":1}""",
            """[0,-0,1e10,-1.5E-3,123456789012345678901234567890,true,false,null,{},[],"",{"a":{"b":[[[]]]}}]""",
            """  "é\ud800x" """,
            """{"a":1,"a":2}""",
        ).map { it.encodeToByteArray() }
        val tokens = listOf("{", "}", "[", "]", ":", ",", "\"", "\\", "\\u", "\\ud83d", "\\udc00", "true", "null", "-", "e+", ".", "0", "\u0000", "ÿ", "[[[[[[[[").map { it.encodeToByteArray() }
        val limits = JsonLimits(maxDepth = 200)
        Fuzz.run(Fuzz.Target("json", seeds, tokens, maxLength = 64 * 1024, rejects = { it is JsonSyntaxException }) { input ->
            val v = JsonParser.parse(input, limits)
            val again = JsonParser.parse(v.toJsonString(), limits)
            assertEquals(v, again, "written back and read again")
            v.kind
        })
    }
}
