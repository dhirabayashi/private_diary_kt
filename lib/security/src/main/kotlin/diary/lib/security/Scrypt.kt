package diary.lib.security

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** scrypt (RFC 7914), the way [Age] turns a passphrase into a key. It takes 128 * [derive]'s n * r bytes of memory. */
internal object Scrypt {
    fun derive(password: ByteArray, salt: ByteArray, logN: Int, r: Int, p: Int, outBytes: Int): ByteArray {
        require(logN in 1..24 && r >= 1 && p >= 1) { "bad scrypt parameters" }
        val n = 1 shl logN
        val words = 32 * r
        val b = pbkdf2(password, salt, Math.multiplyExact(p, 128 * r))
        val memory = IntArray(Math.multiplyExact(n, words))
        var x = IntArray(words)
        var y = IntArray(words)
        for (part in 0 until p) {
            val at = part * 128 * r
            for (k in 0 until words) x[k] = le32(b, at + 4 * k)
            for (i in 0 until n) {
                x.copyInto(memory, i * words)
                mix(x, y, r)
                x = y.also { y = x }
            }
            repeat(n) {
                val j = (x[words - 16] and (n - 1)) * words
                for (k in 0 until words) x[k] = x[k] xor memory[j + k]
                mix(x, y, r)
                x = y.also { y = x }
            }
            for (k in 0 until 4 * words) b[at + k] = (x[k / 4] ushr (8 * (k % 4))).toByte()
        }
        memory.fill(0)
        return pbkdf2(password, b, outBytes)
    }

    private fun le32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or (b[at + 3].toInt() shl 24)

    /** PBKDF2-HMAC-SHA256 with one iteration. The JDK's own takes the password as characters, not bytes. */
    private fun pbkdf2(password: ByteArray, salt: ByteArray, outBytes: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // HMAC fills a key up with zeros, so this is the empty key, which the JDK refuses.
        mac.init(SecretKeySpec(password.ifEmpty { ByteArray(1) }, "HmacSHA256"))
        val out = ByteArray(outBytes)
        var at = 0
        var i = 1
        while (at < outBytes) {
            mac.update(salt)
            val h = mac.doFinal(ByteArray(4) { (i ushr (24 - 8 * it)).toByte() })
            h.copyInto(out, at, 0, minOf(h.size, outBytes - at))
            at += h.size
            i++
        }
        return out
    }

    private fun ByteArray.ifEmpty(other: () -> ByteArray) = if (isEmpty()) other() else this

    /** scryptBlockMix from [x] to [y]. */
    private fun mix(x: IntArray, y: IntArray, r: Int) {
        val t = IntArray(16)
        val s = IntArray(16)
        x.copyInto(t, 0, x.size - 16)
        for (i in 0 until 2 * r) {
            for (k in 0 until 16) t[k] = t[k] xor x[16 * i + k]
            t.copyInto(s)
            repeat(4) {
                quarter(s, 0, 4, 8, 12); quarter(s, 5, 9, 13, 1); quarter(s, 10, 14, 2, 6); quarter(s, 15, 3, 7, 11)
                quarter(s, 0, 1, 2, 3); quarter(s, 5, 6, 7, 4); quarter(s, 10, 11, 8, 9); quarter(s, 15, 12, 13, 14)
            }
            for (k in 0 until 16) t[k] += s[k]
            t.copyInto(y, 16 * (i / 2 + (i and 1) * r))
        }
    }

    /** Of Salsa20. */
    private fun quarter(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[b] = s[b] xor (s[a] + s[d]).rotateLeft(7)
        s[c] = s[c] xor (s[b] + s[a]).rotateLeft(9)
        s[d] = s[d] xor (s[c] + s[b]).rotateLeft(13)
        s[a] = s[a] xor (s[d] + s[c]).rotateLeft(18)
    }
}
