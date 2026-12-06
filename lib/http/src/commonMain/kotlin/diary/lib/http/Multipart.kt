package diary.lib.http

import diary.lib.text.PercentEncoding

/** A malformed media type or multipart body. */
class MultipartException(message: String) : Exception(message)

/**
 * `type/subtype; name=value; …` as Go's `mime.ParseMediaType` reads it (PLAN.md 1.5): the type in
 * lower case, parameter names in lower case, values as tokens or quoted strings (with backslash
 * escapes), and RFC 2231 extended values (`name*=UTF-8''%E2%82%AC`) decoded and preferred.
 */
object MediaType {
    class Parsed(val type: String, val params: Map<String, String>)

    private fun isToken(c: Char) = c.code in 0x21..0x7E && c !in "()<>@,;:\\\"/[]?="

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
                        if (c == '\\' && i < s.length) append(s[i++]) else append(c)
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

/** One part of a `multipart/form-data` body. */
class MultipartPart(val headers: Headers, val data: ByteArray) {
    private val disposition by lazy { headers["Content-Disposition"]?.let { runCatching { MediaType.parse(it) }.getOrNull() } }

    /** The form field name (only for `form-data` dispositions, as Go's `FormName`). */
    val name: String? get() = disposition?.takeIf { it.type == "form-data" }?.params?.get("name")

    /** The `filename` parameter as sent (null when absent); callers apply their own path rules. */
    val filename: String? get() = disposition?.params?.get("filename")

    val contentType: String? get() = headers["Content-Type"]
}

data class MultipartLimits(val maxParts: Int = 100, val maxPartHeaderBytes: Int = 8192)

/** A strict reader for `multipart/form-data` bodies held in memory (PLAN.md 2.2). */
object Multipart {
    /** The boundary of a `multipart/form-data` Content-Type, or an exception. */
    fun boundary(contentType: String?): String {
        val mt = MediaType.parse(contentType ?: throw MultipartException("no Content-Type"))
        if (mt.type != "multipart/form-data") throw MultipartException("Content-Type is ${mt.type}, not multipart/form-data")
        val b = mt.params["boundary"] ?: throw MultipartException("no boundary")
        if (b.isEmpty() || b.length > 70) throw MultipartException("bad boundary")
        return b
    }

    fun parse(body: ByteArray, boundary: String, limits: MultipartLimits = MultipartLimits()): List<MultipartPart> {
        val dash = ("--$boundary").encodeToByteArray()
        val delimiter = ("\r\n--$boundary").encodeToByteArray()
        // The first boundary: at the very start, or after a preamble line.
        var p = if (startsWith(body, 0, dash)) 0 else indexOf(body, delimiter, 0).let { if (it < 0) throw MultipartException("no boundary in body") else it + 2 }
        p += dash.size
        val parts = ArrayList<MultipartPart>()
        while (true) {
            if (startsWith(body, p, "--".encodeToByteArray())) return parts // close delimiter; the epilogue is ignored
            while (p < body.size && (body[p] == ' '.code.toByte() || body[p] == '\t'.code.toByte())) p++ // transport padding
            if (!startsWith(body, p, CRLF)) throw MultipartException("boundary line not followed by CRLF")
            p += 2
            if (parts.size >= limits.maxParts) throw MultipartException("too many parts")
            val headerEnd = indexOf(body, CRLFCRLF, p, maxOf(p, minOf(body.size, p + limits.maxPartHeaderBytes + 4)))
            val headers = if (startsWith(body, p, CRLF)) {
                p += 2
                Headers(emptyList())
            } else {
                if (headerEnd < 0) throw MultipartException("part headers too long or unterminated")
                val h = parseHeaders(body.decodeToString(p, headerEnd))
                p = headerEnd + 4
                h
            }
            val end = indexOf(body, delimiter, p)
            if (end < 0) throw MultipartException("part not terminated")
            parts += MultipartPart(headers, body.copyOfRange(p, end))
            p = end + delimiter.size
        }
    }

    private val CRLF = "\r\n".encodeToByteArray()
    private val CRLFCRLF = "\r\n\r\n".encodeToByteArray()

    private fun parseHeaders(text: String): Headers {
        val fields = text.split("\r\n").map { line ->
            val colon = line.indexOf(':')
            if (colon <= 0 || line[0] == ' ' || line[0] == '\t') throw MultipartException("bad part header line")
            line.substring(0, colon).trim() to line.substring(colon + 1).trim()
        }
        return Headers(fields)
    }

    private fun startsWith(b: ByteArray, at: Int, p: ByteArray): Boolean =
        at + p.size <= b.size && p.indices.all { b[at + it] == p[it] }

    private fun indexOf(b: ByteArray, p: ByteArray, from: Int, to: Int = b.size): Int {
        if (p.isEmpty()) return from
        val first = p[0]
        var i = from
        val last = to - p.size
        while (i <= last) {
            if (b[i] == first && startsWith(b, i, p)) return i
            i++
        }
        return -1
    }
}
