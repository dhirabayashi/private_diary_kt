package diary.lib.db

import diary.lib.db.storage.Codec
import diary.lib.db.storage.Op
import diary.lib.db.storage.Persistence
import diary.lib.db.storage.Store
import diary.lib.db.storage.StoreState
import diary.lib.fs.Durability
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path

/**
 * Opens (or creates) a DB in the files of storage v1, as versions of the app before the migration did:
 *
 * - `<path>`: the snapshot, a full image of the DB as of some commit.
 * - `<path>-wal`: the commits since the snapshot, appended and fsynced one by one.
 */
internal fun Database.Companion.openV1(path: Path, options: DatabaseOptions = DatabaseOptions()): Database {
    val persistence = FilePersistence.open(path.toAbsolutePath(), options.checkpointWalBytes)
    return try {
        Database(Store(persistence.loadedState, persistence), options)
    } catch (e: Throwable) {
        persistence.release()
        throw e
    }
}

internal class FilePersistence private constructor(
    private val files: LockedFiles,
    private val checkpointBytes: Long,
) : Persistence {
    lateinit var loadedState: StoreState
        private set

    private val path: Path = files.path
    private val wal: FileChannel = files.wal
    private val walPath: Path = files.walPath
    private val tmpPath: Path = files.tmpPath
    private val dir: Path = path.parent

    /** Set when a failed write could not be undone: the files may not match memory, so stop writing. */
    private var broken: Throwable? = null

    companion object {
        private val HEADER_SIZE = Codec.WAL_MAGIC.size.toLong()

        fun open(path: Path, checkpointBytes: Long): FilePersistence {
            val files = LockedFiles.open(path)
            try {
                return FilePersistence(files, checkpointBytes).also { it.load(files.existing, files.walExisted) }
            } catch (e: Throwable) {
                files.release()
                throw e
            }
        }
    }

    private fun load(existing: Boolean, walExisted: Boolean) {
        Files.deleteIfExists(tmpPath)
        val state = if (existing) {
            readV1(files)
        } else {
            StoreState.initial().also { writeSnapshot(it) }
        }
        val valid = if (walExisted) Codec.scanWal(readAll(wal), HEADER_SIZE.toInt()).validEnd.toLong() else 0
        if (valid <= HEADER_SIZE) resetWal() else wal.truncate(valid)
        loadedState = state
    }

    private fun readAll(ch: FileChannel): ByteArray {
        val size = ch.size()
        if (size > Int.MAX_VALUE) throw DbIoException("WAL too large")
        val buf = ByteBuffer.allocate(size.toInt())
        var pos = 0L
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) break
            pos += n
        }
        return buf.array()
    }

    /** Writes [state] as the new snapshot: temp file, fsync, rename, fsync the directory. */
    private fun writeSnapshot(state: StoreState) {
        val bytes = Codec.encodeSnapshot(state)
        files.replace(files.path, bytes)
    }

    /** Empties the WAL down to its header. The directory is fsynced too, for a newly created WAL. */
    private fun resetWal() {
        wal.truncate(0)
        writeFully(wal, Codec.WAL_MAGIC, 0)
        Durability.syncFile(wal)
        Durability.syncDirectory(dir)
    }

    override fun commit(seq: Long, ops: List<Op>, newState: StoreState) {
        broken?.let { throw DbClosedException("an earlier write failed; reopen the database (${it.message})") }
        val record = Codec.encodeWalRecord(seq, ops)
        var end: Long
        try {
            end = wal.size()
            if (end < HEADER_SIZE) {
                // An earlier checkpoint emptied the WAL but failed before writing its header.
                wal.truncate(0)
                writeFully(wal, Codec.WAL_MAGIC, 0)
                end = HEADER_SIZE
            }
            writeFully(wal, record, end)
            Durability.syncFile(wal)
        } catch (e: IOException) {
            undoAppend(e)
            throw DbIoException("commit failed: ${e.message}", e)
        }
        if (end + record.size >= checkpointBytes) checkpoint(newState)
    }

    private fun undoAppend(cause: IOException) {
        try {
            // Cut the WAL back to the last good commit so that this one cannot be replayed later.
            val scan = Codec.scanWal(readAll(wal), HEADER_SIZE.toInt())
            wal.truncate(scan.validEnd.toLong())
            Durability.syncFile(wal)
        } catch (e: Throwable) {
            cause.addSuppressed(e)
            broken = cause
        }
    }

    /**
     * Folds the WAL into a new snapshot. A failure here does not undo the commit, which is already
     * durable in the WAL: the WAL just keeps growing and the next commit tries again.
     */
    private fun checkpoint(state: StoreState) {
        try {
            writeSnapshot(state)
            resetWal()
        } catch (_: IOException) {
            try {
                Files.deleteIfExists(tmpPath)
            } catch (_: IOException) {
                // Removed on the next open.
            }
        }
    }

    override fun close(finalState: StoreState?) {
        try {
            if (finalState != null && broken == null && wal.size() > HEADER_SIZE) checkpoint(finalState)
        } finally {
            release()
        }
    }

    /** Releases the lock and the files without writing anything (also when opening fails). */
    fun release() = files.release()
}
