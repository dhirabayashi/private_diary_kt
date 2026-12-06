package diary.server.transfer

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Temporary files for uploads and exports (PLAN.md 2.6): in `tmp/` next to the DB file — never under
 * `DIARY_IMAGE_DIR`, which is served — readable by the owner only, and emptied on every start.
 */
class TempFiles(val dir: Path) {
    private val random = SecureRandom()

    init {
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        }
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        // Left over from a crash or an interrupted request.
        Files.newDirectoryStream(dir).use { s -> for (p in s) Files.deleteIfExists(p) }
    }

    /** A new empty file, owner read/write only. Delete it when done. */
    fun create(prefix: String, suffix: String): Path {
        val name = prefix + random.nextLong().toULong().toString(16) + suffix
        return Files.createFile(dir.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }

    fun usableSpace(): Long = Files.getFileStore(dir).usableSpace

    companion object {
        /** `tmp/` in the directory of the DB file. */
        fun besideDatabase(dbPath: String): TempFiles =
            TempFiles((Path.of(dbPath).toAbsolutePath().parent ?: Path.of(".").toAbsolutePath()).resolve("tmp"))
    }
}
