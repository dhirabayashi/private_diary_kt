package diary.lib.http

import diary.lib.text.PercentEncoding

/** A malformed media type or multipart body. */
class MultipartException(message: String) : Exception(message)

/**
 * `type/subtype; name=value; …` as Go's `mime.ParseMediaType` reads it (PLAN.md 1.5): the type in
 * lower case, parameter names in lower case, values as tokens or quoted strings (a backslash escapes
 * only the characters a token cannot have; before any other it is itself, as browsers send it), and RFC 2231 extended values (`name*=UTF-8''%E2%82%AC`) decoded and preferred.
 */
object MediaType {
    class Parsed(val type: String, val params: Map<String, String>)

    private const val SPECIALS = "()<>@,;:\\\"/[]?="

    private fun isToken(c: Char) = c.code in 0x21..0x7E && c !in SPECIALS

    fun parse(value: String): Parsed {
        var i = 0
        val s = value
        fun skipWs() { while (i < s.length && (s[i] == ' ' || s[i] == '\t')) i++ }
        fun token(): String {
            val start = i
            while (i < s.length && isToken(s[i])) i++
            return s.substring(start, i)
        }
        skipWs()
        val type = buildString {
            append(token())
            if (i < s.length && s[i] == '/') { i++; append('/').append(token()) }
        }.lowercase()
        if (type.isEmpty()) throw MultipartException("no media type")
        val plain = HashMap<String, String>()
        val extended = HashMap<String, String>()
        while (true) {
            skipWs()
            if (i >= s.length) break
            if (s[i] != ';') throw MultipartException("expected ';' in media type")
            i++
            skipWs()
            if (i >= s.length) break // a trailing ';' is allowed
            val name = token().lowercase()
            if (name.isEmpty() || i >= s.length || s[i] != '=') throw MultipartException("bad media type parameter")
            i++
            val v = if (i < s.length && s[i] == '"') {
                i++
                buildString {
                    while (true) {
                        if (i >= s.length) throw MultipartException("unterminated quoted string")
                        val c = s[i++]
                        if (c == '"') break
                        if (c == '\\' && i < s.length && s[i] in SPECIALS) append(s[i++]) else append(c)
                    }
                }
            } else {
                token().also { if (it.isEmpty()) throw MultipartException("empty parameter value") }
            }
            val target = if (name.endsWith("*")) extended else plain
            val key = name.removeSuffix("*")
            if (key in target) throw MultipartException("duplicate parameter $key")
            target[key] = v
        }
        val params = HashMap(plain)
        for ((k, v) in extended) decode2231(v)?.let { params[k] = it }
        return Parsed(type, params)
    }

    /** `charset'lang'percent-encoded`; UTF-8 and US-ASCII only, as in Go. */
    private fun decode2231(v: String): String? {
        val parts = v.split('\'')
        if (parts.size != 3) return null
        val charset = parts[0].lowercase()
        if (charset != "utf-8" && charset != "us-ascii") return null
        return PercentEncoding.decode(parts[2])
    }
}

/** The headers of one part, and what they say. */
open class MultipartHead(val headers: Headers) {
    private val disposition by lazy { headers["Content-Disposition"]?.let { runCatching { MediaType.parse(it) }.getOrNull() } }

    /** The form field name (only for `form-data` dispositions, as Go's `FormName`). */
    val name: String? get() = disposition?.takeIf { it.type == "form-data" }?.params?.get("name")

    /** The `filename` parameter as sent (null when absent); callers apply their own path rules. */
    val filename: String? get() = disposition?.params?.get("filename")

    val contentType: String? get() = headers["Content-Type"]
}

/** One part of a `multipart/form-data` body, held in memory. */
class MultipartPart(headers: Headers, val data: ByteArray) : MultipartHead(headers)

/** Receives the bytes of one part as they are read. */
interface PartReceiver {
    fun write(buf: ByteArray, off: Int, len: Int)
    /** The part is complete. */
    fun end() {}
}

/** Reads up to [len] bytes into [buf]; -1 at the end. */
fun interface BodyInput {
    fun read(buf: ByteArray, off: Int, len: Int): Int
}

data class MultipartLimits(val maxParts: Int = 100, val maxPartHeaderBytes: Int = 8192)

/** A strict reader for `multipart/form-data` (PLAN.md 2.2), streaming so large parts never sit in memory. */
object Multipart {
    /** The boundary of a `multipart/form-data` Content-Type, or an exception. */
    fun boundary(contentType: String?): String {
        val mt = MediaType.parse(contentType ?: throw MultipartException("no Content-Type"))
        if (mt.type != "multipart/form-data") throw MultipartException("Content-Type is ${mt.type}, not multipart/form-data")
        val b = mt.params["boundary"] ?: throw MultipartException("no boundary")
        if (b.isEmpty() || b.length > 70) throw MultipartException("bad boundary")
        return b
    }

    /** Parses a body held in memory. */
    fun parse(body: ByteArray, boundary: String, limits: MultipartLimits = MultipartLimits()): List<MultipartPart> {
        var pos = 0
        val parts = ArrayList<MultipartPart>()
        stream(
            { buf, off, len -> if (pos >= body.size) -1 else minOf(len, body.size - pos).also { body.copyInto(buf, off, pos, pos + it); pos += it } },
            boundary, limits,
        ) { head ->
            object : PartReceiver {
                val out = Growable()
                override fun write(buf: ByteArray, off: Int, len: Int) = out.add(buf, off, len)
                override fun end() { parts += MultipartPart(head.headers, out.bytes()) }
            }
        }
        return parts
    }

    /**
     * Reads a body from [input]; for each part, [onPart] gets its headers and returns where its bytes
     * go (null to skip them). The bytes of a part are delivered in pieces, then [PartReceiver.end].
     */
    fun stream(input: BodyInput, boundary: String, limits: MultipartLimits = MultipartLimits(), onPart: (MultipartHead) -> PartReceiver?) {
        val r = Reader(input, boundary)
        r.first()
        var count = 0
        while (true) {
            if (r.startsWith(DASHDASH)) return // close delimiter; the epilogue is ignored
            r.skipPadding()
            if (!r.startsWith(CRLF)) throw MultipartException("boundary line not followed by CRLF")
            r.skip(2)
            if (++count > limits.maxParts) throw MultipartException("too many parts")
            val head = MultipartHead(r.headers(limits.maxPartHeaderBytes))
            val sink = onPart(head)
            r.body(sink)
            sink?.end()
        }
    }

    private val CRLF = "\r\n".encodeToByteArray()
    private val DASHDASH = "--".encodeToByteArray()

    /** A sliding window over the input. */
    private class Reader(private val input: BodyInput, boundary: String) {
        val dash = ("--$boundary").encodeToByteArray()
        val delimiter = ("\r\n--$boundary").encodeToByteArray()
        private var buf = ByteArray(64 * 1024)
        private var start = 0
        private var end = 0
        private var eof = false

        /** Makes at least [n] bytes available if the input has them; false at the end. */
        fun ensure(n: Int): Boolean {
            while (end - start < n) {
                if (eof) return false
                if (start > 0) { buf.copyInto(buf, 0, start, end); end -= start; start = 0 }
                if (end == buf.size) buf = buf.copyOf(buf.size * 2)
                val k = input.read(buf, end, buf.size - end)
                if (k < 0) eof = true else end += k
            }
            return true
        }

        fun startsWith(p: ByteArray): Boolean = ensure(p.size) && p.indices.all { buf[start + it] == p[it] }

        fun skip(n: Int) { start += n }

        fun skipPadding() {
            while (ensure(1) && (buf[start] == ' '.code.toByte() || buf[start] == '\t'.code.toByte())) start++
        }

        private fun find(p: ByteArray, from: Int): Int {
            var i = from
            while (i <= end - p.size) {
                if (buf[i] == p[0] && p.indices.all { buf[i + it] == p[it] }) return i
                i++
            }
            return -1
        }

        /** The first boundary: at the very start, or after a preamble line. */
        fun first() {
            if (startsWith(dash)) { skip(dash.size); return }
            while (true) {
                val i = find(delimiter, start)
                if (i >= 0) { start = i + delimiter.size; return }
                // Keep a possible partial delimiter at the end; drop the preamble before it.
                start = maxOf(start, end - delimiter.size + 1)
                if (!ensure(end - start + 1)) throw MultipartException("no boundary in body")
            }
        }

        fun headers(max: Int): Headers {
            if (startsWith(CRLF)) { skip(2); return Headers(emptyList()) }
            val crlf2 = "\r\n\r\n".encodeToByteArray()
            while (true) {
                val i = find(crlf2, start)
                if (i >= 0) {
                    if (i - start > max) throw MultipartException("part headers too long")
                    val text = buf.decodeToString(start, i)
                    start = i + 4
                    return Headers(text.split("\r\n").map { line ->
                        val colon = line.indexOf(':')
                        if (colon <= 0 || line[0] == ' ' || line[0] == '\t') throw MultipartException("bad part header line")
                        line.substring(0, colon).trim() to line.substring(colon + 1).trim()
                    })
                }
                if (end - start > max + 4) throw MultipartException("part headers too long")
                if (!ensure(end - start + 1)) throw MultipartException("part headers not terminated")
            }
        }

        /** Delivers the part's bytes up to the next delimiter, which is consumed. */
        fun body(sink: PartReceiver?) {
            while (true) {
                val i = find(delimiter, start)
                if (i >= 0) {
                    sink?.write(buf, start, i - start)
                    start = i + delimiter.size
                    return
                }
                // Everything but a possible partial delimiter at the end is data.
                val safe = end - delimiter.size + 1
                if (safe > start) { sink?.write(buf, start, safe - start); start = safe }
                if (!ensure(end - start + 1)) throw MultipartException("part not terminated")
            }
        }
    }

    private class Growable {
        private var b = ByteArray(256)
        private var n = 0
        fun add(src: ByteArray, off: Int, len: Int) {
            if (n + len > b.size) b = b.copyOf(maxOf(b.size * 2, n + len))
            src.copyInto(b, n, off, off + len)
            n += len
        }
        fun bytes() = b.copyOf(n)
    }
}
