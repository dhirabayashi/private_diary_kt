package diary.framework.web

import diary.lib.http.ByteSink
import diary.lib.http.Headers
import diary.lib.http.HttpHandler
import diary.lib.http.HttpRequest
import diary.lib.http.HttpVersion
import diary.lib.http.RequestBody
import diary.lib.http.RequestHead

/**
 * Sends requests straight to a handler without sockets (PLAN.md 2.5: test support is a feature).
 * HTTP parsing and framing are bypassed; use the real server for protocol-level tests.
 */
class TestClient(
    private val handler: HttpHandler,
    private val defaultHeaders: List<Pair<String, String>> = listOf("Host" to "localhost"),
    /** The peer the requests seem to come from. */
    private val remoteAddress: String = "test",
) {
    class Response(val status: Int, val headers: Headers, val body: ByteArray) {
        val text: String get() = body.decodeToString()
        fun header(name: String): String? = headers[name]
    }

    fun request(method: String, target: String, body: ByteArray = ByteArray(0), headers: List<Pair<String, String>> = emptyList()): Response {
        val head = RequestHead(method, target, HttpVersion.HTTP_1_1, Headers(defaultHeaders + headers))
        val response = handler.handle(HttpRequest(head, MemoryBody(body), remoteAddress))
        val out = ArrayList<Byte>()
        if (method != "HEAD") {
            response.body.writeTo(object : ByteSink {
                override fun write(buf: ByteArray, off: Int, len: Int) { for (i in off until off + len) out += buf[i] }
            })
        }
        return Response(response.status, response.headers, out.toByteArray())
    }

    fun get(target: String, headers: List<Pair<String, String>> = emptyList()) = request("GET", target, headers = headers)
    fun delete(target: String) = request("DELETE", target)
    fun post(target: String, json: String) = request("POST", target, json.encodeToByteArray(), listOf("Content-Type" to "application/json"))
    fun put(target: String, json: String) = request("PUT", target, json.encodeToByteArray(), listOf("Content-Type" to "application/json"))

    private class MemoryBody(private val bytes: ByteArray) : RequestBody {
        private var pos = 0
        override val length: Long get() = bytes.size.toLong()
        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (pos >= bytes.size) return -1
            val n = minOf(len, bytes.size - pos)
            bytes.copyInto(buf, off, pos, pos + n)
            pos += n
            return n
        }
    }
}
