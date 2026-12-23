package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.web.TestClient
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.lib.db.Database
import diary.lib.db.open
import diary.server.entries.EntryService
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AppTest {
    private val client = TestClient(
        testWebApp(openDataStore(Database.inMemory(), kotlin.time.Clock.System)),
    )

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
        assertEquals(404, client.get("/api/nope").status)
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
        assertEquals(8080, d.port); assertEquals("127.0.0.1", d.bind); assertEquals(DataDir.DB, d.dbPath); assertEquals(DataDir.IMAGES, d.imageDir)
        // Under the home folder, not the current one: the same diary wherever the server starts.
        assertEquals(java.nio.file.Path.of(System.getProperty("user.home"), ".private_diary_kt", "diary.db").toString(), d.dbPath)
        assertEquals("::1", load(mapOf("DIARY_BIND" to "::1")).bind)
        assertFailsWith<ConfigException> { load(mapOf("DIARY_BIND" to "localhost")) }
        assertFailsWith<ConfigException> { load(mapOf("DIARY_PORT" to "0")) }
    }

    @Test
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    fun containerStartsAndOpensTheDatabase() {
        val dir = kotlin.io.path.createTempDirectory("apptest")
        try {
            val db = dir.resolve("diary.db").toString()
            val r = ConfigReader(ConfigSource(mapOf("DIARY_DB_PATH" to db), emptyList()))
            val container = appContainer(AppConfig(r), Logger("t", MemoryLogSink()))
            // The DB is locked while the server runs: the SQL shell refuses to open it.
            assertFailsWith<diary.lib.db.DbLockedException> { Database.open(db) }
            container.close()
            Database.open(db).close()
            // The old file that a move from storage v1 left is mentioned at every start.
            val kept = java.nio.file.Files.write(dir.resolve("diary.db.v1"), byteArrayOf(1))
            val logs = MemoryLogSink()
            appContainer(AppConfig(r), Logger("t", logs)).close()
            assertTrue(logs.lines.any { kept.toString() in it }, logs.lines.toString())
            // An SQLite file at the path stops startup.
            java.nio.file.Files.write(dir.resolve("old.db"), "SQLite format 3\u0000".encodeToByteArray() + ByteArray(84))
            val r2 = ConfigReader(ConfigSource(mapOf("DIARY_DB_PATH" to dir.resolve("old.db").toString()), emptyList()))
            assertFailsWith<diary.lib.db.SqliteFileException> { appContainer(AppConfig(r2), Logger("t", MemoryLogSink())) }
        } finally {
            dir.deleteRecursively()
        }
    }
}
