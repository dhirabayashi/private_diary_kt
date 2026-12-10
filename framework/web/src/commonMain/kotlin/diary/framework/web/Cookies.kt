package diary.framework.web

/** The `Cookie` request header and the `Set-Cookie` response header (RFC 6265), the parts sessions need. */
object Cookies {
    /** Name → value from every `Cookie` header; the first of duplicate names wins. Malformed pairs are skipped. */
    fun parse(headers: List<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (h in headers) {
            for (part in h.split(';')) {
                val p = part.trim()
                val eq = p.indexOf('=')
                if (eq <= 0) continue
                val name = p.substring(0, eq).trim()
                var value = p.substring(eq + 1).trim()
                if (value.length >= 2 && value.startsWith('"') && value.endsWith('"')) value = value.substring(1, value.length - 1)
                if (name.isEmpty() || !name.all(::isToken) || !value.all(::isValueChar)) continue
                if (name !in out) out[name] = value
            }
        }
        return out
    }

    enum class SameSite { STRICT, LAX }

    /** A `Set-Cookie` value. [maxAgeSeconds] null makes a session cookie; 0 deletes the cookie. */
    fun format(
        name: String,
        value: String,
        path: String = "/",
        secure: Boolean,
        httpOnly: Boolean = true,
        sameSite: SameSite = SameSite.STRICT,
        maxAgeSeconds: Long? = null,
    ): String {
        require(name.isNotEmpty() && name.all(::isToken)) { "bad cookie name" }
        require(value.all(::isValueChar)) { "bad cookie value" }
        require(!name.startsWith("__Host-") || (secure && path == "/")) { "__Host- cookies must be Secure with Path=/" }
        return buildString {
            append(name).append('=').append(value)
            append("; Path=").append(path)
            if (maxAgeSeconds != null) append("; Max-Age=").append(maxAgeSeconds)
            if (secure) append("; Secure")
            if (httpOnly) append("; HttpOnly")
            append("; SameSite=").append(if (sameSite == SameSite.STRICT) "Strict" else "Lax")
        }
    }

    private fun isToken(c: Char) = c.code in 0x21..0x7E && c !in "()<>@,;:\\\"/[]?={}"

    /** RFC 6265 cookie-octet. */
    private fun isValueChar(c: Char) = c.code == 0x21 || c.code in 0x23..0x2B || c.code in 0x2D..0x3A || c.code in 0x3C..0x5B || c.code in 0x5D..0x7E
}
