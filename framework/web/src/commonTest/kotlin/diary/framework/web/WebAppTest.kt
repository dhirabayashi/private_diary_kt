package diary.framework.web

import diary.lib.http.HttpResponse
import diary.lib.json.JsonCodecs
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebAppTest {
    private data class Entry(val date: String, val body: String)

    private val entryCodec = JsonCodecs.obj<Entry> {
        val date = field("date", JsonCodecs.STRING) { it.date }
        val body = field("body", JsonCodecs.STRING) { it.body }
        constructor { Entry(date.orDefault(""), body.orDefault("")) }
    }

    private class NotFoundError(val date: String) : Exception()

    private val logSink = MemoryLogSink()

    private fun app(configure: WebAppBuilder.() -> Unit = {}) = webApp(Logger("web", logSink)) {
        install(RequestId)
        install(SecurityHeaders())
        install(AccessLog(log))
        exception<NotFoundError> { _, e -> ApiException(404, "NOT_FOUND", "日記が見つかりません").toResponse() }
        routing {
            route("/api/entries") {
                get { Responses.json(200, """{"q":${call(queryParam("q"))}}""") }
                post(options = RouteOptions(bodyLimit = 64)) {
                    val e = receiveJson(entryCodec, JsonReadMode.GO)
                    Responses.json(201, entryCodec, e)
                }
                route("/{date}") {
                    get { if (pathParam("date") == "missing") throw NotFoundError("missing") else Responses.json(200, entryCodec, Entry(pathParam("date"), "x")) }
                    delete { Responses.noContent() }
                }
                get("/{date}/images/{...rest}") { HttpResponse.text(200, pathParam("date") + "|" + pathParam("rest")) }
            }
            get("/boom") { error("secret detail") }
            get("/conflict") { throw ApiException(409, "VERSION_CONFLICT", "競合", listOf("current_version" to JsonNumber("3"))) }
        }
        configure()
    }

    private fun call(s: String?) = if (s == null) "null" else "\"$s\""

    @Test
    fun routingAndParams() {
        val c = TestClient(app())
        assertEquals("""{"q":"a b"}""" + "\n", c.get("/api/entries?q=a+b&x=1").text)
        assertEquals("""{"q":null}""" + "\n", c.get("/api/entries").text)
        val r = c.get("/api/entries/2026-12-05")
        assertEquals(200, r.status)
        assertEquals("application/json", r.header("Content-Type"))
        assertEquals("""{"date":"2026-12-05","body":"x"}""" + "\n", r.text)
        assertEquals("2026-12-05|a/b%2Fc.png\n", c.get("/api/entries/2026-12-05/images/a/b%252Fc.png").text)
        assertEquals("日記", JsonParser.parse(c.get("/api/entries/%E6%97%A5%E8%A8%98").body).let { (it as JsonObject)["date"] }.let { (it as JsonString).value })
    }

    @Test
    fun notFoundAndMethodNotAllowed() {
        val c = TestClient(app())
        assertEquals(404, c.get("/nope").status)
        assertEquals("404 page not found\n", c.get("/nope").text)
        assertEquals(404, c.get("/api/entries/").status) // trailing slash is a different route (as in chi)
        val r = c.request("PATCH", "/api/entries/x")
        assertEquals(405, r.status)
        assertEquals("GET, DELETE, HEAD", r.header("Allow"))
        assertEquals(200, c.request("HEAD", "/api/entries/x").status)
    }

    @Test
    fun jsonBodyAndLimits() {
        val c = TestClient(app())
        val r = c.post("/api/entries", """{"DATE":"2026-12-05","body":"hi"} trailing""")
        assertEquals(201, r.status)
        assertEquals("""{"date":"2026-12-05","body":"hi"}""" + "\n", r.text)
        val bad = c.post("/api/entries", """{"date":""")
        assertEquals(400, bad.status)
        assertEquals("""{"error":{"code":"INVALID_REQUEST","message":"invalid JSON"}}""" + "\n", bad.text)
        assertEquals(413, c.post("/api/entries", """{"body":"${"x".repeat(100)}"}""").status)
    }

    @Test
    fun errorsAreMappedAndHideDetails() {
        val c = TestClient(app())
        val nf = c.get("/api/entries/missing")
        assertEquals(404, nf.status)
        assertEquals("""{"error":{"code":"NOT_FOUND","message":"日記が見つかりません"}}""" + "\n", nf.text)
        assertEquals("""{"error":{"code":"VERSION_CONFLICT","current_version":3,"message":"競合"}}""" + "\n", c.get("/conflict").text)
        val boom = c.get("/boom")
        assertEquals(500, boom.status)
        assertFalse("secret" in boom.text)
        assertTrue(logSink.lines.any { "unhandled exception" in it && "secret detail" in it })
    }

    @Test
    fun aBodyThatEndsEarlyIsTheClientsErrorNotAnInternalOne() {
        // Found by fuzzing: a client that stops sending mid-upload got a 500 and an ERROR with a stack trace.
        val sink = MemoryLogSink()
        val app = webApp(Logger("web", sink)) {
            routing { post("/upload") { throw diary.lib.http.HttpIoException("connection closed in request body") } }
        }
        val r = TestClient(app).request("POST", "/upload", "abc".encodeToByteArray())
        assertEquals(400, r.status)
        assertFalse(sink.lines.any { "\"level\":\"ERROR\"" in it }, sink.lines.toString())
        assertTrue(sink.lines.any { "the request body ended early" in it && "\"level\":\"INFO\"" in it })
    }

    @Test
    fun securityHeadersOnEveryResponse() {
        val c = TestClient(app())
        for (r in listOf(c.get("/api/entries"), c.get("/nope"), c.get("/boom"), c.request("PATCH", "/api/entries/x"))) {
            assertEquals("nosniff", r.header("X-Content-Type-Options"))
            assertTrue(r.header("Content-Security-Policy")!!.contains("frame-ancestors 'none'"))
            assertEquals("no-referrer", r.header("Referrer-Policy"))
        }
    }

    @Test
    fun accessLogOmitsQuery() {
        TestClient(app()).get("/api/entries?q=secret-diary-words")
        val line = logSink.lines.last { "\"msg\":\"request\"" in it }
        assertTrue("\"path\":\"/api/entries\"" in line && "secret-diary-words" !in line && "\"status\":200" in line, line)
    }

    @Test
    fun fallbackAndCustomErrors() {
        val c = TestClient(app {
            fallback { if (it.method == "GET") HttpResponse.text(200, "spa") else null }
            errors = object : WebErrors() {
                override fun notFound(call: Call) = ApiException(404, "NOT_FOUND", "nope").toResponse()
            }
        })
        assertEquals("spa\n", c.get("/some/page").text)
        assertEquals(404, c.request("POST", "/some/page").status)
    }

    @Test
    fun routeConflictsAreDetectedAtStartup() {
        assertFailsWith<RouteConflictException> { app { routing { get("/api/entries") { Responses.noContent() } } } }
        assertFailsWith<RouteConflictException> { app { routing { get("/api/entries/{id}/x") { Responses.noContent() } } } }
        assertFailsWith<RouteConflictException> { app { routing { get("/a/{...x}/b") { Responses.noContent() } } } }
    }

    @Test
    fun queryStringLikeGo() {
        assertEquals(listOf("a" to "1", "b" to "x y", "c" to ""), QueryString.parse("a=1&b=x+y&c&bad=%zz&semi=1;2"))
        assertNull(QueryString.parse("").firstOrNull())
    }
}
