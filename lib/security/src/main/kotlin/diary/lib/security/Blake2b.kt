package diary.lib.security

/**
 * BLAKE2b (RFC 7693) without a key, for [Argon2id]: the JDK does not have it. This, [Argon2id] and
 * [Scrypt] are the only cryptographic functions the app implements itself (PLAN.md 2.4, "S3 の設計").
 */
internal class Blake2b(private val outBytes: Int) {
    init { require(outBytes in 1..64) }

    private val h = LongArray(8) { IV[it] }.also { it[0] = it[0] xor 0x01010000L xor outBytes.toLong() }
    private val block = ByteArray(BLOCK)
    private var filled = 0
    /** Bytes hashed so far; the counter's upper half stays 0. */
    private var count = 0L
    private val m = LongArray(16)
    private val v = LongArray(16)

    fun update(b: ByteArray): Blake2b {
        var at = 0
        while (at < b.size) {
            // A full block waits until more comes: the last one is compressed differently.
            if (filled == BLOCK) { count += BLOCK; compress(last = false); filled = 0 }
            val n = minOf(BLOCK - filled, b.size - at)
            b.copyInto(block, filled, at, at + n)
            filled += n
            at += n
        }
        return this
    }

    fun update(le32: Int): Blake2b = update(ByteArray(4) { (le32 ushr (8 * it)).toByte() })

    fun digest(): ByteArray {
        count += filled
        block.fill(0, filled)
        compress(last = true)
        return ByteArray(outBytes) { (h[it / 8] ushr (8 * (it % 8))).toByte() }
    }

    private fun compress(last: Boolean) {
        for (i in 0 until 16) m[i] = le64(block, 8 * i)
        h.copyInto(v)
        IV.copyInto(v, 8)
        v[12] = v[12] xor count
        if (last) v[14] = v[14].inv()
        for (round in 0 until 12) {
            val s = SIGMA[round % 10]
            mix(0, 4, 8, 12, m[s[0]], m[s[1]])
            mix(1, 5, 9, 13, m[s[2]], m[s[3]])
            mix(2, 6, 10, 14, m[s[4]], m[s[5]])
            mix(3, 7, 11, 15, m[s[6]], m[s[7]])
            mix(0, 5, 10, 15, m[s[8]], m[s[9]])
            mix(1, 6, 11, 12, m[s[10]], m[s[11]])
            mix(2, 7, 8, 13, m[s[12]], m[s[13]])
            mix(3, 4, 9, 14, m[s[14]], m[s[15]])
        }
        for (i in 0 until 8) h[i] = h[i] xor v[i] xor v[i + 8]
    }

    private fun mix(a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        v[a] = v[a] + v[b] + x
        v[d] = (v[d] xor v[a]).rotateRight(32)
        v[c] = v[c] + v[d]
        v[b] = (v[b] xor v[c]).rotateRight(24)
        v[a] = v[a] + v[b] + y
        v[d] = (v[d] xor v[a]).rotateRight(16)
        v[c] = v[c] + v[d]
        v[b] = (v[b] xor v[c]).rotateRight(63)
    }

    companion object {
        private const val BLOCK = 128

        fun le64(b: ByteArray, at: Int): Long {
            var x = 0L
            for (k in 7 downTo 0) x = (x shl 8) or (b[at + k].toLong() and 0xFF)
            return x
        }

        /** The same as SHA-512's. */
        private val IV = ulongArrayOf(
            0x6a09e667f3bcc908u, 0xbb67ae8584caa73bu, 0x3c6ef372fe94f82bu, 0xa54ff53a5f1d36f1u,
            0x510e527fade682d1u, 0x9b05688c2b3e6c1fu, 0x1f83d9abfb41bd6bu, 0x5be0cd19137e2179u,
        ).toLongArray()

        private val SIGMA = arrayOf(
            intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
            intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
            intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
            intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
            intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
            intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
            intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
            intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
            intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
            intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
        )
    }
}
