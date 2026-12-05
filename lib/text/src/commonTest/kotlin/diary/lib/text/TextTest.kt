package diary.lib.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun utf8Validation() {
        assertTrue(Utf8.isValid("日記😀".encodeToByteArray()))
        assertFalse(Utf8.isValid(bytes(0xC0, 0xAF)))             // overlong
        assertFalse(Utf8.isValid(bytes(0xED, 0xA0, 0x80)))       // surrogate
        assertFalse(Utf8.isValid(bytes(0xF4, 0x90, 0x80, 0x80))) // > U+10FFFF
        assertFalse(Utf8.isValid(bytes(0xE3, 0x81)))             // truncated
    }

    @Test
    fun sequenceLength() {
        assertEquals(1, Utf8.sequenceLength(bytes(0x41), 0))
        assertEquals(3, Utf8.sequenceLength("日".encodeToByteArray(), 0))
        assertEquals(4, Utf8.sequenceLength("😀".encodeToByteArray(), 0))
        assertEquals(-1, Utf8.sequenceLength(bytes(0xC0, 0xAF), 0))
        assertEquals(-1, Utf8.sequenceLength(bytes(0xED, 0xA0, 0x80), 0))
        assertEquals(-1, Utf8.sequenceLength(bytes(0xE3, 0x81), 0))
        assertEquals(-1, Utf8.sequenceLength(bytes(0x80), 0))
    }

    @Test
    fun percentDecode() {
        assertEquals("日記 a+b", PercentEncoding.decode("%E6%97%A5%E8%A8%98%20a+b"))
        assertEquals("a b", PercentEncoding.decode("a+b", plusAsSpace = true))
        assertEquals("日", PercentEncoding.decode("日"))
        assertNull(PercentEncoding.decode("%E6%97"))  // not UTF-8
        assertNull(PercentEncoding.decode("%G0"))
        assertNull(PercentEncoding.decode("%4"))
        assertNull(PercentEncoding.decode("abc%"))
    }

    @Test
    fun percentEncode() {
        assertEquals("%E6%97%A5%20a-._~%2F", PercentEncoding.encodeComponent("日 a-._~/"))
        assertEquals("日 x", PercentEncoding.decode(PercentEncoding.encodeComponent("日 x")))
    }

    @Test
    fun ascii() {
        assertEquals("content-type", Ascii.toLower("Content-Type"))
        assertTrue(Ascii.equalsIgnoreCase("HOST", "host"))
        assertEquals(1234L, Ascii.parseNonNegativeLong("1234"))
        assertEquals(Long.MAX_VALUE, Ascii.parseNonNegativeLong("9223372036854775807"))
        assertNull(Ascii.parseNonNegativeLong("9223372036854775808"))
        assertNull(Ascii.parseNonNegativeLong("+1"))
        assertNull(Ascii.parseNonNegativeLong(""))
        assertNull(Ascii.parseNonNegativeLong("１"))  // full-width digit
    }
}
