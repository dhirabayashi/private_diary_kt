package diary.lib.security

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.io.encoding.Base64

/** Random tokens, digests and comparisons that do not leak timing (PLAN.md 2.4: the JDK's primitives). */
object Secrets {
    private val random = SecureRandom()
    private val urlSafe = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    fun bytes(n: Int): ByteArray = ByteArray(n).also { random.nextBytes(it) }

    /** [n] random bytes as unpadded Base64url (a cookie- and header-safe token). */
    fun token(n: Int = 32): String = urlSafe.encode(bytes(n))

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(text: String): String = sha256(text.encodeToByteArray()).toHexString()

    /** Constant-time for equal lengths (`MessageDigest.isEqual`). */
    fun equal(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun equal(a: String, b: String): Boolean = equal(a.encodeToByteArray(), b.encodeToByteArray())
}

/**
 * Password hashes with PBKDF2-HMAC-SHA256 (PLAN.md S1), stored as
 * `pbkdf2-sha256$<iterations>$<salt>$<hash>` (Base64 without padding), so the work factor can be
 * raised later and old hashes still verify ([needsRehash]).
 */
object PasswordHash {
    /** OWASP's recommendation for PBKDF2-HMAC-SHA256 (Password Storage Cheat Sheet). */
    const val ITERATIONS = 600_000
    private const val PREFIX = "pbkdf2-sha256"
    private const val SALT_BYTES = 16
    private const val HASH_BITS = 256
    private val b64 = Base64.Default.withPadding(Base64.PaddingOption.ABSENT)

    fun hash(password: CharArray, iterations: Int = ITERATIONS): String {
        val salt = Secrets.bytes(SALT_BYTES)
        return listOf(PREFIX, iterations.toString(), b64.encode(salt), b64.encode(derive(password, salt, iterations))).joinToString("$")
    }

    /** Whether [password] matches [encoded]; false for a malformed hash. The comparison takes constant time. */
    fun verify(password: CharArray, encoded: String): Boolean {
        val p = parse(encoded) ?: return false
        return Secrets.equal(derive(password, p.salt, p.iterations), p.hash)
    }

    fun needsRehash(encoded: String, iterations: Int = ITERATIONS): Boolean = parse(encoded)?.let { it.iterations < iterations } ?: true

    fun isWellFormed(encoded: String): Boolean = parse(encoded) != null

    private class Parsed(val iterations: Int, val salt: ByteArray, val hash: ByteArray)

    private fun parse(encoded: String): Parsed? {
        val parts = encoded.split('$')
        if (parts.size != 4 || parts[0] != PREFIX) return null
        val iterations = parts[1].toIntOrNull()?.takeIf { it in 1..100_000_000 } ?: return null
        return try {
            Parsed(iterations, b64.decode(parts[2]), b64.decode(parts[3])).takeIf { it.salt.isNotEmpty() && it.hash.size == HASH_BITS / 8 }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun derive(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, HASH_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
