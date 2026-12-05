package diary.lib.log

import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class LoggerTest {
    private val fixed = object : Clock {
        override fun now() = Instant.fromEpochSeconds(1764925200, 5_000_000)
    }

    @Test
    fun writesJsonLines() {
        val sink = MemoryLogSink()
        val log = Logger("http", sink, clock = fixed).with("request_id" to "r1")
        log.info("request done", "status" to 200, "path" to "/api/entries", "ok" to true, "none" to null)
        log.debug("hidden")
        assertEquals(
            """{"time":"2025-12-05T18:00:00.005+09:00","level":"INFO","logger":"http","msg":"request done","request_id":"r1","status":200,"path":"/api/entries","ok":true,"none":null}""",
            sink.lines.single(),
        )
    }

    @Test
    fun throwable() {
        val sink = MemoryLogSink()
        Logger("x", sink, clock = fixed).error("boom", "error" to IllegalStateException("bad"))
        val err = (JsonParser.parse(sink.lines.single()) as JsonObject)["error"] as JsonObject
        assertEquals(JsonString("bad"), err["message"])
        assertTrue((err["stack"] as JsonString).value.contains("bad"))
    }
}
