package diary.lib.zip

/**
 * CRC-32 as used by ZIP, gzip and PNG (polynomial 0xEDB88320, reflected; PLAN.md 0.2 forbids
 * java.util.zip). The DB's WAL and snapshot files use it too.
 */
class Crc32 {
    private var crc = 0.inv()

    fun update(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Crc32 {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "range out of bounds" }
        var c = crc
        for (i in offset until offset + length) {
            c = TABLE[(c xor bytes[i].toInt()) and 0xFF] xor (c ushr 8)
        }
        crc = c
        return this
    }

    /** The checksum of everything passed to [update] so far, as an unsigned 32-bit value. */
    val value: Long get() = crc.inv().toLong() and 0xFFFFFFFFL

    fun reset() {
        crc = 0.inv()
    }

    companion object {
        private val TABLE = IntArray(256) { n ->
            var c = n
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xEDB88320.toInt() else c ushr 1 }
            c
        }

        fun of(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): Long =
            Crc32().update(bytes, offset, length).value
    }
}
