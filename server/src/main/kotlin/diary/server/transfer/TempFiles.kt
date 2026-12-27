package diary.server.transfer

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

/**
 * Temporary files for uploads and exports (PLAN.md 2.6): in `tmp/` next to the DB file — never under
 * `DIARY_IMAGE_DIR`, which is served — readable by the owner only. What a crash left behind is
 * removed on the next start; files this class did not name are left alone, since the folder of
 * `DIARY_DB_PATH` may have a `tmp/` of the user's own.
 */
class TempFiles(val dir: Path) {
    private val random = SecureRandom()

    init {
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        }
        // An existing folder too, even the user's own, as the image folder is: where others may write, they
        // could swap a file between its upload and its import.
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        // Left over from a crash or an interrupted request.
        Files.newDirectoryStream(dir) { OURS.matches(it.fileName.toString()) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
            .use { s -> for (p in s) Files.deleteIfExists(p) }
    }

    /** A new empty file, owner read/write only. Delete it when done. */
    fun create(prefix: String, suffix: String): Path {
        val name = prefix + random.nextLong().toULong().toString(16).padStart(16, '0') + suffix
        return Files.createFile(dir.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
    }

    fun usableSpace(): Long = Files.getFileStore(dir).usableSpace

    companion object {
        /** The names [create] gives to uploads and exports: always 16 digits, so `export-20240101.zip` is not one. */
        private val OURS = Regex("(upload|export)-[0-9a-f]{16}\\.zip")

        /** `tmp/` in the directory of the DB file. */
        fun besideDatabase(dbPath: String): TempFiles =
            TempFiles((Path.of(dbPath).toAbsolutePath().parent ?: Path.of(".").toAbsolutePath()).resolve("tmp"))
    }
}
