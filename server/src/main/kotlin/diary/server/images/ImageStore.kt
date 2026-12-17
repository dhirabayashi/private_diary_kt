package diary.server.images

import diary.lib.fs.Durability
import diary.lib.fs.OwnerOnly
import diary.lib.image.ImageFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/**
 * The image files in `DIARY_IMAGE_DIR` (PLAN.md S0: no user input in paths). Files are named
 * `<random UUID>.<extension>`; only names of that form are ever opened. Writes are durable: a
 * temporary file is fsynced, renamed into place, and the directory fsynced.
 */
class ImageStore(private val dir: Path) {
    private val random = SecureRandom()

    /** The directory, only its owner may enter (the diary's photos); an older looser one is tightened. */
    private fun ensureDir() {
        if (!Files.isDirectory(dir)) {
            val parent = dir.toAbsolutePath().parent
            Files.createDirectories(parent)
            try {
                Files.createDirectory(dir, *OwnerOnly.directoryIn(parent))
                Durability.syncDirectory(parent)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Another save made it at the same moment; a file in its place is still an error.
                if (!Files.isDirectory(dir)) throw java.nio.file.NotDirectoryException(dir.toString())
            }
        }
        OwnerOnly.tighten(dir)
    }

    /** A version 4 UUID from [SecureRandom] (the JDK's crypto primitives are allowed, PLAN.md 5.1). */
    private fun uuid(): String {
        val b = ByteArray(16)
        random.nextBytes(b)
        b[6] = ((b[6].toInt() and 0x0F) or 0x40).toByte()
        b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = b.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    /** Stores [bytes]; returns the new file name (`uuid` + [extension], which includes the dot). */
    fun save(bytes: ByteArray, extension: String): String {
        ensureDir()
        val name = uuid() + extension
        val tmp = dir.resolve(".$name.tmp")
        try {
            FileChannel.open(tmp, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), *OwnerOnly.fileIn(dir)).use { ch ->
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) ch.write(buf)
                Durability.syncFile(ch)
            }
            Files.move(tmp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE)
            Durability.syncDirectory(dir)
        } catch (e: IOException) {
            Files.deleteIfExists(tmp)
            throw e
        }
        return name
    }

    /**
     * Puts back an image from a backup under the [name] it had ([isStoredName]). [write] fills the
     * file; nothing is left under [name] when it fails. An existing file of that name is replaced (the
     * caller has checked that it is the same image).
     */
    fun restore(name: String, write: (FileChannel) -> Unit) {
        require(isStoredName(name)) { "not a stored image name" }
        ensureDir()
        val tmp = dir.resolve(".$name.tmp")
        try {
            Files.deleteIfExists(tmp) // from an interrupted restore
            FileChannel.open(tmp, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), *OwnerOnly.fileIn(dir)).use { ch ->
                write(ch)
                Durability.syncFile(ch)
            }
            Files.move(tmp, dir.resolve(name), StandardCopyOption.ATOMIC_MOVE)
            Durability.syncDirectory(dir)
        } catch (e: Throwable) {
            Files.deleteIfExists(tmp)
            throw e
        }
    }

    /** Removes a stored file; a missing one is not an error (as the original's storage). */
    fun delete(name: String) {
        val p = pathOf(name) ?: return
        try {
            Files.deleteIfExists(p)
        } catch (_: NoSuchFileException) {
        }
    }

    /** Free bytes on the image directory's file system (its parent while it does not exist yet). */
    fun usableSpace(): Long {
        var d: Path? = dir.toAbsolutePath()
        while (d != null && !Files.exists(d)) d = d.parent
        return if (d == null) Long.MAX_VALUE else Files.getFileStore(d).usableSpace
    }

    /** The file of a name this store could have made, or null for any other name. */
    fun pathOf(name: String): Path? = if (isStoredName(name)) dir.resolve(name) else null

    companion object {
        /** `8-4-4-4-12` lower-case hex, a dot, and a known image extension. */
        fun isStoredName(name: String): Boolean {
            val dot = name.lastIndexOf('.')
            if (dot != 36) return false
            val id = name.substring(0, 36)
            val ok = id.withIndex().all { (i, c) -> if (i == 8 || i == 13 || i == 18 || i == 23) c == '-' else c in '0'..'9' || c in 'a'..'f' }
            return ok && ImageFormat.byExtension(name.substring(37)) != null && name.substring(37) == name.substring(37).lowercase()
        }

        fun contentTypeOf(name: String): String = ImageFormat.byExtension(name.substringAfterLast('.'))!!.contentType
    }
}
