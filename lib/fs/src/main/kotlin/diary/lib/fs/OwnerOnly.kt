package diary.lib.fs

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions

/**
 * Files only their owner may read and write (0600) and directories only their owner may enter
 * (0700): the DB holds the diary, the password's hash and the TOTP secret, and the images are the
 * diary's photos, so other users of the same machine must not read them. Where the file system has
 * no POSIX permissions, nothing is done.
 */
object OwnerOnly {
    val FILE: FileAttribute<Set<PosixFilePermission>> = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
    val DIRECTORY: FileAttribute<Set<PosixFilePermission>> = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))

    private val ALLOWED = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)

    /** Takes away any group and other permissions of an existing [path] (never adds any). */
    fun tighten(path: Path) {
        try {
            val perms = Files.getPosixFilePermissions(path)
            if (perms.any { it !in ALLOWED }) Files.setPosixFilePermissions(path, perms.filter { it in ALLOWED }.toSet())
        } catch (_: UnsupportedOperationException) {
        }
    }

    /** Whether the file system of [dir] has POSIX permissions (so [FILE] and [DIRECTORY] may be passed). */
    fun supported(dir: Path): Boolean =
        Files.getFileStore(dir).supportsFileAttributeView(java.nio.file.attribute.PosixFileAttributeView::class.java)

    /** The attributes for a new file in [dir]: [FILE], or none where there are no POSIX permissions. */
    fun fileIn(dir: Path): Array<FileAttribute<*>> = if (supported(dir)) arrayOf(FILE) else emptyArray()

    /** The attributes for a new directory under [parent]. */
    fun directoryIn(parent: Path): Array<FileAttribute<*>> = if (supported(parent)) arrayOf(DIRECTORY) else emptyArray()
}
