package diary.lib.security

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.KDF
import javax.crypto.Mac
import javax.crypto.spec.HKDFParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64

/** Why a file of [Age] cannot be read. */
sealed class AgeException(message: String) : Exception(message) {
    /** Or the salt or the file key in the header was changed: the format cannot tell these apart. */
    class WrongPassphrase : AgeException("the passphrase does not open this file")
    class Damaged(message: String) : AgeException(message)
    /** A file of the format that this program does not read: for a key instead of a passphrase, or too costly. */
    class Unsupported(message: String) : AgeException(message)
}

/**
 * Files encrypted with a passphrase in the format of age (https://age-encryption.org/v1), so that the
 * `age` command opens them too. The ciphers are the JDK's; [Scrypt] is not.
 *
 * - Header: lines of text. One stanza, `-> scrypt <salt> <logN>`, holds the file key encrypted with a
 *   key made from the passphrase; `--- <MAC>` authenticates the header with the file key.
 * - Payload: 16 random bytes, then chunks of 64 KiB, each with ChaCha20-Poly1305 and a nonce made of its
 *   number and whether it is the last. Reordered, missing or changed chunks therefore do not open.
 */
object Age {
    /** scrypt's N is 2 to this: OWASP's recommendation, 128 MiB. */
    const val LOG_N = 17

    /** The most to read, 1 GiB: a damaged or hostile file must not take all memory. */
    const val MAX_LOG_N = 20

    private const val VERSION = "age-encryption.org/v1"
    val MAGIC: ByteArray = "$VERSION\n".encodeToByteArray()
    internal const val CHUNK = 64 * 1024
    internal const val TAG = 16
    private const val FILE_KEY = 16
    private const val SALT = 16
    internal const val NONCE = 16
    private const val MAC_BYTES = 32
    private const val MAX_HEADER = 64 * 1024
    private const val COLUMNS = 64
    private val b64 = Base64.Default.withPadding(Base64.PaddingOption.ABSENT)

    private fun hkdf(key: ByteArray, salt: ByteArray, info: String): ByteArray {
        val extract = HKDFParameterSpec.ofExtract().addIKM(key)
        if (salt.isNotEmpty()) extract.addSalt(salt)
        return KDF.getInstance("HKDF-SHA256").deriveData(extract.thenExpand(info.encodeToByteArray(), 32))
    }

    private fun wrapKey(passphrase: ByteArray, salt: ByteArray, logN: Int) =
        Scrypt.derive(passphrase, "$VERSION/scrypt".encodeToByteArray() + salt, logN, 8, 1, 32)

    private fun mac(fileKey: ByteArray, header: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(hkdf(fileKey, ByteArray(0), "header"), "HmacSHA256"))
        return mac.doFinal(header)
    }

    internal fun payloadKey(fileKey: ByteArray, nonce: ByteArray) = hkdf(fileKey, nonce, "payload")

    internal fun cipher(mode: Int, key: ByteArray, nonce: ByteArray): Cipher =
        Cipher.getInstance("ChaCha20-Poly1305").also { it.init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce)) }

    internal fun chunkNonce(index: Long, last: Boolean) = ByteArray(12) { i ->
        if (i == 11) (if (last) 1 else 0) else if (i < 3) 0 else (index ushr (8 * (10 - i))).toByte()
    }

    /** The header for a new file that opens with [passphrase]. */
    internal fun header(passphrase: ByteArray, fileKey: ByteArray, logN: Int): ByteArray {
        val salt = Secrets.bytes(SALT)
        // The key is new for each file, so the nonce can be zero.
        val body = cipher(Cipher.ENCRYPT_MODE, wrapKey(passphrase, salt, logN), ByteArray(12)).doFinal(fileKey)
        val start = "$VERSION\n-> scrypt ${b64.encode(salt)} $logN\n${b64.encode(body)}\n---"
        return "$start ${b64.encode(mac(fileKey, start.encodeToByteArray()))}\n".encodeToByteArray()
    }

    internal fun newFileKey() = Secrets.bytes(FILE_KEY)

    private class Stanza(val args: List<String>, val body: ByteArray)

    /** The header of a file: [size] bytes, of which [authenticated] are under [mac]. */
    internal class Header private constructor(private val stanzas: List<Stanza>, private val authenticated: ByteArray, private val mac: ByteArray, val size: Int) {
        /** The file key, for the holder of [passphrase]. */
        fun open(passphrase: ByteArray): ByteArray {
            val s = stanzas.firstOrNull { it.args[0] == "scrypt" } ?: throw AgeException.Unsupported("the file is encrypted for a key, not with a passphrase")
            // With other ways to open it, whoever holds one of those could have made the file.
            if (stanzas.size != 1) damaged("scrypt is not the only stanza")
            if (s.args.size != 3) damaged("bad scrypt stanza")
            val salt = decode(s.args[1])
            if (salt.size != SALT) damaged("bad scrypt salt")
            val logN = s.args[2].takeIf { a -> a.length in 1..2 && a.all { it in '0'..'9' } && a[0] != '0' }?.toInt() ?: damaged("bad scrypt work factor")
            if (logN > MAX_LOG_N) throw AgeException.Unsupported("the scrypt work factor $logN is too high")
            if (s.body.size != FILE_KEY + TAG) damaged("bad scrypt body")
            val key = try {
                cipher(Cipher.DECRYPT_MODE, wrapKey(passphrase, salt, logN), ByteArray(12)).doFinal(s.body)
            } catch (_: GeneralSecurityException) {
                throw AgeException.WrongPassphrase()
            }
            check(key)
            return key
        }

        fun check(fileKey: ByteArray) {
            if (!Secrets.equal(mac(fileKey, authenticated), mac)) damaged("the header was changed")
        }

        companion object {
            /** Reads the header at the start of [b]. */
            fun parse(b: ByteArray): Header {
                var at = 0
                fun line(): String {
                    val from = at
                    while (at < b.size && b[at] != '\n'.code.toByte()) if (b[at++] !in 0x20..0x7E) damaged("bad character in the header")
                    if (at == b.size) damaged("the header does not end")
                    return b.decodeToString(from, at++)
                }
                if (line() != VERSION) damaged("not a file of this version of age")
                val stanzas = ArrayList<Stanza>()
                while (true) {
                    val start = at
                    val l = line()
                    if (l.startsWith("--- ")) {
                        val mac = decode(l.substring(4))
                        if (stanzas.isEmpty() || mac.size != MAC_BYTES) damaged("bad end of the header")
                        return Header(stanzas, b.copyOf(start + 3), mac, at)
                    }
                    if (!l.startsWith("-> ")) damaged("bad line in the header")
                    val args = l.substring(3).split(' ')
                    if (args.any { it.isEmpty() }) damaged("bad stanza")
                    val body = StringBuilder()
                    // Full lines, then one that is not full (and may be empty).
                    do {
                        val part = line()
                        if (part.length > COLUMNS) damaged("a line in the header is too long")
                        body.append(part)
                    } while (part.length == COLUMNS)
                    stanzas += Stanza(args, decode(body.toString()))
                }
            }

            private fun decode(s: String): ByteArray = try {
                // It accepts only the one way to write each value, as the format asks: no padding, unused bits zero.
                b64.decode(s)
            } catch (_: IllegalArgumentException) {
                damaged("bad Base64 in the header")
            }

            private fun damaged(message: String): Nothing = throw AgeException.Damaged(message)
        }
    }

    internal const val HEADER_LIMIT = MAX_HEADER
}

/** Encrypts what is written to it with [passphrase], and hands it on to [out]. Without [finish] the file does not open. */
class AgeWriter(passphrase: ByteArray, private val out: (ByteArray, Int, Int) -> Unit, logN: Int = Age.LOG_N) {
    private val key: ByteArray
    private val chunk = ByteArray(Age.CHUNK)
    private var filled = 0
    private var index = 0L
    private var finished = false

    init {
        val fileKey = Age.newFileKey()
        val header = Age.header(passphrase, fileKey, logN)
        val nonce = Secrets.bytes(Age.NONCE)
        key = Age.payloadKey(fileKey, nonce)
        out(header, 0, header.size)
        out(nonce, 0, nonce.size)
    }

    fun write(b: ByteArray, off: Int = 0, len: Int = b.size - off) {
        check(!finished)
        var at = off
        while (at < off + len) {
            // A full chunk waits until more comes, as the last one is marked.
            if (filled == chunk.size) seal(last = false)
            val n = minOf(chunk.size - filled, off + len - at)
            b.copyInto(chunk, filled, at, at + n)
            filled += n
            at += n
        }
    }

    fun finish() {
        check(!finished)
        finished = true
        seal(last = true)
        chunk.fill(0)
    }

    private fun seal(last: Boolean) {
        val sealed = Age.cipher(Cipher.ENCRYPT_MODE, key, Age.chunkNonce(index++, last)).doFinal(chunk, 0, filled)
        out(sealed, 0, sealed.size)
        filled = 0
    }
}

/**
 * Reads the contents of an encrypted file of [size] bytes at any position. [readFully] fills a buffer
 * from a position of the file. Every byte given back has been authenticated; what is never read is not checked.
 */
class AgeReader private constructor(size: Long, private val readFully: (Long, ByteArray) -> Unit, fileKeyOf: (Age.Header) -> ByteArray) {
    constructor(size: Long, passphrase: ByteArray, readFully: (Long, ByteArray) -> Unit) : this(size, readFully, { it.open(passphrase) })

    private val key: ByteArray
    private val start: Long
    private val chunks: Long

    /** The bytes of the contents. */
    val size: Long

    private var openIndex = -1L
    private var open = ByteArray(0)

    init {
        val header = Age.Header.parse(ByteArray(minOf(size, Age.HEADER_LIMIT.toLong()).toInt()).also { readFully(0, it) })
        val fileKey = fileKeyOf(header)
        val sealed = size - header.size - Age.NONCE
        if (sealed < Age.TAG) throw AgeException.Damaged("the file is cut off")
        key = Age.payloadKey(fileKey, ByteArray(Age.NONCE).also { readFully(header.size.toLong(), it) })
        start = header.size.toLong() + Age.NONCE
        chunks = (sealed + SEALED - 1) / SEALED
        val last = sealed - (chunks - 1) * SEALED
        // Only empty contents have an empty last chunk.
        if (last < Age.TAG || (last == Age.TAG.toLong() && chunks > 1)) throw AgeException.Damaged("the file is cut off")
        this.size = sealed - chunks * Age.TAG
        // The last chunk shows whether the end of the file is there.
        chunk(chunks - 1)
    }

    fun read(position: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
        require(position >= 0 && len >= 0 && position <= size - len) { "read past the end" }
        var done = 0
        while (done < len) {
            val at = position + done
            val c = chunk(at / Age.CHUNK)
            val from = (at % Age.CHUNK).toInt()
            val n = minOf(c.size - from, len - done)
            c.copyInto(buf, off + done, from, from + n)
            done += n
        }
    }

    private fun chunk(index: Long): ByteArray {
        if (index == openIndex) return open
        val from = start + index * SEALED
        val sealed = ByteArray(if (index < chunks - 1) SEALED else (start + size + chunks * Age.TAG - from).toInt())
        readFully(from, sealed)
        open = try {
            Age.cipher(Cipher.DECRYPT_MODE, key, Age.chunkNonce(index, last = index == chunks - 1)).doFinal(sealed)
        } catch (_: GeneralSecurityException) {
            throw AgeException.Damaged("part ${index + 1} of $chunks was changed, or the file is cut off")
        }
        openIndex = index
        return open
    }

    companion object {
        private const val SEALED = Age.CHUNK + Age.TAG

        /** Whether a file that starts with [start] is one of these. */
        fun recognizes(start: ByteArray): Boolean = start.size >= Age.MAGIC.size && start.copyOf(Age.MAGIC.size).contentEquals(Age.MAGIC)

        /** With the file key itself, as the public test vectors give it. */
        internal fun withFileKey(file: ByteArray, fileKey: ByteArray) =
            AgeReader(file.size.toLong(), { at, b -> file.copyInto(b, 0, at.toInt(), at.toInt() + b.size) }, { h -> h.check(fileKey); fileKey })
    }
}
