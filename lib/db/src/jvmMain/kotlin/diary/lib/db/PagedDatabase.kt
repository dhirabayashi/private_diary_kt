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
internal class ChannelFile(private val name: Path, private val ch: FileChannel) : DbFile {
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
 * Opens (or creates) a DB in the files of storage v2 (see [WalPageStore]), with the same lock as
 * [open]. Not used by the app yet: [open] changes over to it together with the migration from v1
 * (PLAN.md 2.3, "作業の順番" 5).
 */
internal fun Database.Companion.openPaged(path: Path, options: DatabaseOptions = DatabaseOptions()): Database {
    val files = LockedFiles.open(path.toAbsolutePath())
    var db: FileChannel? = null
    try {
        Files.deleteIfExists(files.tmpPath)
        if (!files.existing) {
            if (files.wal.size() > WalPageStore.WAL_HEADER) throw DbCorruptException("${files.walPath} has commits but the database file ${files.path} is missing")
            files.replaceDb(PagedEngine.create(MemoryPageStore()).snapshotBytes())
        }
        // For the entry of a WAL file just created.
        if (!files.walExisted) Durability.syncDirectory(files.path.parent)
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
