package diary.compat

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/** A response as it came off the wire. Header names keep their spelling; lookups ignore case. */
class RawResponse(val status: Int, val headers: List<Pair<String, String>>, val body: ByteArray) {
    fun headerValues(name: String): List<String> = headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }
}

/**
 * A deliberately small HTTP/1.1 client over a plain socket, so that malformed requests go out byte for
 * byte as written. Every request is sent with `Connection: close` and the response is read to EOF.
 */
object RawHttp {
    fun send(host: String, port: Int, request: ByteArray): RawResponse {
        Socket().use { s ->
            s.soTimeout = 15_000
            s.connect(InetSocketAddress(host, port), 5_000)
            try {
                s.getOutputStream().apply { write(request); flush() }
            } catch (_: java.net.SocketException) {
                // The server answered early (e.g. 413 for a body over its limit) and closed; read that answer.
            }
            // Read what arrives; a server that closes with unread request bytes may reset the
            // connection after its response, so keep whatever came before the reset.
            val buf = ByteArrayOutputStream()
            val input = s.getInputStream()
            val chunk = ByteArray(65536)
            try {
                while (true) {
                    val n = input.read(chunk)
                    if (n < 0) break
                    buf.write(chunk, 0, n)
                }
            } catch (e: java.net.SocketException) {
                if (buf.size() == 0) return RawResponse(0, listOf("X-Connection-Error" to (e.message ?: "reset")), ByteArray(0))
            }
            return parse(buf.toByteArray())
        }
    }

    fun parse(all: ByteArray): RawResponse {
        val headEnd = indexOf(all, "\r\n\r\n".encodeToByteArray(), 0)
        require(headEnd >= 0) { "no response head in ${all.size} bytes: ${all.decodeToString().take(200)}" }
        val lines = all.copyOfRange(0, headEnd).decodeToString().split("\r\n")
        val status = lines[0].split(' ')[1].toInt()
        val headers = lines.drop(1).map { it.substringBefore(':') to it.substringAfter(':').trim() }
        var rest = all.copyOfRange(headEnd + 4, all.size)
        val te = headers.firstOrNull { it.first.equals("Transfer-Encoding", true) }?.second
        val cl = headers.firstOrNull { it.first.equals("Content-Length", true) }?.second?.toInt()
        rest = when {
            te != null && te.equals("chunked", true) -> dechunk(rest)
            cl != null -> rest.copyOf(minOf(cl, rest.size))
            else -> rest
        }
        return RawResponse(status, headers, rest)
    }

    private fun dechunk(b: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var p = 0
        while (true) {
            val eol = indexOf(b, "\r\n".encodeToByteArray(), p)
            val size = b.copyOfRange(p, eol).decodeToString().substringBefore(';').trim().toInt(16)
            p = eol + 2
            if (size == 0) break
            out.write(b, p, size)
            p += size + 2
        }
        return out.toByteArray()
    }

    private fun indexOf(b: ByteArray, pat: ByteArray, from: Int): Int {
        outer@ for (i in from..b.size - pat.size) {
            for (j in pat.indices) if (b[i + j] != pat[j]) continue@outer
            return i
        }
        return -1
    }
}
