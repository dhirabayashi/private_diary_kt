package diary.lib.db

import diary.lib.db.catalog.Catalog
import diary.lib.db.exec.Executor
import diary.lib.db.storage.Codec
import diary.lib.db.storage.Op
import diary.lib.db.storage.Persistence
import diary.lib.db.storage.StateBuilder
import diary.lib.db.storage.Store
import diary.lib.db.storage.StoreState
import diary.lib.fs.Durability
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/**
 * Opens (or creates) a DB stored in files (PLAN.md 2.3, storage v1):
 *
 * - `<path>`: the snapshot, a full image of the DB as of some commit. Replaced only by writing
 *   `<path>-tmp`, fsyncing it, renaming it over `<path>` and fsyncing the directory.
 * - `<path>-wal`: the commits since the snapshot, appended and fsynced (F_FULLFSYNC on macOS) one
 *   by one. On open, the records after the snapshot's commit number are replayed; a torn record at
 *   the end (a crash during a commit) is cut off.
 *
 * The WAL file is also the lock: it is locked with `FileChannel.tryLock` for as long as the DB is
 * open, so a second open (another process, or the SQL shell while the server runs) fails at once
 * with [DbLockedException]. A second open in the same process is refused before the WAL file is even
 * opened: these are POSIX record locks, which the OS drops as soon as the process closes *any*
 * descriptor of the file, so a failed second attempt would otherwise silently unlock the first.
 */
fun Database.Companion.open(path: Path, options: DatabaseOptions = DatabaseOptions()): Database {
    val persistence = FilePersistence.open(path.toAbsolutePath(), options.checkpointWalBytes)
    return try {
        Database(Store(persistence.loadedState, persistence), options)
    } catch (e: Throwable) {
        persistence.release()
        throw e
    }
}

fun Database.Companion.open(path: String, options: DatabaseOptions = DatabaseOptions()): Database = open(Path.of(path), options)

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

        /** Test hook: makes [resetWal] fail after truncating, as an I/O error there would. */
        @Volatile
        internal var failWalHeaderWriteForTest = false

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
        val walBytes = readAll(wal)
        val hasRecords = walBytes.size > HEADER_SIZE
        val snapshot = if (existing) {
            Codec.decodeSnapshot(readFile(path))
        } else {
            if (hasRecords) throw DbCorruptException("$walPath has commits but the database file $path is missing")
            StoreState.initial().also { writeSnapshot(it) }
        }
        val headerOnlyPrefix = walBytes.size < HEADER_SIZE && Codec.WAL_MAGIC.copyOf(walBytes.size).contentEquals(walBytes)
        if (!walExisted || headerOnlyPrefix) {
            // New, or a crash while it was being reset (between truncating it and writing the header).
            resetWal()
        } else {
            if (walBytes.size < HEADER_SIZE || !walBytes.copyOf(HEADER_SIZE.toInt()).contentEquals(Codec.WAL_MAGIC)) {
                throw DbCorruptException("$walPath is not a WAL file of this format")
            }
        }
        val scan = if (walBytes.size > HEADER_SIZE) Codec.scanWal(walBytes, HEADER_SIZE.toInt()) else Codec.WalScan(emptyList(), walBytes.size)
        var state = snapshot
        var builder: StateBuilder? = null
        var expected = snapshot.seq + 1
        for (r in scan.records) {
            if (r.seq <= snapshot.seq) continue // already in the snapshot (crash between snapshot and WAL reset)
            if (r.seq != expected) throw DbCorruptException("WAL commit ${r.seq} follows ${expected - 1}")
            val b = builder ?: StateBuilder(state).also { builder = it }
            try {
                for (op in r.ops) b.apply(op)
            } catch (e: IllegalStateException) {
                throw DbCorruptException("WAL commit ${r.seq} does not apply: ${e.message}")
            }
            expected++
        }
        builder?.let { state = it.build(expected - 1) }
        // Damage behind a valid checksum shows here, as corruption, rather than in a later statement.
        val catalog = Catalog.load(state.tree(StoreState.SCHEMA_TREE))
        catalog.checkTrees(state.treeIds())
        Executor { catalog }.checkStoredSchema(catalog)
        if (walBytes.size > HEADER_SIZE && scan.validEnd < walBytes.size) {
            // A torn last commit: it was never acknowledged, so drop it.
            wal.truncate(scan.validEnd.toLong())
            Durability.syncFile(wal)
        }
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

    private fun readFile(p: Path): ByteArray = try {
        Files.readAllBytes(p)
    } catch (e: NoSuchFileException) {
        throw DbIoException("$p disappeared", e)
    } catch (e: IOException) {
        throw DbIoException("cannot read $p: ${e.message}", e)
    }

    /** Writes [state] as the new snapshot: temp file, fsync, rename, fsync the directory. */
    private fun writeSnapshot(state: StoreState) {
        val bytes = Codec.encodeSnapshot(state)
        files.replaceDb(bytes)
    }

    /** Empties the WAL down to its header. The directory is fsynced too, for a newly created WAL. */
    private fun resetWal() {
        wal.truncate(0)
        if (failWalHeaderWriteForTest) throw IOException("injected failure")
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
