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
import diary.lib.fs.OwnerOnly
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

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
    private val path: Path,
    private val wal: FileChannel,
    private val lock: FileLock,
    private val checkpointBytes: Long,
    /** This DB's entry in the set of DBs open in the process. */
    private val id: Path,
) : Persistence {
    lateinit var loadedState: StoreState
        private set

    private val walPath: Path = walPathOf(path)
    private val tmpPath: Path = tmpPathOf(path)
    private val dir: Path = path.parent

    /** Set when a failed write could not be undone: the files may not match memory, so stop writing. */
    private var broken: Throwable? = null

    companion object {
        private val HEADER_SIZE = Codec.WAL_MAGIC.size.toLong()

        /** The DBs open in this process, by the real path of their directory plus file name. */
        private val openInProcess = HashSet<Path>()

        /** Test hook: makes [resetWal] fail after truncating, as an I/O error there would. */
        @Volatile
        internal var failWalHeaderWriteForTest = false

        private fun identity(path: Path): Path = try {
            path.parent.toRealPath().resolve(path.fileName)
        } catch (e: IOException) {
            throw DbIoException("cannot resolve ${path.parent}: ${e.message}", e)
        }

        fun walPathOf(path: Path): Path = path.resolveSibling(path.fileName.toString() + "-wal")
        fun tmpPathOf(path: Path): Path = path.resolveSibling(path.fileName.toString() + "-tmp")

        fun open(path: Path, checkpointBytes: Long): FilePersistence {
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
                return openLocked(path, existing, id, checkpointBytes)
            } catch (e: Throwable) {
                synchronized(openInProcess) { openInProcess.remove(id) }
                throw e
            }
        }

        private fun openLocked(path: Path, existing: Boolean, id: Path, checkpointBytes: Long): FilePersistence {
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
            val p = FilePersistence(path, wal, lock, checkpointBytes, id)
            try {
                p.load(existing, walExisted)
            } catch (e: Throwable) {
                p.closeFiles()
                throw e
            }
            return p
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
        catalog.checkTrees(state.trees.keys)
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

    private fun writeFully(ch: FileChannel, bytes: ByteArray, at: Long) {
        val buf = ByteBuffer.wrap(bytes)
        var pos = at
        while (buf.hasRemaining()) pos += ch.write(buf, pos)
    }

    /** Writes [state] as the new snapshot: temp file, fsync, rename, fsync the directory. */
    private fun writeSnapshot(state: StoreState) {
        val bytes = Codec.encodeSnapshot(state)
        FileChannel.open(tmpPath, setOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), *OwnerOnly.fileIn(dir)).use { ch ->
            writeFully(ch, bytes, 0)
            Durability.syncFile(ch)
        }
        Files.move(tmpPath, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        Durability.syncDirectory(dir)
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
    fun release() {
        try {
            closeFiles()
        } finally {
            synchronized(openInProcess) { openInProcess.remove(id) }
        }
    }

    private fun closeFiles() {
        try {
            if (lock.isValid) lock.release()
        } finally {
            wal.close()
        }
    }
}
