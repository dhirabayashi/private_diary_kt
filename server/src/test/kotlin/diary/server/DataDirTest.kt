package diary.server

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DataDirTest {
    private val home = createTempDirectory("home")
    private val realHome = System.getProperty("user.home")

    init { System.setProperty("user.home", home.toString()) }

    @AfterTest
    fun restore() { System.setProperty("user.home", realHome) }

    @Test
    fun theDefaultFolderIsMadeForOnlyItsOwner() {
        assertEquals(home.resolve(".private_diary_kt/diary.db").toString(), DataDir.DB)
        assertEquals(home.resolve(".private_diary_kt/images").toString(), DataDir.IMAGES)
        DataDir.prepare(DataDir.DB)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(home.resolve(".private_diary_kt"))))
        DataDir.prepare(DataDir.DB) // already there: nothing happens
    }

    @Test
    fun aChosenFolderIsNotMade() {
        DataDir.prepare(home.resolve("typo/diary.db").toString())
        assertFalse(Files.exists(home.resolve("typo")))
        assertFalse(Files.exists(home.resolve(".private_diary_kt")))
    }

    @Test
    fun theServerCommandsUseIt() {
        val out = java.io.ByteArrayOutputStream()
        val code = SqlShell("SELECT 1;\n".byteInputStream(), out, out, interactive = false).run(emptyList(), emptyMap())
        assertEquals(0, code, out.toString())
        assertTrue(Files.exists(home.resolve(".private_diary_kt/diary.db")))
    }
}
