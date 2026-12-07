package diary.lib.http

import kotlin.io.encoding.Base64

/** A PEM file that cannot be used; the message says why, for the operator. */
class PemException(message: String) : Exception(message)

/**
 * PEM text (RFC 7468) as written by openssl and certbot: `-----BEGIN LABEL-----`, Base64 lines,
 * `-----END LABEL-----`. Text between blocks is ignored (openssl's "Bag Attributes", comments).
 * Legacy encrypted blocks (with `Proc-Type:` headers) are refused (PLAN.md 2.4).
 */
object Pem {
    class Block(val label: String, val der: ByteArray)

    fun parse(text: String): List<Block> {
        val blocks = ArrayList<Block>()
        val lines = text.lines().map { it.trimEnd('\r', ' ', '\t') }
        var i = 0
        while (i < lines.size) {
            val label = boundary(lines[i], "BEGIN")
            if (label == null) { i++; continue }
            val body = StringBuilder()
            i++
            while (true) {
                if (i >= lines.size) throw PemException("PEM block '$label' has no END line")
                val line = lines[i].trim()
                val end = boundary(line, "END")
                if (end != null) {
                    if (end != label) throw PemException("PEM block 'BEGIN $label' ends with 'END $end'")
                    break
                }
                if (':' in line) throw PemException("PEM block '$label' has headers (an encrypted or legacy key is not supported)")
                body.append(line)
                i++
            }
            i++
            val der = try {
                Base64.Default.decode(body.toString())
            } catch (_: IllegalArgumentException) {
                throw PemException("PEM block '$label' is not valid Base64")
            }
            if (der.isEmpty()) throw PemException("PEM block '$label' is empty")
            blocks += Block(label, der)
        }
        return blocks
    }

    private fun boundary(line: String, kind: String): String? {
        val prefix = "-----$kind "
        if (!line.startsWith(prefix) || !line.endsWith("-----") || line.length < prefix.length + 5) return null
        return line.substring(prefix.length, line.length - 5)
    }
}

/** The key algorithm of a PKCS#8 `PrivateKeyInfo` (RFC 5958), read from its DER. */
object Pkcs8 {
    enum class Algorithm { RSA, EC }

    private val RSA_OID = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01)
    private val EC_OID = byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01)

    /** RSA or EC; [PemException] for anything else or malformed DER. */
    fun algorithm(der: ByteArray): Algorithm {
        val r = Der(der)
        r.enter(0x30) // PrivateKeyInfo
        r.skip(0x02) // version
        r.enter(0x30) // AlgorithmIdentifier
        val oid = r.read(0x06)
        return when {
            oid.contentEquals(RSA_OID) -> Algorithm.RSA
            oid.contentEquals(EC_OID) -> Algorithm.EC
            else -> throw PemException("unsupported private key algorithm (RSA and ECDSA keys are supported)")
        }
    }

    /** Just enough DER to walk into SEQUENCEs and read the first elements. */
    private class Der(private val b: ByteArray) {
        private var pos = 0

        private fun header(tag: Int): Int {
            if (pos >= b.size || (b[pos].toInt() and 0xFF) != tag) throw PemException("private key is not PKCS#8 DER")
            pos++
            if (pos >= b.size) throw PemException("private key is not PKCS#8 DER")
            val first = b[pos++].toInt() and 0xFF
            val len = if (first < 0x80) first else {
                val n = first and 0x7F
                if (n == 0 || n > 4 || pos + n > b.size) throw PemException("private key is not PKCS#8 DER")
                var v = 0L
                repeat(n) { v = (v shl 8) or (b[pos++].toLong() and 0xFF) }
                if (v > Int.MAX_VALUE) throw PemException("private key is not PKCS#8 DER")
                v.toInt()
            }
            if (len > b.size - pos) throw PemException("private key is not PKCS#8 DER")
            return len
        }

        fun enter(tag: Int) { header(tag) }
        fun skip(tag: Int) { val n = header(tag); pos += n } // not `pos += header(tag)`: that reads pos first
        fun read(tag: Int): ByteArray { val n = header(tag); return b.copyOfRange(pos, pos + n).also { pos += n } }
    }
}
