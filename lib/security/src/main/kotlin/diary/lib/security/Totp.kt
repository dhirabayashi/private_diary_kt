package diary.lib.security

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 4648 Base32 (the alphabet of authenticator apps), without padding on output. */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHABET[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /** Case, spaces and padding are ignored; null for any other character or leftover bits that are set. */
    fun decode(text: String): ByteArray? {
        val out = ArrayList<Byte>(text.length * 5 / 8)
        var buffer = 0
        var bits = 0
        for (c in text) {
            if (c == ' ' || c == '=' || c == '-') continue
            val v = ALPHABET.indexOf(c.uppercaseChar())
            if (v < 0) return null
            buffer = (buffer shl 5) or v
            bits += 5
            if (bits >= 8) {
                out += (buffer shr (bits - 8)).toByte()
                bits -= 8
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        if (buffer != 0) return null
        return out.toByteArray()
    }
}

/**
 * Time-based one-time passwords (RFC 6238, over HOTP of RFC 4226): 6 digits, 30-second steps,
 * HMAC-SHA1, as every authenticator app expects. HMAC-SHA1 is the RFC's default and what apps
 * support everywhere; HMAC with SHA-1 is not broken by SHA-1's collisions. The HMAC is the JDK's.
 */
object Totp {
    const val DIGITS = 6
    const val STEP_SECONDS = 30L

    /** A new secret of 160 bits (RFC 4226's recommendation), from the CSPRNG (ASVS 5.0 6.5.3). */
    fun newSecret(): ByteArray = Secrets.bytes(20)

    /** The time step of [epochSeconds]. */
    fun step(epochSeconds: Long): Long = Math.floorDiv(epochSeconds, STEP_SECONDS)

    /** The code for [step] (HOTP with the step as the counter), as [DIGITS] digits. */
    fun code(secret: ByteArray, step: Long, digits: Int = DIGITS): String {
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(secret, "HmacSHA1")) }
        val h = mac.doFinal(ByteArray(8) { (step ushr (56 - 8 * it)).toByte() })
        val off = h[h.size - 1].toInt() and 0x0F
        val bin = ((h[off].toInt() and 0x7F) shl 24) or ((h[off + 1].toInt() and 0xFF) shl 16) or
            ((h[off + 2].toInt() and 0xFF) shl 8) or (h[off + 3].toInt() and 0xFF)
        var mod = 1
        repeat(digits) { mod *= 10 }
        return (bin % mod).toString().padStart(digits, '0')
    }

    /**
     * The step [code] is valid for at [epochSeconds], allowing one step of clock drift either way, and
     * only after [lastUsed] (ASVS 5.0 6.5.1: a code works once); null when it is not valid. Every
     * candidate is compared in constant time.
     */
    fun verify(secret: ByteArray, code: String, epochSeconds: Long, lastUsed: Long?): Long? {
        if (code.length != DIGITS || code.any { it !in '0'..'9' }) return null
        val now = step(epochSeconds)
        var found: Long? = null
        for (s in now - 1..now + 1) {
            if (Secrets.equal(code(secret, s), code) && found == null && (lastUsed == null || s > lastUsed)) found = s
        }
        return found
    }

    /** The `otpauth://` URI authenticator apps read (from a QR code or pasted). */
    fun uri(secret: ByteArray, issuer: String, account: String): String {
        fun enc(s: String) = diary.lib.text.PercentEncoding.encodeComponent(s)
        return "otpauth://totp/${enc(issuer)}:${enc(account)}?secret=${Base32.encode(secret)}&issuer=${enc(issuer)}" +
            "&algorithm=SHA1&digits=$DIGITS&period=$STEP_SECONDS"
    }
}
