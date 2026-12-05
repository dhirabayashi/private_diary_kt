package diary.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class DomainTest {
    @Test
    fun entryDateFollowsGoTimeParse() {
        val today = "2024-03-15"
        for (ok in listOf("2024-03-15", "2024-01-01", "0000-01-01", "0000-02-29", "2024-02-29", "1999-12-31")) {
            assertEquals(EntryDate.Check.OK, EntryDate.check(ok, today), ok)
        }
        for (future in listOf("2024-03-16", "2099-12-31", "9999-12-31")) {
            assertEquals(EntryDate.Check.FUTURE, EntryDate.check(future, today), future)
        }
        for (bad in listOf("2024/03/15", "20240315", "", "2024-02-30", "2023-02-29", "1900-02-29", "2024-13-01", "2024-00-10",
            "2024-01-00", "2024-1-01", " 2024-01-01", "2024-01-01 ", "2024-01-01T00:00:00", "１２３４-01-01", "-024-01-01", "+024-01-01", "2024-01-32", "2024-03")) {
            assertEquals(EntryDate.Check.INVALID, EntryDate.check(bad, today), bad)
        }
    }

    @Test
    fun trimSpaceUsesGoDefinition() {
        assertEquals("本文", GoText.trimSpace("  本文  "))
        assertEquals("全角", GoText.trimSpace("　 \u0085全角 　\t\n\u000b\u000c\r"))
        // U+200B is not white space in Go (nor U+FEFF).
        assertEquals("​x​", GoText.trimSpace("​x​"))
        assertEquals("﻿x", GoText.trimSpace("﻿x "))
        assertEquals("", GoText.trimSpace("       "))
        assertEquals("😀", GoText.trimSpace(" 😀 "))
    }

    @Test
    fun previewCountsCodePoints() {
        assertEquals("短い本文", Preview.of("短い本文"))
        assertEquals("本文", Preview.of("  本文  "))
        assertEquals("あ".repeat(100), Preview.of("あ".repeat(100)))
        assertEquals("あ".repeat(100) + "...", Preview.of("あ".repeat(101)))
        assertEquals("", Preview.of(""))
        // An emoji is one code point (two UTF-16 units).
        val s = "あ".repeat(99) + "😀" + "い"
        assertEquals("あ".repeat(99) + "😀" + "...", Preview.of(s))
        assertEquals("😀".repeat(100), Preview.of("😀".repeat(100)))
    }
}
