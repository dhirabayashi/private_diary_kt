package diary.server

import diary.lib.security.PasswordHash
import diary.framework.web.TestClient
import diary.lib.db.Database
import diary.lib.json.JsonBoolean
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.lib.security.SessionStore
import diary.server.auth.AuthService
import diary.server.images.ImageStore
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** The audit log (PLAN.md S2): which events are recorded, with what, and what never is. */
class AuditTest {
    private class FixedClock(val now: Instant) : Clock { override fun now() = now }

    private val clock = FixedClock(Instant.parse("2024-03-14T15:30:00Z"))
    private val store = openDataStore(Database.inMemory(), clock)

    /** Every request must release the DB snapshots it read (storage v2 cannot checkpoint past them). */
    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")
    private val sink = MemoryLogSink()
    private val boundary = "----auditBoundary"

    /** The audit lines as (event, fields), in order. */
    private fun events(): List<Pair<String, JsonObject>> = sink.lines
        .map { JsonParser.parse(it) as JsonObject }
        .filter { it.str("logger") == Audit.NAME }
        .map { it.str("msg") to it }

    private fun JsonObject.str(k: String) = (this[k] as JsonString).value
    private fun JsonObject.num(k: String) = (this[k] as JsonNumber).raw
    private fun JsonObject.bool(k: String) = (this[k] as JsonBoolean).value

    private fun multipart(name: String, filename: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n\r\n".toByteArray())
        out.write(data)
        out.write("\r\n--$boundary--\r\n".toByteArray())
        return out.toByteArray()
    }

    private fun TestClient.form(path: String, name: String, filename: String, data: ByteArray, vararg headers: Pair<String, String>) =
        request("POST", path, multipart(name, filename, data), listOf("Content-Type" to "multipart/form-data; boundary=$boundary") + headers)

    private fun png(): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()

    @Test
    fun loginsLogoutsAndRejectedRequestsAreRecorded() {
        val auth = AuthService(store, clock, cost = PasswordHash.Cost(32, 1, 1)).also { it.setPassword(PASSWORD.toCharArray()) }
        val security = Security(auth, SessionStore(clock = clock), listOf("localhost"), https = false)
        val c = TestClient(testWebApp(store, clock, security = security, log = Logger("t", sink)), remoteAddress = "192.0.2.9")
        fun login(password: String, vararg headers: Pair<String, String>) =
            c.request("POST", "/api/auth/login", """{"password":"$password"}""".encodeToByteArray(), listOf("Content-Type" to "application/json") + headers)

        assertEquals(401, login("wrong password").status)
        val ok = login(PASSWORD)
        assertEquals(200, ok.status)
        val cookie = "Cookie" to ok.header("Set-Cookie")!!.substringBefore(';')
        val token = Regex("\"csrf_token\":\"([^\"]+)\"").find(ok.text)!!.groupValues[1]
        assertEquals(403, c.request("DELETE", "/api/entries/2024-03-15", headers = listOf(cookie)).status)
        assertEquals(403, login(PASSWORD, "Origin" to "http://evil.example").status)
        assertEquals(204, c.request("POST", "/api/auth/logout", headers = listOf(cookie, "X-CSRF-Token" to token)).status)
        assertEquals(204, c.request("POST", "/api/auth/logout").status, "no session: nothing to record")
        repeat(5) { login("wrong password") }
        assertEquals(429, login(PASSWORD).status)

        val e = events()
        assertEquals(
            listOf("auth.login_failed", "auth.login", "request.csrf_failed", "request.cross_origin", "auth.logout") +
                List(5) { "auth.login_failed" } + "auth.login_locked",
            e.map { it.first },
        )
        assertTrue(e.all { it.second.str("client") == "192.0.2.9" })
        assertEquals("WARN", e[0].second.str("level"))
        assertEquals("INFO", e[1].second.str("level"))
        assertEquals("DELETE" to "/api/entries/2024-03-15", e[2].second.str("method") to e[2].second.str("path"))
        assertEquals("900", e.last().second.num("retry_after_seconds"))
        val secrets = listOf(PASSWORD, "wrong password", token, cookie.second.substringAfter('='))
        assertFalse(sink.lines.any { line -> secrets.any { it in line } }, "no password, token or session ID in the log")
    }

    @Test
    fun deletionsImportsAndExportsAreRecordedWithoutTheText() {
        val files = ImageStore(createTempDirectory("audit-images"))
        val c = TestClient(testWebApp(store, clock, files, log = Logger("t", sink)), remoteAddress = "198.51.100.1")
        val secret = "誰にも見せない本文"
        assertEquals(201, c.post("/api/entries", """{"date":"2024-03-15","body":"$secret"}""").status)
        val image = c.form("/api/entries/2024-03-15/images", "image", "a.png", png())
        assertEquals(201, image.status, image.text)
        val id = Regex("\"id\":(\\d+)").find(image.text)!!.groupValues[1]
        val second = c.form("/api/entries/2024-03-15/images", "image", "b.png", png())
        val secondId = Regex("\"id\":(\\d+)").find(second.text)!!.groupValues[1]

        assertEquals(204, c.delete("/api/images/$id").status)
        assertEquals(200, c.get("/api/entries/2024-03-15/export").status)
        assertEquals(200, c.get("/api/export?from=2024-01-01&to=2024-12-31").status)
        assertEquals(204, c.delete("/api/entries/2024-03-15").status)
        assertEquals(404, c.delete("/api/entries/2024-03-15").status, "a failed delete is not recorded")
        assertEquals(200, c.form("/api/import", "file", "20240316.txt", secret.toByteArray()).status)
        assertEquals(200, c.form("/api/import?overwrite=true", "file", "20240316.txt", "$secret 2".toByteArray()).status)
        val zip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { z ->
                for (n in listOf("20240316.txt", "20240317.txt")) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(secret.toByteArray()); z.closeEntry() }
            }
        }.toByteArray()
        assertEquals(200, c.form("/api/import/zip", "file", "backup.zip", zip).status)

        val e = events()
        assertEquals(
            listOf("image.deleted", "export.entry", "export.zip", "entry.deleted", "import.text", "import.text", "import.zip"),
            e.map { it.first },
        )
        assertTrue(e.all { it.second.str("client") == "198.51.100.1" })
        assertEquals(id, e[0].second.num("id"))
        assertEquals("2024-03-15", e[1].second.str("date"))
        assertEquals(listOf("2024-01-01", "2024-12-31", "1", "1"), e[2].second.let { listOf(it.str("from"), it.str("to"), it.num("entries"), it.num("images")) })
        assertEquals("2024-03-15" to "1", e[3].second.str("date") to e[3].second.num("images"), "the second image ($secondId) went with the entry")
        assertEquals(listOf(false, true), listOf(e[4].second.bool("replaced"), e[5].second.bool("replaced")))
        assertEquals(listOf("1", "1"), e[6].second.let { listOf(it.num("imported"), it.num("skipped")) })
        assertFalse(sink.lines.any { secret in it }, "diary text never reaches the log")
    }

    @Test
    fun longClientValuesAreCut() {
        val c = TestClient(testWebApp(store, clock, log = Logger("t", sink)))
        // The export takes its range as it is (an odd one just matches nothing).
        assertEquals(200, c.get("/api/export?from=${"9".repeat(500)}").status)
        val value = events().single().second.str("from")
        assertEquals(Audit.MAX_STRING + 1, value.length)
        assertTrue(value.endsWith("…"))
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
