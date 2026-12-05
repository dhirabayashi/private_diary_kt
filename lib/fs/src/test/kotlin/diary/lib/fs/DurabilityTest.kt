package diary.lib.fs

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlin.test.Test
import kotlin.test.assertEquals

class DurabilityTest {
    @Test
    fun writeSyncRenameSyncDirectory() {
        val dir = Files.createTempDirectory("durability")
        val tmp = dir.resolve("a.tmp")
        FileChannel.open(tmp, CREATE_NEW, WRITE).use { ch ->
            ch.write(ByteBuffer.wrap("hello".encodeToByteArray()))
            Durability.syncFile(ch)
        }
        val dst = dir.resolve("a")
        Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE)
        Durability.syncDirectory(dir)
        assertEquals("hello", Files.readAllBytes(dst).decodeToString())
    }
}
