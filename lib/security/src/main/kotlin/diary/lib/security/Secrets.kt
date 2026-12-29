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
 * Password hashes with Argon2id (PLAN.md 2.4, "S3 の設計"), stored in the usual form
 * `$argon2id$v=19$m=<KiB>,t=<passes>,p=<lanes>$<salt>$<hash>` (Base64 without padding), so the cost can
 * be changed later and old hashes still verify ([needsRehash]). So do those with PBKDF2-HMAC-SHA256 of
 * earlier versions, `pbkdf2-sha256$<iterations>$<salt>$<hash>`.
 */
object PasswordHash {
    /** What one hash costs: memory, and how often it is gone through. */
    data class Cost(val memoryKiB: Int, val passes: Int, val lanes: Int)

    /** The second recommended option of RFC 9106 (4): 64 MiB, three passes. */
    val DEFAULT = Cost(memoryKiB = 64 * 1024, passes = 3, lanes = 4)

    private const val SALT_BYTES = 16
    private const val HASH_BYTES = 32

    /** The most a stored hash may ask for: a damaged one must not take all memory. */
    private const val MAX_MEMORY_KIB = 1024 * 1024
    private val b64 = Base64.Default.withPadding(Base64.PaddingOption.ABSENT)

    fun hash(password: CharArray, cost: Cost = DEFAULT): String {
        val salt = Secrets.bytes(SALT_BYTES)
        return "\$argon2id\$v=19\$m=${cost.memoryKiB},t=${cost.passes},p=${cost.lanes}\$${b64.encode(salt)}\$${b64.encode(Argon2(cost, salt).derive(password))}"
    }

    /** Whether [password] matches [encoded]; false for a malformed hash. The comparison takes constant time. */
    fun verify(password: CharArray, encoded: String): Boolean {
        val (way, hash) = parse(encoded) ?: return false
        return Secrets.equal(way.derive(password), hash)
    }

    fun needsRehash(encoded: String, cost: Cost = DEFAULT): Boolean = (parse(encoded)?.first as? Argon2)?.cost != cost

    fun isWellFormed(encoded: String): Boolean = parse(encoded) != null

    private sealed interface Way { fun derive(password: CharArray): ByteArray }

    private class Argon2(val cost: Cost, val salt: ByteArray) : Way {
        override fun derive(password: CharArray): ByteArray {
            val bytes = String(password).encodeToByteArray()
            try {
                return Argon2id.derive(bytes, salt, cost.memoryKiB, cost.passes, cost.lanes, HASH_BYTES)
            } finally {
                bytes.fill(0)
            }
        }
    }

    private class Pbkdf2(val iterations: Int, val salt: ByteArray) : Way {
        override fun derive(password: CharArray): ByteArray {
            val spec = PBEKeySpec(password, salt, iterations, 8 * HASH_BYTES)
            try {
                return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
            }
        }
    }

    /** How to compute the hash of a password to compare with [encoded], and the hash in it. */
    private fun parse(encoded: String): Pair<Way, ByteArray>? {
        val parts = encoded.split('$')
        return try {
            when {
                parts.size == 4 && parts[0] == "pbkdf2-sha256" -> {
                    val iterations = parts[1].toIntOrNull()?.takeIf { it in 1..100_000_000 } ?: return null
                    Pbkdf2(iterations, b64.decode(parts[2]).also { if (it.isEmpty()) return null }) to b64.decode(parts[3])
                }
                parts.size == 6 && parts[0] == "" && parts[1] == "argon2id" && parts[2] == "v=19" -> {
                    val cost = cost(parts[3]) ?: return null
                    Argon2(cost, b64.decode(parts[4]).also { if (it.size < 8) return null }) to b64.decode(parts[5])
                }
                else -> null
            }?.takeIf { it.second.size == HASH_BYTES }
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun cost(s: String): Cost? {
        val values = s.split(',').zip(listOf("m=", "t=", "p=")) { v, name -> if (v.startsWith(name)) v.substring(name.length).toIntOrNull() else null }
        val (m, t, p) = if (values.size == 3 && s.count { it == ',' } == 2) values else return null
        if (m == null || t == null || p == null || m !in 8..MAX_MEMORY_KIB || t !in 1..100 || p !in 1..m / 8) return null
        return Cost(m, t, p)
    }
}
