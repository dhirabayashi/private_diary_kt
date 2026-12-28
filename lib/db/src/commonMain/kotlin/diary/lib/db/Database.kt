package diary.lib.db

import diary.lib.concurrent.AtomicRef
import diary.lib.db.catalog.Catalog
import diary.lib.db.exec.Executor
import diary.lib.db.sql.ParsedStatement
import diary.lib.db.sql.Parser
import diary.lib.db.storage.MemoryPageStore
import diary.lib.db.storage.PagedEngine
import diary.lib.db.storage.StorageEngine
import diary.lib.db.storage.TreeSource

class DatabaseOptions(
    /** How long a writer waits for another connection's write transaction to finish. */
    val busyTimeoutMillis: Long = 5_000,
    /** The file DB writes a snapshot and empties the WAL when the WAL grows past this. */
    val checkpointWalBytes: Long = 4L * 1024 * 1024,
    /** Storage v2 keeps up to this many pages (4 KiB each) of the files in memory. */
    val bufferPoolPages: Int = 2_000,
    /** A query of WITH RECURSIVE fails when it returns more rows than this: it may have no end. */
    val maxRecursiveRows: Int = 1_000_000,
    /** The same for the characters (and bytes of BLOBs) in its rows together, as a few rows can double their length each time. */
    val maxRecursiveText: Long = 100_000_000,
)

/**
 * An open database (PLAN.md 2.3, the embedded API): `Database` → [connect] → [Connection.prepare]
 * → bind / execute / query. One process opens a DB once and shares it; each thread uses its own
 * [Connection]. Writers are serialised; readers see a snapshot and never wait.
 */
class Database internal constructor(internal val store: StorageEngine, val options: DatabaseOptions) : AutoCloseable {
    private val catalogCache = AtomicRef<Pair<Any, Catalog>?>(null)
    private val parseCache = AtomicRef<Map<String, ParsedStatement>>(emptyMap())

    internal val executor = Executor(options, ::catalog)

    /** The schema as of [src]; reparsed only when the schema tree changed. */
    internal fun catalog(src: TreeSource): Catalog {
        val schema = src.tree(StorageEngine.SCHEMA_TREE)
        val cached = catalogCache.get()
        if (cached != null && cached.first === schema.version) return cached.second
        val c = Catalog.load(schema)
        catalogCache.set(schema.version to c)
        return c
    }

    internal fun parse(sql: String): ParsedStatement {
        parseCache.get()[sql]?.let { return it }
        val parsed = Parser.parse(sql)
        val current = parseCache.get()
        // A small cache of recent statements; cleared when full rather than tracking use.
        parseCache.set(if (current.size >= 256) mapOf(sql to parsed) else current + (sql to parsed))
        return parsed
    }

    fun connect(): Connection = Connection(this)

    /** Runs [block] with a new connection that is closed afterwards. */
    fun <T> withConnection(block: (Connection) -> T): T = connect().use(block)

    /**
     * The DB as of the last commit, in the format of the DB file (backups). Everything is in it, also
     * what is still only in the WAL, so the bytes saved as a file are a complete DB.
     */
    fun snapshotBytes(): ByteArray = store.snapshotBytes()

    /** Snapshots acquired by transactions and results and not yet released (tests check that none leak). */
    fun openSnapshots(): Int = store.openSnapshots()

    /**
     * Closes the DB. Waits (up to the busy timeout) for a transaction that is writing to finish; then
     * the file DB writes a final snapshot. Open connections become unusable; a transaction still open
     * in one after the wait is lost.
     */
    override fun close() = store.close(options.busyTimeoutMillis)

    companion object {
        /** A DB that lives only in memory (tests, and the JS target). */
        fun inMemory(options: DatabaseOptions = DatabaseOptions()): Database =
            Database(PagedEngine.create(MemoryPageStore()), options)
    }
}
