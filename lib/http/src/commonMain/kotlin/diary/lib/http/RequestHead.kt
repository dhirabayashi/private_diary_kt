package diary.lib.http

import diary.lib.text.Ascii

enum class HttpVersion(val text: String) { HTTP_1_0("HTTP/1.0"), HTTP_1_1("HTTP/1.1") }

/**
 * Request line and header fields.
 * [path] and [query] are the raw (still percent-encoded) parts of the origin-form target.
 */
class RequestHead(
    val method: String,
    val target: String,
    val version: HttpVersion,
    val headers: Headers,
) {
    val path: String = target.substringBefore('?')
    val query: String? = if ('?' in target) target.substringAfter('?') else null

    /** Whether the client allows the connection to be reused after this request. */
    val clientKeepAlive: Boolean
        get() {
            val tokens = headers.getAll("Connection").flatMap { it.split(',') }.map { Ascii.toLower(it.trim()) }
            return when (version) {
                HttpVersion.HTTP_1_1 -> "close" !in tokens
                HttpVersion.HTTP_1_0 -> "keep-alive" in tokens
            }
        }
}

data class HttpLimits(
    val maxRequestLineBytes: Int = 8 * 1024,
    val maxHeaderBytes: Int = 16 * 1024,
    val maxHeaderCount: Int = 100,
)

/** A request the server must answer with [status] and then close the connection. */
/**
 * A request the server cannot accept. [detail] is for logs; [public] is appended to the response body
 * after the status (`400 Bad Request: <public>`), as Go's net/http does for the same cases (PLAN.md 1.5).
 */
class HttpProtocolError(val status: Int, val detail: String, val public: String? = null) : Exception("$status: $detail")

/**
 * Strict parser for the request head (RFC 9112), PLAN.md 2.2:
 * CRLF line endings only, no obs-fold, no whitespace before the colon, token method, origin-form target
 * of visible ASCII, `HTTP/1.0` or `HTTP/1.1`, exactly one Host for HTTP/1.1, size limits.
 */
object RequestHeadParser {
    private const val MAX_LEADING_EMPTY_LINES = 2

    /** Returns null when the stream ends before any byte of a request (normal end of a keep-alive connection). */
    fun parse(src: BufferedByteSource, limits: HttpLimits = HttpLimits()): RequestHead? {
        var line: BufferedByteSource.Line
        var empties = 0
        var started = false
        while (true) {
            line = src.readLine(limits.maxRequestLineBytes)
            if (line is BufferedByteSource.Line.Ok && line.bytes.isEmpty() && empties < MAX_LEADING_EMPTY_LINES) {
                empties++; started = true; continue // RFC 9112 2.2: ignore a leading empty line
            }
            break
        }
        val requestLine = when (line) {
            is BufferedByteSource.Line.Ok -> line.bytes
            BufferedByteSource.Line.EndOfStream -> if (started) throw HttpProtocolError(400, "truncated request") else return null
            BufferedByteSource.Line.TooLong -> throw HttpProtocolError(HttpStatus.URI_TOO_LONG, "request line too long")
            BufferedByteSource.Line.BadTerminator -> throw HttpProtocolError(400, "bad line terminator")
        }
        val (method, target, version) = parseRequestLine(latin1(requestLine))

        val fields = ArrayList<Pair<String, String>>()
        var total = 0
        while (true) {
            val remaining = limits.maxHeaderBytes - total
            val l = src.readLine(maxOf(remaining, 0))
            val bytes = when (l) {
                is BufferedByteSource.Line.Ok -> l.bytes
                BufferedByteSource.Line.EndOfStream -> throw HttpProtocolError(400, "truncated header")
                BufferedByteSource.Line.TooLong -> throw HttpProtocolError(HttpStatus.HEADER_FIELDS_TOO_LARGE, "header too large")
                BufferedByteSource.Line.BadTerminator -> throw HttpProtocolError(400, "bad line terminator")
            }
            if (bytes.isEmpty()) break
            total += bytes.size + 2
            if (fields.size >= limits.maxHeaderCount) throw HttpProtocolError(HttpStatus.HEADER_FIELDS_TOO_LARGE, "too many header fields")
            fields += parseField(bytes)
        }
        val headers = Headers(fields)
        if (version == HttpVersion.HTTP_1_1) {
            when (headers.getAll("Host").size) {
                0 -> throw HttpProtocolError(400, "missing Host", "missing required Host header")
                1 -> Unit
                else -> throw HttpProtocolError(400, "repeated Host", "too many Host headers")
            }
        }
        return RequestHead(method, target, version, headers)
    }

    private fun latin1(b: ByteArray): String = buildString(b.size) { for (x in b) append((x.toInt() and 0xFF).toChar()) }

    private fun parseRequestLine(s: String): Triple<String, String, HttpVersion> {
        val sp1 = s.indexOf(' ')
        val sp2 = if (sp1 < 0) -1 else s.indexOf(' ', sp1 + 1)
        if (sp1 <= 0 || sp2 < 0 || s.indexOf(' ', sp2 + 1) >= 0) throw HttpProtocolError(400, "malformed request line")
        val method = s.substring(0, sp1)
        val target = s.substring(sp1 + 1, sp2)
        val versionText = s.substring(sp2 + 1)
        if (!method.all(HttpSyntax::isTokenChar)) throw HttpProtocolError(400, "invalid method")
        val version = HttpVersion.entries.firstOrNull { it.text == versionText }
            ?: if (versionText.length == 8 && versionText.startsWith("HTTP/") && Ascii.isDigit(versionText[5]) &&
                versionText[6] == '.' && Ascii.isDigit(versionText[7])
            ) throw HttpProtocolError(HttpStatus.HTTP_VERSION_NOT_SUPPORTED, "unsupported version", "unsupported protocol version")
            else throw HttpProtocolError(400, "malformed version")
        // Origin-form only: "/" followed by visible ASCII, no fragment.
        if (target.isEmpty() || target[0] != '/' || target.any { it < '!' || it > '~' || it == '#' }) {
            throw HttpProtocolError(400, "invalid request target")
        }
        return Triple(method, target, version)
    }

    private fun parseField(b: ByteArray): Pair<String, String> {
        val first = b[0].toInt()
        if (first == ' '.code || first == '\t'.code) throw HttpProtocolError(400, "obsolete line folding")
        val colon = b.indexOf(':'.code.toByte())
        if (colon <= 0) throw HttpProtocolError(400, "malformed header field")
        val name = latin1(b.copyOfRange(0, colon))
        if (!name.all(HttpSyntax::isTokenChar)) throw HttpProtocolError(400, "invalid header name")
        var start = colon + 1
        var end = b.size
        while (start < end && (b[start] == SP || b[start] == HT)) start++
        while (end > start && (b[end - 1] == SP || b[end - 1] == HT)) end--
        for (i in start until end) {
            val c = b[i].toInt() and 0xFF
            if (c < 0x20 && c != 0x09 || c == 0x7F) throw HttpProtocolError(400, "invalid header value")
        }
        return name to latin1(b.copyOfRange(start, end))
    }

    private const val SP: Byte = 32
    private const val HT: Byte = 9
}

/** How the request body is delimited (RFC 9112 6.3), with the smuggling defences of PLAN.md 2.2. */
object BodyFraming {
    /** Returns the body length in bytes (0 when there is none). */
    fun contentLength(head: RequestHead): Long {
        val te = head.headers.getAll("Transfer-Encoding")
        val cl = head.headers.getAll("Content-Length")
        if (te.isNotEmpty()) {
            if (cl.isNotEmpty()) throw HttpProtocolError(400, "both Transfer-Encoding and Content-Length")
            if (head.version == HttpVersion.HTTP_1_0) throw HttpProtocolError(400, "Transfer-Encoding in HTTP/1.0")
            val last = te.last().split(',').last().trim()
            // Chunked bodies are not supported (PLAN.md 2.2): ask for a Content-Length instead.
            if (Ascii.equalsIgnoreCase(last, "chunked")) throw HttpProtocolError(HttpStatus.LENGTH_REQUIRED, "chunked request body")
            throw HttpProtocolError(HttpStatus.NOT_IMPLEMENTED, "unsupported transfer coding")
        }
        if (cl.isEmpty()) return 0
        val values = cl.flatMap { it.split(',') }.map { it.trim() }
        val n = Ascii.parseNonNegativeLong(values[0]) ?: throw HttpProtocolError(400, "invalid Content-Length")
        if (values.any { it != values[0] }) throw HttpProtocolError(400, "conflicting Content-Length")
        return n
    }
}
