package diary.lib.http

import diary.lib.fuzz.Fuzz
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Clock
import kotlin.time.Instant

/** Fuzzing of the HTTP parsers (PLAN.md S2): requests on a connection, media types, multipart, PEM. */
class HttpFuzzTest {
    private class Source(private val data: ByteArray, private val chunk: Int) : ByteSource {
        private var pos = 0
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos, chunk)
            data.copyInto(buf, off, pos, pos + n)
            pos += n
            return n
        }
    }

    private class Sink : ByteSink {
        val out = java.io.ByteArrayOutputStream()
        override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
    }

    private val clock = object : Clock { override fun now() = Instant.fromEpochSeconds(784111777) }

    /** Checks what the parser let through, then echoes the request (reading at most 4 KiB of body). */
    private val handler = HttpHandler { req ->
        val h = req.head
        check(h.method.isNotEmpty() && h.method.all { it.code in 0x21..0x7E }) { "method ${h.method}" }
        check(h.target.none { it == '\r' || it == '\n' || it == ' ' || it == '\u0000' }) { "target ${h.target}" }
        for ((k, v) in h.headers) {
            check(k.isNotEmpty() && k.none { it.code <= 0x20 || it == ':' || it.code >= 0x7F }) { "header name $k" }
            check(v.none { it == '\r' || it == '\n' || it == '\u0000' }) { "header value $v" }
            check(v == v.trim(' ', '\t')) { "header value not trimmed: '$v'" }
        }
        val body = req.body.readAll(4096)
        HttpResponse.text(200, "${h.method} ${h.target} ${h.headers.size} ${body.size}")
    }

    private fun serve(input: ByteArray, chunk: Int, buffer: Int): ByteArray {
        val sink = Sink()
        var handlerError: Throwable? = null
        HttpConnection(BufferedByteSource(Source(input, chunk), buffer), sink, "fuzz", handler, clock = clock, onHandlerError = { handlerError = it }).run()
        // The checks above fail as an IllegalStateException; anything the body read throws is the client's fault.
        handlerError?.let { if (it is IllegalStateException) throw AssertionError("the parser let through: ${it.message}", it) }
        return sink.out.toByteArray()
    }

    private val requests = listOf(
        "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n",
        "GET /api/entries?q=%E6%97%A5&page=2 HTTP/1.1\r\nHost: localhost:8080\r\nAccept: */*\r\nUser-Agent: fuzz\r\n\r\n",
        "POST /api/entries HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 30\r\n\r\n{\"date\":\"2024-03-15\",\"body\":\"\"}",
        "PUT /x HTTP/1.1\r\nHost: a\r\nExpect: 100-continue\r\nContent-Length: 5\r\n\r\nhello",
        "GET /a HTTP/1.1\r\nHost: a\r\n\r\nGET /b HTTP/1.1\r\nHost: a\r\nConnection: close\r\n\r\n",
        "GET / HTTP/1.0\r\nConnection: keep-alive\r\n\r\nHEAD / HTTP/1.0\r\n\r\n",
        "POST /u HTTP/1.1\r\nHost: a\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n",
        "DELETE /api/images/3 HTTP/1.1\r\nHost: a\r\nCookie: diary_session=abc\r\nX-CSRF-Token: t\r\nContent-Length: 0\r\n\r\n",
    ).map { it.encodeToByteArray() }

    private val httpTokens = listOf(
        "\r\n", "\r\n\r\n", "\n", " ", "\t", ":", "\u0000", "HTTP/1.1", "HTTP/1.0", "HTTP/2.0", "GET ", "POST ", "HEAD ", "OPTIONS * ",
        "Host: ", "Content-Length: ", "Content-Length: 99999999999999999999", "Content-Length: -1", "Content-Length: +5",
        "Transfer-Encoding: chunked", "Expect: 100-continue", "Connection: close", "Connection: keep-alive, Upgrade",
        "%00", "%zz", "?", "#", "ÿ", "æ\u0097¥",
    ).map { it.encodeToByteArray() }

    @Test
    fun requestsOnAConnection() {
        Fuzz.run(Fuzz.Target("http-connection", requests, httpTokens, maxLength = 64 * 1024, rejects = { false }) { input ->
            val whole = serve(input, Int.MAX_VALUE, 16 * 1024)
            // The answer must not depend on how the bytes arrive, nor on the buffer size.
            val trickle = serve(input, 1 + (input.size % 7), 64 + input.size % 100)
            assertContentEquals(whole, trickle, "the same request read in pieces got another answer")
            // The statuses (and protocol error texts) in order: how far the input got.
            Regex("HTTP/1.1 (\\d{3})[^\\r]*\\r\\n|\\r\\n\\r\\n(\\d{3} [^\\r\\n]*)").findAll(whole.decodeToString()).joinToString(",") { it.groupValues[1] + it.groupValues[2] }
        })
    }

    @Test
    fun mediaTypes() {
        val seeds = listOf(
            "multipart/form-data; boundary=----x", "text/plain; charset=utf-8", "form-data; name=\"image\"; filename=\"a.png\"",
            "form-data; name=file; filename*=UTF-8''%E6%97%A5.txt", "attachment; filename*=utf-8'ja'a%20b.zip; filename=\"x\\\"y\"",
        ).map { it.encodeToByteArray() }
        val tokens = listOf(";", "=", "\"", "\\", "*", "'", "%", "filename*=", "boundary=", " ", "UTF-8''", "%E6%97").map { it.encodeToByteArray() }
        Fuzz.run(Fuzz.Target("media-type", seeds, tokens, maxLength = 4096, rejects = { it is MultipartException }) { input ->
            val s = input.decodeToString()
            val mt = MediaType.parse(s)
            check(mt.type == mt.type.lowercase()) { "type not lower case: ${mt.type}" }
            runCatching { Multipart.boundary(s) }.exceptionOrNull()?.let { if (it !is MultipartException) throw it }
        })
    }

    @Test
    fun multipartBodies() {
        val b = "----fuzzBoundary"
        fun part(name: String, filename: String?, data: String) =
            "--$b\r\nContent-Disposition: form-data; name=\"$name\"${filename?.let { "; filename=\"$it\"" } ?: ""}\r\nContent-Type: application/octet-stream\r\n\r\n$data\r\n"
        val seeds = listOf(
            part("image", "a.png", "\u0089PNG\r\n\u001a\n") + "--$b--\r\n",
            "preamble\r\n" + part("overwrite", null, "true") + part("file", "20240101.txt", "一月一日\r\n--$b-not\r\n") + "--$b--\r\nepilogue",
            "--$b  \t\r\n\r\n\r\n--$b--",
        ).map { it.encodeToByteArray() }
        val tokens = listOf("\r\n", "--", "--$b", "\r\n--$b", "\r\n--$b--", "Content-Disposition: ", "form-data; name=", " \t").map { it.encodeToByteArray() }
        val limits = MultipartLimits(maxParts = 20, maxPartHeaderBytes = 1024)

        fun streamed(input: ByteArray, chunk: Int): List<Pair<List<Pair<String, String>>, ByteArray>> {
            var pos = 0
            val parts = ArrayList<Pair<List<Pair<String, String>>, ByteArray>>()
            Multipart.stream({ buf, off, len -> if (pos >= input.size) -1 else minOf(len, input.size - pos, chunk).also { input.copyInto(buf, off, pos, pos + it); pos += it } }, b, limits) { head ->
                object : PartReceiver {
                    val out = java.io.ByteArrayOutputStream()
                    override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
                    override fun end() { parts += head.headers.toList() to out.toByteArray() }
                }
            }
            return parts
        }

        Fuzz.run(Fuzz.Target("multipart", seeds, tokens, maxLength = 64 * 1024, rejects = { it is MultipartException }) { input ->
            val whole = runCatching { Multipart.parse(input, b, limits).map { it.headers.toList() to it.data } }
            val pieces = runCatching { streamed(input, 1 + input.size % 13) }
            // Both read the same body: the same parts, or both refuse it.
            assertEquals(whole.isSuccess, pieces.isSuccess, "parse: ${whole.exceptionOrNull()}, stream: ${pieces.exceptionOrNull()}")
            whole.exceptionOrNull()?.let { throw it }
            val w = whole.getOrThrow()
            val p = pieces.getOrThrow()
            assertEquals(w.map { it.first }, p.map { it.first })
            w.zip(p).forEach { (x, y) -> assertContentEquals(x.second, y.second) }
            "${w.size} parts"
        })
    }

    @Test
    fun pemAndPkcs8() {
        fun pem(label: String, der: ByteArray) =
            "-----BEGIN $label-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $label-----\n"
        val ec = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair().private.encoded
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair().private.encoded
        val seeds = listOf(pem("PRIVATE KEY", ec), pem("PRIVATE KEY", rsa) + pem("CERTIFICATE", ByteArray(40) { it.toByte() })).map { it.encodeToByteArray() }
        val tokens = listOf("-----BEGIN ", "-----END ", "-----", "PRIVATE KEY", "\n", "\r\n", "=", "==", "+", "/").map { it.encodeToByteArray() }
        Fuzz.run(Fuzz.Target("pem", seeds, tokens, maxLength = 16 * 1024, rejects = { it is PemException }) { input ->
            for (block in Pem.parse(input.decodeToString())) if (block.label == "PRIVATE KEY") Pkcs8.algorithm(block.der)
        })
        Fuzz.run(Fuzz.Target("pkcs8", listOf(ec, rsa), maxLength = 4096, rejects = { it is PemException }) { Pkcs8.algorithm(it) })
    }
}
