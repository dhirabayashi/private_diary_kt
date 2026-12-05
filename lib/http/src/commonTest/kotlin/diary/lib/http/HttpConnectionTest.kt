package diary.lib.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class HttpConnectionTest {
    private class MemorySource(bytes: ByteArray, private val chunk: Int = Int.MAX_VALUE) : ByteSource {
        private val data = bytes
        private var pos = 0
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos, chunk)
            data.copyInto(buf, off, pos, pos + n)
            pos += n
            return n
        }
    }

    private class MemorySink : ByteSink {
        val out = ArrayList<Byte>()
        override fun write(buf: ByteArray, off: Int, len: Int) { for (i in off until off + len) out += buf[i] }
        fun text() = out.toByteArray().decodeToString()
    }

    private val fixedClock = object : Clock {
        override fun now() = Instant.fromEpochSeconds(784111777)
    }

    /** Echo handler: "<method> <target> len=<body length> body=<body>". */
    private val echo = HttpHandler { req ->
        val body = req.body.readAll(1024).decodeToString()
        HttpResponse.text(200, "${req.method} ${req.head.target} body=$body")
    }

    private fun run(raw: String, handler: HttpHandler = echo, chunk: Int = Int.MAX_VALUE, config: HttpConnectionConfig = HttpConnectionConfig()): String {
        val sink = MemorySink()
        HttpConnection(BufferedByteSource(MemorySource(raw.encodeToByteArray(), chunk), 64), sink, "test", handler, config, clock = fixedClock).run()
        return sink.text()
    }

    private fun statuses(out: String): List<Int> =
        Regex("HTTP/1.1 (\\d{3}) ").findAll(out).map { it.groupValues[1].toInt() }.toList()

    @Test
    fun simpleGet() {
        val out = run("GET /a?b=1 HTTP/1.1\r\nHost: x\r\n\r\n")
        assertEquals(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nX-Content-Type-Options: nosniff\r\n" +
                "Date: Sun, 06 Nov 1994 08:49:37 GMT\r\nContent-Length: 17\r\n\r\nGET /a?b=1 body=\n",
            out,
        )
    }

    @Test
    fun protocolErrorsExplainLikeGo() {
        // The body text of Go's net/http for the same requests (PLAN.md 1.5, compared by compat-tests).
        fun body(raw: String) = run(raw).substringAfter("\r\n\r\n")
        assertEquals("400 Bad Request: missing required Host header", body("GET / HTTP/1.1\r\n\r\n"))
        assertEquals("400 Bad Request: too many Host headers", body("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n"))
        assertEquals("505 HTTP Version Not Supported: unsupported protocol version", body("GET / HTTP/2.0\r\nHost: a\r\n\r\n"))
        assertEquals("400 Bad Request", body("GARBAGE\r\n\r\n"))
    }

    @Test
    fun keepAliveAndPipelining() {
        val out = run(
            "POST /1 HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\n\r\nabc" +
                "GET /2 HTTP/1.1\r\nHost: x\r\n\r\n" +
                "GET /3 HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n" +
                "GET /never HTTP/1.1\r\nHost: x\r\n\r\n",
            chunk = 7,
        )
        assertEquals(listOf(200, 200, 200), statuses(out))
        assertTrue("body=abc" in out && "GET /2" in out && "GET /3" in out && "never" !in out)
        assertTrue(out.trimEnd().endsWith("GET /3 body="))
        assertTrue("Connection: close" in out.substringAfter("GET /2"))
    }

    @Test
    fun http10ClosesByDefault() {
        val out = run("GET / HTTP/1.0\r\n\r\nGET / HTTP/1.0\r\n\r\n")
        assertEquals(listOf(200), statuses(out))
        assertTrue("Connection: close" in out)
    }

    @Test
    fun leadingEmptyLineIsIgnored() {
        assertEquals(listOf(200), statuses(run("\r\nGET / HTTP/1.1\r\nHost: x\r\n\r\n")))
    }

    @Test
    fun protocolErrors() {
        fun status(raw: String, config: HttpConnectionConfig = HttpConnectionConfig()) = statuses(run(raw, config = config)).single()
        // Smuggling defences (PLAN.md 2.2)
        assertEquals(400, status("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\nTransfer-Encoding: chunked\r\n\r\n"))
        assertEquals(411, status("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"))
        assertEquals(411, status("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip, chunked\r\n\r\n"))
        assertEquals(501, status("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: gzip\r\n\r\n"))
        assertEquals(400, status("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\nContent-Length: 4\r\n\r\nabcd"))
        assertEquals(400, status("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: +3\r\n\r\nabc"))
        assertEquals(400, status("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 3, 4\r\n\r\nabcd"))
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: x\r\nX: a\r\n b\r\n\r\n"))            // obs-fold
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: x\r\nX : a\r\n\r\n"))                 // space before colon
        assertEquals(400, status("GET / HTTP/1.1\nHost: x\n\n"))                                 // bare LF
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: x\rY: z\r\n\r\n"))                     // bare CR
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: a\u0000b\r\n\r\n"))                    // NUL in value
        assertEquals(400, status("GET / HTTP/1.1\r\n\r\n"))                                       // no Host
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: a\r\nHost: b\r\n\r\n"))                // two Hosts
        assertEquals(400, status("GET http://x/ HTTP/1.1\r\nHost: x\r\n\r\n"))                   // absolute-form
        assertEquals(400, status("GET /a#b HTTP/1.1\r\nHost: x\r\n\r\n"))
        assertEquals(400, status("GET /a b HTTP/1.1\r\nHost: x\r\n\r\n"))
        assertEquals(400, status("G(T / HTTP/1.1\r\nHost: x\r\n\r\n"))
        assertEquals(400, status("GET / HTTP/1.1 \r\nHost: x\r\n\r\n"))
        assertEquals(505, status("GET / HTTP/2.0\r\nHost: x\r\n\r\n"))
        assertEquals(400, status("GET / HTTX/1.1\r\nHost: x\r\n\r\n"))
        assertEquals(400, status("POST / HTTP/1.0\r\nTransfer-Encoding: chunked\r\n\r\n"))
        assertEquals(417, status("GET / HTTP/1.1\r\nHost: x\r\nExpect: something\r\n\r\n"))
        val small = HttpConnectionConfig(limits = HttpLimits(maxRequestLineBytes = 20, maxHeaderBytes = 40, maxHeaderCount = 2))
        assertEquals(414, status("GET /" + "a".repeat(30) + " HTTP/1.1\r\nHost: x\r\n\r\n", small))
        assertEquals(431, status("GET / HTTP/1.1\r\nHost: x\r\nX: " + "a".repeat(40) + "\r\n\r\n", small))
        assertEquals(431, status("GET / HTTP/1.1\r\nHost: x\r\nA: 1\r\nB: 2\r\n\r\n", small))
        assertEquals(400, status("GET / HTTP/1.1\r\nHost: x\r\n"))                               // truncated head
        val out = run("GET / HTTP/1.1\r\n\r\n")
        assertTrue(out.endsWith("Connection: close\r\n\r\n400 Bad Request: missing required Host header"))
    }

    @Test
    fun emptyConnectionWritesNothing() {
        assertEquals("", run(""))
    }

    @Test
    fun unreadBodyIsDrainedOrClosesConnection() {
        val ignoreBody = HttpHandler { HttpResponse(204) }
        val small = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhelloGET / HTTP/1.1\r\nHost: x\r\n\r\n"
        assertEquals(listOf(204, 204), statuses(run(small, ignoreBody)))
        val big = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhelloGET / HTTP/1.1\r\nHost: x\r\n\r\n"
        val out = run(big, ignoreBody, config = HttpConnectionConfig(maxDrainBytes = 2))
        assertEquals(listOf(204), statuses(out))
        assertTrue("Connection: close" in out)
    }

    @Test
    fun expectContinue() {
        val raw = "POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 3\r\nExpect: 100-continue\r\n\r\nabc"
        val out = run(raw)
        assertTrue(out.startsWith("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK"))
        // Not reading the body: no 100 is sent and the connection closes (the client may not send it).
        val rejected = run(raw + "GET / HTTP/1.1\r\nHost: x\r\n\r\n", HttpHandler { HttpResponse.text(413, "too big") })
        assertEquals(listOf(413), statuses(rejected))
        assertFalse("100 Continue" in rejected)
        assertTrue("Connection: close" in rejected)
    }

    @Test
    fun headHasNoBodyAnd204HasNoLength() {
        val out = run("HEAD / HTTP/1.1\r\nHost: x\r\n\r\n")
        assertTrue(out.endsWith("Content-Length: 13\r\n\r\n"), out)
        val nc = run("GET / HTTP/1.1\r\nHost: x\r\n\r\n", HttpHandler { HttpResponse(204) })
        assertFalse("Content-Length" in nc)
    }

    @Test
    fun handlerExceptionGives500AndClose() {
        val out = run("GET / HTTP/1.1\r\nHost: x\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\n\r\n", HttpHandler { error("boom") })
        assertEquals(listOf(500), statuses(out))
        assertFalse("boom" in out)
    }

    @Test
    fun bodyLimit() {
        val out = run("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 2000\r\n\r\n" + "a".repeat(2000), HttpHandler { req ->
            try { req.body.readAll(1024); HttpResponse(200) } catch (e: PayloadTooLargeException) { HttpResponse.text(413, "big") }
        })
        assertEquals(listOf(413), statuses(out))
    }

    @Test
    fun headersBuilderRejectsInjection() {
        val b = HeadersBuilder()
        assertTrue(runCatching { b.set("X", "a\r\nSet-Cookie: x") }.isFailure)
        assertTrue(runCatching { b.set("X Y", "a") }.isFailure)
        b.set("Content-Type", "a").set("content-type", "b").add("X", "1").add("X", "2")
        assertEquals(listOf("content-type" to "b", "X" to "1", "X" to "2"), b.build().toList())
    }
}
