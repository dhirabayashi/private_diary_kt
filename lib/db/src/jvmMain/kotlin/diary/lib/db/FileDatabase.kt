package diary.lib.db

import diary.lib.db.catalog.Catalog
import diary.lib.db.exec.Executor
import diary.lib.db.storage.DbFile
import diary.lib.db.storage.MemoryPageStore
import diary.lib.db.storage.PagedEngine
import diary.lib.db.storage.StorageEngine
import diary.lib.db.storage.WalPageStore
import diary.lib.fs.Durability
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** [DbFile] on a [FileChannel]. */
private class ChannelFile(private val name: Path, private val ch: FileChannel) : DbFile {
    private inline fun <T> io(what: String, block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw DbIoException("cannot $what $name: ${e.message ?: e::class.simpleName}", e)
    }

    override fun size(): Long = io("read") { ch.size() }

    override fun read(at: Long, into: ByteArray): Int = io("read") {
        val buf = ByteBuffer.wrap(into)
        while (buf.hasRemaining()) if (ch.read(buf, at + buf.position()) < 0) break
        buf.position()
    }

    override fun write(at: Long, bytes: ByteArray) = io("write") { writeFully(ch, bytes, at) }

    override fun truncate(size: Long) = io("truncate") { ch.truncate(size); Unit }

    override fun sync() = io("sync") { Durability.syncFile(ch) }

    override fun close() = io("close") { ch.close() }
}

/**
 * Opens (or creates) a DB stored in files (PLAN.md 2.3, storage v2; the formats are in [WalPageStore]):
 *
 * - `<path>`: the pages of the DB.
 * - `<path>-wal`: the pages changed by the commits since the last checkpoint. On open, a torn commit
 *   at the end (a crash while it was written) is cut off.
 *
 * A DB of storage v1 is moved to v2 first, and its old file kept as `<path>.v1` ([migrateV1]).
 *
 * The WAL file is also the lock: it is locked with `FileChannel.tryLock` for as long as the DB is
 * open, so a second open (another process, or the SQL shell while the server runs) fails at once
 * with [DbLockedException]. A second open in the same process is refused before the WAL file is even
 * opened: these are POSIX record locks, which the OS drops as soon as the process closes *any*
 * descriptor of the file, so a failed second attempt would otherwise silently unlock the first.
 */
fun Database.Companion.open(path: Path, options: DatabaseOptions = DatabaseOptions()): Database = openFiles(path, options)

fun Database.Companion.open(path: String, options: DatabaseOptions = DatabaseOptions()): Database = open(Path.of(path), options)

/** [open]; [step] is called after each durable step of a migration from v1 (tests stop there). */
internal fun openFiles(path: Path, options: DatabaseOptions, step: (String) -> Unit = {}): Database {
    val files = LockedFiles.open(path.toAbsolutePath())
    var db: FileChannel? = null
    try {
        Files.deleteIfExists(files.tmpPath)
        if (!files.existing) {
            if (files.wal.size() > WalPageStore.WAL_HEADER) throw DbCorruptException("${files.walPath} has commits but the database file ${files.path} is missing")
            files.replace(files.path, PagedEngine.create(MemoryPageStore()).snapshotBytes())
        } else if (isV1(files.path)) {
            migrateV1(files, step)
        }
        // For the entry of a WAL file just created.
        if (!files.walExisted) Durability.syncDirectory(files.path.parent)
        dropV1Wal(files)
        step("the WAL is emptied")
        db = FileChannel.open(files.path, StandardOpenOption.READ, StandardOpenOption.WRITE)
        val opened = WalPageStore.open(ChannelFile(files.path, db), ChannelFile(files.walPath, files.wal), options.checkpointWalBytes, options.bufferPoolPages) { files.release() }
        val engine = PagedEngine.open(opened.store, opened.header, opened.source)
        // Damage behind valid checksums shows here, as corruption, rather than in a later statement.
        val s = engine.acquire()
        try {
            val trees = s.treeIds()
            if (StorageEngine.SCHEMA_TREE !in trees) throw DbCorruptException("schema tree missing")
            val catalog = Catalog.load(s.tree(StorageEngine.SCHEMA_TREE))
            catalog.checkTrees(trees)
            Executor { catalog }.checkStoredSchema(catalog)
        } finally {
            engine.release(s)
        }
        return Database(engine, options)
    } catch (e: Throwable) {
        try {
            db?.close()
        } finally {
            files.release()
        }
        throw if (e is IOException) DbIoException("cannot open ${files.path}: ${e.message}", e) else e
    }
}
