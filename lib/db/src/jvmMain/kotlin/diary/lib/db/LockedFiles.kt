package diary.lib.db

import diary.lib.db.storage.Codec
import diary.lib.fs.Durability
import diary.lib.fs.OwnerOnly
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal fun writeFully(ch: FileChannel, bytes: ByteArray, at: Long) {
    val buf = ByteBuffer.wrap(bytes)
    var pos = at
    while (buf.hasRemaining()) pos += ch.write(buf, pos)
}

/**
 * The files of one DB, held by this process alone: `<path>`, `<path>-wal` (open, and locked for as long
 * as the DB is; see [Database.Companion.open]) and `<path>-tmp`. Shared by storage v1 and v2.
 */
internal class LockedFiles private constructor(
    val path: Path,
    val wal: FileChannel,
    private val lock: FileLock,
    /** This DB's entry in the set of DBs open in the process. */
    private val id: Path,
    /** Whether `<path>` and the WAL were there before. */
    val existing: Boolean,
    val walExisted: Boolean,
) {
    val walPath: Path = walPathOf(path)
    val tmpPath: Path = tmpPathOf(path)

    /** Puts [bytes] in place of `<path>`: temp file, fsync, rename, fsync the directory. */
    fun replaceDb(bytes: ByteArray) {
        val dir = path.parent
        FileChannel.open(tmpPath, setOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), *OwnerOnly.fileIn(dir)).use { ch ->
            writeFully(ch, bytes, 0)
            Durability.syncFile(ch)
        }
        Files.move(tmpPath, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Durability.syncDirectory(dir)
    }

    fun release() {
        try {
            try {
                if (lock.isValid) lock.release()
            } finally {
                wal.close()
            }
        } finally {
            synchronized(openInProcess) { openInProcess.remove(id) }
        }
    }

    companion object {
        /** The DBs open in this process, by the real path of their directory plus file name. */
        private val openInProcess = HashSet<Path>()

        private fun identity(path: Path): Path = try {
            path.parent.toRealPath().resolve(path.fileName)
        } catch (e: IOException) {
            throw DbIoException("cannot resolve ${path.parent}: ${e.message}", e)
        }

        private fun walPathOf(path: Path): Path = path.resolveSibling(path.fileName.toString() + "-wal")
        private fun tmpPathOf(path: Path): Path = path.resolveSibling(path.fileName.toString() + "-tmp")

        fun open(path: Path): LockedFiles {
            val dir = path.parent
            if (dir == null || !Files.isDirectory(dir)) throw DbIoException("directory does not exist: $dir")
            if (Files.isDirectory(path)) throw DbIoException("$path is a directory")
            // Refuse an SQLite file before creating or locking anything next to it (PLAN.md 6.1).
            val existing = Files.exists(path)
            if (existing) checkNotSqlite(path)

            val id = identity(path)
            synchronized(openInProcess) {
                if (!openInProcess.add(id)) throw DbLockedException("the database is already open in this process: $path")
            }
            try {
                return openLocked(path, existing, id)
            } catch (e: Throwable) {
                synchronized(openInProcess) { openInProcess.remove(id) }
                throw e
            }
        }

        private fun openLocked(path: Path, existing: Boolean, id: Path): LockedFiles {
            val walPath = walPathOf(path)
            val walExisted = Files.exists(walPath)
            val wal = try {
                // Owner-only (the DB holds the diary and the login secrets); an older looser file is tightened.
                FileChannel.open(walPath, setOf(StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE), *OwnerOnly.fileIn(walPath.parent))
                    .also { OwnerOnly.tighten(walPath); if (Files.exists(path)) OwnerOnly.tighten(path) }
            } catch (e: IOException) {
                throw DbIoException("cannot open $walPath: ${e.message}", e)
            }
            val lock = try {
                wal.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } catch (e: IOException) {
                wal.close()
                throw DbIoException("cannot lock $walPath: ${e.message}", e)
            }
            if (lock == null) {
                wal.close()
                throw DbLockedException("the database is in use by another process (or already open in this one): $path")
            }
            return LockedFiles(path, wal, lock, id, existing, walExisted)
        }

        private fun checkNotSqlite(path: Path) {
            val head = ByteArray(Codec.SQLITE_MAGIC.size)
            val n = try {
                Files.newInputStream(path).use { it.readNBytes(head, 0, head.size) }
            } catch (e: IOException) {
                throw DbIoException("cannot read $path: ${e.message}", e)
            }
            if (n == head.size && head.contentEquals(Codec.SQLITE_MAGIC)) {
                throw SqliteFileException(
                    "$path is an SQLite database (probably from the original Go version); it is not opened. " +
                        "Move it away or choose another path, and bring the data over with the ZIP export and import.",
                )
            }
        }
    }
}
