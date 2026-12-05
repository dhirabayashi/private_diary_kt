package diary.lib.text

/** Strict UTF-8 handling (PLAN.md 0.2: validate with the stdlib's throwing decoder or our own code). */
object Utf8 {
    /** Decodes [bytes] in `[from, to)`; returns null if they are not well-formed UTF-8. */
    fun decodeOrNull(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): String? =
        try {
            bytes.decodeToString(from, to, throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }

    fun isValid(bytes: ByteArray, from: Int = 0, to: Int = bytes.size): Boolean = decodeOrNull(bytes, from, to) != null

    /**
     * Length in bytes of the well-formed UTF-8 sequence starting at [i], or -1 if the bytes there are not
     * a well-formed sequence (RFC 3629: no overlongs, no surrogates, nothing above U+10FFFF).
     */
    fun sequenceLength(b: ByteArray, i: Int, end: Int = b.size): Int {
        val b0 = b[i].toInt() and 0xFF
        fun cont(k: Int, lo: Int = 0x80, hi: Int = 0xBF): Boolean =
            i + k < end && (b[i + k].toInt() and 0xFF) in lo..hi
        return when (b0) {
            in 0x00..0x7F -> 1
            in 0xC2..0xDF -> if (cont(1)) 2 else -1
            0xE0 -> if (cont(1, 0xA0) && cont(2)) 3 else -1
            in 0xE1..0xEC, 0xEE, 0xEF -> if (cont(1) && cont(2)) 3 else -1
            0xED -> if (cont(1, 0x80, 0x9F) && cont(2)) 3 else -1
            0xF0 -> if (cont(1, 0x90) && cont(2) && cont(3)) 4 else -1
            in 0xF1..0xF3 -> if (cont(1) && cont(2) && cont(3)) 4 else -1
            0xF4 -> if (cont(1, 0x80, 0x8F) && cont(2) && cont(3)) 4 else -1
            else -> -1
        }
    }
}
