package diary.lib.zip

import kotlin.test.Test
import kotlin.test.assertEquals

class Crc32Test {
    @Test
    fun knownVectors() {
        assertEquals(0L, Crc32.of(ByteArray(0)))
        // The standard check value of CRC-32/ISO-HDLC.
        assertEquals(0xCBF43926L, Crc32.of("123456789".encodeToByteArray()))
        assertEquals(0x414FA339L, Crc32.of("The quick brown fox jumps over the lazy dog".encodeToByteArray()))
        assertEquals(0xE8B7BE43L, Crc32.of("a".encodeToByteArray()))
    }

    @Test
    fun incrementalEqualsOneShot() {
        val data = ByteArray(1000) { (it * 31 + 7).toByte() }
        val c = Crc32()
        c.update(data, 0, 300)
        c.update(data, 300, 700)
        assertEquals(Crc32.of(data), c.value)
        c.reset()
        assertEquals(0L, c.value)
    }
}
