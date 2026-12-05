package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.web.TestClient
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppTest {
    private val client = TestClient(buildWebApp(Logger("t", MemoryLogSink())))

    @Test
    fun servesEmbeddedSpa() {
        val index = client.get("/")
        assertEquals(200, index.status)
        assertEquals("text/html; charset=utf-8", index.header("Content-Type"))
        assertTrue(index.text.contains("<script"))
        assertEquals(index.text, client.get("/entries/2026-12-05").text)
        val js = client.get("/web.js")
        assertEquals(200, js.status)
        assertTrue(js.body.size > 100)
    }

    @Test
    fun apiAndDataPathsAreNotSpa() {
        assertEquals(404, client.get("/api/entries").status)
        assertEquals(404, client.get("/data/images/x.png").status)
        assertEquals("ok\n", client.get("/healthz").text)
    }

    @Test
    fun configDefaultsAndValidation() {
        fun load(env: Map<String, String>): AppConfig {
            val r = ConfigReader(ConfigSource(env, emptyList()))
            return AppConfig(r).also { r.finish() }
        }
        val d = load(emptyMap())
        assertEquals(8080, d.port); assertEquals("127.0.0.1", d.bind); assertEquals("./diary.db", d.dbPath); assertEquals("./data/images", d.imageDir)
        assertEquals("::1", load(mapOf("DIARY_BIND" to "::1")).bind)
        assertFailsWith<ConfigException> { load(mapOf("DIARY_BIND" to "localhost")) }
        assertFailsWith<ConfigException> { load(mapOf("DIARY_PORT" to "0")) }
    }

    @Test
    fun containerStarts() {
        val r = ConfigReader(ConfigSource(emptyMap(), emptyList()))
        appContainer(AppConfig(r), Logger("t", MemoryLogSink())).close()
    }
}
