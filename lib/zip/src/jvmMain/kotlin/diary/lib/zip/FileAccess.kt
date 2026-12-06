package diary.lib.zip

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** A file as [RandomAccess] for [ZipReader] (the import reads the spooled upload this way). */
class FileAccess(path: Path) : RandomAccess, AutoCloseable {
    private val channel = FileChannel.open(path, StandardOpenOption.READ)
    override val size: Long = channel.size()

    override fun readFully(position: Long, buf: ByteArray, off: Int, len: Int) {
        if (position < 0 || position + len > size) throw ZipException("read past the end of the archive")
        val bb = ByteBuffer.wrap(buf, off, len)
        var p = position
        while (bb.hasRemaining()) {
            val n = channel.read(bb, p)
            if (n < 0) throw ZipException("archive ended early")
            p += n
        }
    }

    override fun close() = channel.close()
}
