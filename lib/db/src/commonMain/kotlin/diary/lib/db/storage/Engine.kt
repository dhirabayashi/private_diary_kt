package diary.lib.db.storage

import diary.lib.concurrent.Lock
import diary.lib.db.SqlValue

/*
 * The boundary between the storage engine and the layers above it (PLAN.md 2.3, "層の境界"). The
 * executor, the catalog and the connection see only these interfaces. The engine is storage v2
 * (PagedEngine.kt: B+ trees of pages); of storage v1 (Store.kt) only the reading side is left, for the
 * migration of its files.
 */

typealias Key = List<SqlValue>
typealias Row = List<SqlValue>

/** Orders keys column by column; [descending] gives each column's direction. */
class KeyComparator(private val descending: BooleanArray) : Comparator<Key> {
    override fun compare(a: Key, b: Key): Int {
        val n = minOf(a.size, b.size)
        for (i in 0 until n) {
            val c = a[i].compareTo(b[i])
            if (c != 0) return if (i < descending.size && descending[i]) -c else c
        }
        return a.size - b.size
    }
}

/** One tree (a table keyed by rowid, or an index) as of one state, read-only. Iterates in key order. */
interface TreeReader : Iterable<Map.Entry<Key, Row>> {
    val id: Int

    /** Direction of each key column (missing trailing entries are ascending). */
    val descending: List<Boolean>

    /** The largest rowid ever used (AUTOINCREMENT). */
    val counter: Long

    /**
     * Identifies this tree's contents: two readers of the same tree have the same version exactly when
     * their contents are the same version (used as a cache key, compared with `===`).
     */
    val version: Any

    operator fun get(key: Key): Row?

    fun containsKey(key: Key): Boolean

    fun lastEntryOrNull(): Map.Entry<Key, Row>?

    /**
     * Entries for which [locate] returns 0, in key order or reversed. [locate] gives the position of a
     * key relative to the wanted range: negative before it, 0 in it, positive after it; it must be
     * monotonic in key order. Null means every entry.
     */
    fun range(locate: ((Key) -> Int)?, descending: Boolean): Iterator<Map.Entry<Key, Row>>

    /** The number of entries. */
    fun count(): Long
}

/** Something trees can be read from: a committed state or a transaction in progress. */
interface TreeSource {
    fun tree(id: Int): TreeReader

    fun treeIds(): Set<Int>

    /** Problems in how the trees are stored (`PRAGMA integrity_check`); empty if none. */
    fun checkStorage(): List<String>
}

/** The first difference between the trees of [a] and [b] (numbers, directions, counters, contents), or null. */
internal fun firstDifference(a: TreeSource, b: TreeSource): String? {
    if (a.treeIds() != b.treeIds()) return "the trees are ${a.treeIds().sorted()} and ${b.treeIds().sorted()}"
    for (id in a.treeIds().sorted()) {
        val s = a.tree(id)
        val t = b.tree(id)
        if (s.descending != t.descending) return "tree $id has other key directions"
        if (s.counter != t.counter) return "tree $id has another counter"
        val i = s.iterator()
        val j = t.iterator()
        while (i.hasNext() && j.hasNext()) {
            val x = i.next()
            val y = j.next()
            if (x.key != y.key || x.value != y.value) return "tree $id differs at key ${x.key}"
        }
        if (i.hasNext() || j.hasNext()) return "tree $id has another number of entries"
    }
    return null
}

/** One committed version of the whole DB. [seq] counts commits since the DB was created. */
interface Snapshot : TreeSource {
    val seq: Long
}

/**
 * The write side of one transaction. Reads see this transaction's own changes. [mark] and
 * [rollbackTo] give statement-level atomicity inside an explicit transaction.
 */
interface WriteTransaction : TreeSource {
    val base: Snapshot

    /** This transaction's changes so far, frozen: later writes do not show in it (results read lazily). */
    fun view(): TreeSource

    /** True if nothing was written. */
    val isEmpty: Boolean

    fun hasTree(id: Int): Boolean
    fun nextTreeId(): Int
    fun createTree(id: Int, descending: List<Boolean>)
    fun dropTree(id: Int)
    fun put(tree: Int, key: Key, row: Row)
    fun delete(tree: Int, key: Key)
    fun setCounter(tree: Int, value: Long)

    fun mark(): Mark
    fun rollbackTo(m: Mark)

    /** A point to roll back to; only for the transaction that made it. */
    interface Mark
}

/**
 * The shared storage engine of one open DB: the current state, the writer lock and persistence.
 *
 * Readers hold snapshots: [acquire] the current one, and [release] it when done (end of a transaction,
 * a result read to the end or closed). Storage v2 must not overwrite pages an acquired snapshot may
 * still read, so a snapshot that is never released holds back its checkpoints.
 */
interface StorageEngine {
    /** Held by the one transaction that may write. */
    val writeLock: Lock

    /** The last committed state, acquired; pair with [release]. */
    fun acquire(): Snapshot

    /** Acquires [s] once more (a result that outlives the transaction that read it). */
    fun retain(s: Snapshot)

    fun release(s: Snapshot)

    /** Acquired snapshots not yet released (tests check that none leak). */
    fun openSnapshots(): Int

    /** The seq of the last commit. */
    fun currentSeq(): Long

    /** Starts writing on top of [base]. The caller holds [writeLock] and [base] is the current state. */
    fun begin(base: Snapshot): WriteTransaction

    /** Commits [w]. The caller holds [writeLock]. On failure nothing changes. */
    fun commit(w: WriteTransaction)

    /** The DB as of the last commit, as a complete DB file (backups). */
    fun snapshotBytes(): ByteArray

    /**
     * Closes the engine. Waits up to [timeoutMillis] for a transaction that is writing, so that closing
     * never races a commit.
     */
    fun close(timeoutMillis: Long)

    companion object {
        /** Tree 1 always exists: the schema table (the catalog). */
        const val SCHEMA_TREE = 1
    }
}
