package diary.server

import diary.lib.security.PasswordHash
import diary.framework.web.IpRange
import diary.lib.db.Database
import diary.lib.fuzz.Fuzz
import diary.lib.http.BufferedByteSource
import diary.lib.http.ByteSink
import diary.lib.http.ByteSource
import diary.lib.http.HttpConnection
import diary.lib.log.LogSink
import diary.lib.log.Logger
import diary.lib.security.SessionStore
import diary.server.auth.AuthService
import diary.server.entries.EntryService
import diary.server.images.ImageService
import diary.server.images.ImageStore
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Fuzzing of the whole server (PLAN.md S2): raw bytes on a connection, through the HTTP parser, the
 * framework's plugins (cookies, CSRF, origins, forwarding headers) and every API, down to the DB.
 * Whatever comes in, the answer is never a 500: a request the server cannot take is the client's
 * error (4xx), never an exception inside it.
 */
class AppFuzzTest {
    private class FixedClock(val now: Instant) : Clock { override fun now() = now }

    private val clock = FixedClock(Instant.parse("2024-03-14T15:30:00Z"))
    private val files = ImageStore(createTempDirectory("fuzz-images"))
    private val temp = diary.server.transfer.TempFiles(createTempDirectory("fuzz-tmp"))
    private val boundary = "----fuzzBoundary"

    private val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
    private val zip = ByteArrayOutputStream().also { o ->
        ZipOutputStream(o).use { z ->
            for ((n, d) in listOf("20240101.txt" to "一月一日".encodeToByteArray(), "images/20240101/a.png" to png)) { z.putNextEntry(ZipEntry(n)); z.write(d); z.closeEntry() }
        }
    }.toByteArray()

    private class Source(private val data: ByteArray) : ByteSource {
        private var pos = 0
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos)
            data.copyInto(buf, off, pos, pos + n)
            pos += n
            return n
        }
    }

    private class Sink : ByteSink {
        val out = ByteArrayOutputStream()
        override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
    }

    /**
     * An input is `<method> <target>`, then extra header lines, an empty line and the body. The
     * headers every request needs (Host, Content-Type, Content-Length, and in proxy mode the
     * forwarding headers, the session cookie and the CSRF token) are added around them, so that most
     * mutated inputs get past the HTTP layer (fuzzed on its own in lib/http) into the API.
     */
    private fun seed(line: String, extra: String = "", body: ByteArray = ByteArray(0)): ByteArray =
        (if (extra.isEmpty()) "$line\n\n" else "$line\n$extra\n\n").encodeToByteArray() + body

    private fun multipart(name: String, filename: String, data: ByteArray, extra: String = ""): ByteArray =
        "$extra--$boundary\r\nContent-Disposition: form-data; name=\"$name\"; filename=\"$filename\"\r\n\r\n".encodeToByteArray() + data + "\r\n--$boundary--\r\n".encodeToByteArray()

    private val seeds = listOf(
        seed("GET /api/entries?page=2&page_size=5&q=%E6%99%B4&from=2024-01-01&to=2024-12-31"),
        seed("GET /api/entries/2024-03-15", "Accept-Encoding: gzip"),
        seed("POST /api/entries", body = """{"date":"2024-03-16","body":"新しい日記 \ud83d\ude00"}""".encodeToByteArray()),
        seed("PUT /api/entries/2024-03-15", body = """{"body":"書き直し","version":1}""".encodeToByteArray()),
        seed("DELETE /api/entries/2024-03-15"),
        seed("POST /api/entries/2024-03-15/images", body = multipart("image", "写真.png", png)),
        seed("DELETE /api/images/1"),
        seed("GET /data/images/x.png"),
        seed("POST /api/import?overwrite=true", body = multipart("file", "20240315.txt", "取り込み".encodeToByteArray(), "--$boundary\r\nContent-Disposition: form-data; name=\"overwrite\"\r\n\r\ntrue\r\n")),
        seed("POST /api/import/zip", body = multipart("file", "backup.zip", zip)),
        seed("GET /api/export?from=2024-01-01"),
        seed("GET /api/entries/2024-03-15/export"),
        seed("GET /api/entries/2025-03-15/past"),
        seed("GET /api/stats"),
        seed("GET /api/auth/session"),
        seed("POST /api/auth/login", body = """{"password":"correct horse battery"}""".encodeToByteArray()),
        seed("POST /api/auth/logout"),
        seed("GET /2024-03-15"),
        seed("GET /api/entries", "X-Forwarded-For: 203.0.113.5, [2001:db8::1]:4711\nCookie: a=b; c"),
    )

    private val tokens = listOf(
        "\n", "Cookie: ", "X-CSRF-Token: ", "Origin: https://diary.example", "Sec-Fetch-Site: cross-site", "[::1]:80",
        "X-Forwarded-For: ", "X-Forwarded-Proto: http", "Content-Type: text/plain", "Expect: 100-continue",
        "/api/entries/", "/api/images/", "?page=", "&page_size=", "&q=", "&from=", "&to=", "%", "%ff", "%E6", "+", "../", "//",
        "\"date\":", "\"body\":", "\"version\":", "null", "1e400", "-9223372036854775809", "\\u0000", "\"2024-02-30\"", "\"0000-01-01\"",
        "--$boundary", "filename*=UTF-8''", "name=\"overwrite\"", "@SID@", "@CSRF@",
    ).map { it.encodeToByteArray() }

    /** Replaces [what] in the bytes (binary bodies stay as they are). */
    private fun ByteArray.replace(what: String, with: String): ByteArray {
        val w = what.encodeToByteArray()
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < size) {
            if (i + w.size <= size && w.indices.all { this[i + it] == w[it] }) { out.write(with.encodeToByteArray()); i += w.size } else out.write(this[i++].toInt())
        }
        return out.toByteArray()
    }

    /** Builds the request: the input's line and headers between the ones every request needs. */
    private fun build(input: ByteArray, required: List<String>): ByteArray {
        val split = (0..input.size - 2).firstOrNull { input[it] == '\n'.code.toByte() && input[it + 1] == '\n'.code.toByte() }
        val head = (if (split == null) input else input.copyOfRange(0, split)).decodeToString().split('\n')
        val body = if (split == null) ByteArray(0) else input.copyOfRange(split + 2, input.size)
        // Bytes a request line cannot carry are percent-encoded, so that mutations reach the router and
        // the query parsing rather than all ending as 400 at the HTTP layer.
        val line = head.first()
        val method = line.substringBefore(' ')
        val path = line.substringAfter(' ', "").encodeToByteArray().joinToString("") { b ->
            val c = b.toInt() and 0xFF
            if (c in 0x21..0x7E) c.toChar().toString() else "%" + c.toString(16).uppercase().padStart(2, '0')
        }
        val target = "$method $path"
        val form = "/images" in target || "/import" in target
        val headers = required + listOf("Content-Type: " + if (form) "multipart/form-data; boundary=$boundary" else "application/json") +
            (if (body.isNotEmpty() || target.startsWith("POST") || target.startsWith("PUT")) listOf("Content-Length: ${body.size}") else emptyList()) +
            head.drop(1).filter { it.isNotEmpty() }
        return ("$target HTTP/1.1\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n").encodeToByteArray() + body
    }

    /** An app on one DB for all inputs of a target; the entry the seeds use is put back when gone. */
    private inner class App(security: Security) {
        /** The lines of the current request only: hundreds of thousands of requests would fill the memory. */
        val lines = ArrayList<String>()
        val log = object : LogSink {
            override fun write(line: String) {
                lines += line
            }
        }
        val store = openDataStore(Database.inMemory(), clock)
        val entries = EntryService(store, files, clock)
        val images = ImageService(store, files, clock)
        val web = testWebApp(store, clock, files, temp = temp, security = security, log = Logger("t", log))

        /** Serves [input] and fails on any 500, with what the server logged about it. */
        fun serve(request: ByteArray, peer: String): String {
            if (!entries.exists("2024-03-15")) {
                entries.create("2024-03-15", "晴れ")
                images.add("2024-03-15", "a.png", png)
            }
            lines.clear()
            val sink = Sink()
            HttpConnection(BufferedByteSource(Source(request)), sink, peer, web, clock = clock).run()
            val out = sink.out.toByteArray().decodeToString()
            val statuses = Regex("HTTP/1.1 (\\d{3}) ").findAll(out).map { it.groupValues[1] }.toList()
            if ("500" in statuses) {
                val errors = lines.filter { "\"level\":\"ERROR\"" in it }.joinToString("\n").take(3000)
                throw AssertionError("the server answered 500\n$errors")
            }
            // The status with the error code or the protocol error's text: how far the request got.
            val why = Regex("\"code\":\"([A-Z_]+)\"|\\r\\n\\r\\n(\\d{3} [^\\r\\n{]*)").find(out)?.let { it.groupValues[1] + it.groupValues[2] } ?: ""
            return statuses.joinToString(",") + " " + why
        }
    }

    @Test
    fun localModeWithoutLogin() {
        val app = App(Security.localWithoutLogin())
        Fuzz.run(Fuzz.Target("app-local", seeds, tokens, maxLength = 32 * 1024, timeoutMillis = 10_000, rejects = { false }) { input ->
            app.serve(build(input, listOf("Host: localhost:8080")), "127.0.0.1:50000")
        })
    }

    @Test
    fun proxyModeWithLogin() {
        val sessions = SessionStore(clock = clock)
        val auth = AuthService(openDataStore(Database.inMemory(), clock), clock, cost = PasswordHash.Cost(32, 1, 1)).also { it.setPassword("correct horse battery".toCharArray()) }
        val app = App(Security(auth, sessions, listOf("diary.example"), https = true, trustedProxies = listOf(IpRange.parse("10.0.0.1")!!)))
        Fuzz.run(Fuzz.Target("app-proxy", seeds, tokens, maxLength = 32 * 1024, timeoutMillis = 10_000, rejects = { false }) { input ->
            // A fresh session for each input: one that logged out or was evicted does not stop the next.
            val (id, session) = sessions.create()
            val filled = input.replace("@SID@", id).replace("@CSRF@", session.csrfToken)
            val required = listOf(
                "Host: 127.0.0.1", "X-Forwarded-For: 198.51.100.7", "X-Forwarded-Proto: https", "X-Forwarded-Host: diary.example",
                "Cookie: __Host-diary_session=$id", "X-CSRF-Token: ${session.csrfToken}", "Origin: https://diary.example",
            )
            app.serve(build(filled, required), "10.0.0.1:50000")
        })
    }
}
