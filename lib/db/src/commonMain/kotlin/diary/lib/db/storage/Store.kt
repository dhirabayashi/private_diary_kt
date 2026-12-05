package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap
import diary.lib.concurrent.AtomicRef
import diary.lib.concurrent.Lock
import diary.lib.db.DbClosedException
import diary.lib.db.SqlValue

/*
 * Storage v1 (PLAN.md 2.3): the whole DB is a set of in-memory "trees" (sorted maps from a key to a
 * row), the same shape as SQLite's b-tree layer. A table is a tree keyed by [rowid]; an index is a tree
 * keyed by [indexed values…, rowid] with empty rows. The layers above see only this narrow interface,
 * so storage v2 (on-disk B+ trees) can replace it.
 *
 * A state is immutable. Readers keep the state they started with (a snapshot); the single writer
 * builds the next state and, at commit, logs its operations to the WAL before publishing it.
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

class Tree(
    val id: Int,
    /** Direction of each key column (missing trailing entries are ascending). */
    val descending: List<Boolean>,
    val data: PersistentSortedMap<Key, Row>,
    /** A per-tree counter (the largest rowid ever used, for AUTOINCREMENT). */
    val counter: Long,
) {
    val comparator: KeyComparator get() = data.comparator as KeyComparator

    companion object {
        fun empty(id: Int, descending: List<Boolean>) =
            Tree(id, descending, PersistentSortedMap.empty(KeyComparator(descending.toBooleanArray())), 0)
    }
}

/** Something trees can be read from: a committed state or a transaction in progress. */
interface TreeSource {
    fun tree(id: Int): Tree
}

/** One committed version of the whole DB. [seq] counts commits since the DB was created. */
class StoreState(val trees: Map<Int, Tree>, val seq: Long) : TreeSource {
    override fun tree(id: Int): Tree = trees[id] ?: error("tree $id does not exist")

    companion object {
        /** Tree 1 always exists: the schema table (the catalog). */
        const val SCHEMA_TREE = 1

        fun initial(): StoreState = StoreState(mapOf(SCHEMA_TREE to Tree.empty(SCHEMA_TREE, emptyList())), 0)
    }
}

/** The logged unit of change. Replaying a commit's operations on the previous state gives the new one. */
sealed class Op {
    data class CreateTree(val tree: Int, val descending: List<Boolean>) : Op()
    data class DropTree(val tree: Int) : Op()
    data class Put(val tree: Int, val key: Key, val row: Row) : Op()
    data class Delete(val tree: Int, val key: Key) : Op()
    data class SetCounter(val tree: Int, val value: Long) : Op()
}

/** Applies operations to a state; used both by the writer and by WAL replay. */
class StateBuilder(base: StoreState) {
    private val trees = HashMap(base.trees)
    private var seq = base.seq

    fun tree(id: Int): Tree = trees[id] ?: error("tree $id does not exist")

    fun hasTree(id: Int) = id in trees

    fun treeIds(): Set<Int> = trees.keys

    fun apply(op: Op) {
        when (op) {
            is Op.CreateTree -> {
                check(op.tree !in trees) { "tree ${op.tree} already exists" }
                trees[op.tree] = Tree.empty(op.tree, op.descending)
            }
            is Op.DropTree -> checkNotNull(trees.remove(op.tree)) { "tree ${op.tree} does not exist" }
            is Op.Put -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data.put(op.key, op.row), t.counter)
            }
            is Op.Delete -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data.remove(op.key), t.counter)
            }
            is Op.SetCounter -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data, op.value)
            }
        }
    }

    fun build(newSeq: Long = seq): StoreState = StoreState(HashMap(trees), newSeq)

    /** Restores a state captured by [build] (statement-level rollback). */
    fun reset(state: StoreState) {
        trees.clear()
        trees.putAll(state.trees)
        seq = state.seq
    }
}

/**
 * Where committed operations go. The in-memory DB discards them; the file DB (jvmMain) appends them
 * to the WAL and fsyncs before returning, and sometimes writes a snapshot and empties the WAL.
 */
interface Persistence {
    /** Makes the commit durable. Throws [diary.lib.db.DbIoException] if it could not; then nothing was committed. */
    fun commit(seq: Long, ops: List<Op>, newState: StoreState)

    /**
     * Called once when the DB closes. [finalState] is the last committed state, to be written as the
     * snapshot; null when a writer could not be waited for, so its state is unknown: then the files
     * are only released, and the next open replays the WAL.
     */
    fun close(finalState: StoreState?)

    object None : Persistence {
        override fun commit(seq: Long, ops: List<Op>, newState: StoreState) = Unit
        override fun close(finalState: StoreState?) = Unit
    }
}

/**
 * The write side of one transaction. Reads see this transaction's own changes. [mark] and
 * [rollbackTo] give statement-level atomicity inside an explicit transaction.
 */
class StoreWriter(val base: StoreState) : TreeSource {
    private val builder = StateBuilder(base)
    private val ops = ArrayList<Op>()
    private var cached: StoreState? = base

    /** The current state including this transaction's changes. */
    val state: StoreState
        get() = cached ?: builder.build().also { cached = it }

    val operations: List<Op> get() = ops

    private fun record(op: Op) {
        builder.apply(op)
        ops += op
        cached = null
    }

    override fun tree(id: Int): Tree = builder.tree(id)

    fun hasTree(id: Int): Boolean = builder.hasTree(id)

    fun nextTreeId(): Int = (builder.treeIds().maxOrNull() ?: 0) + 1

    fun createTree(id: Int, descending: List<Boolean>) = record(Op.CreateTree(id, descending))
    fun dropTree(id: Int) = record(Op.DropTree(id))
    fun put(tree: Int, key: Key, row: Row) = record(Op.Put(tree, key, row))
    fun delete(tree: Int, key: Key) = record(Op.Delete(tree, key))
    fun setCounter(tree: Int, value: Long) = record(Op.SetCounter(tree, value))

    class Mark internal constructor(internal val state: StoreState, internal val opCount: Int)

    fun mark(): Mark = Mark(state, ops.size)

    fun rollbackTo(m: Mark) {
        builder.reset(m.state)
        while (ops.size > m.opCount) ops.removeAt(ops.lastIndex)
        cached = m.state
    }
}

/** The shared storage engine of one open DB: the current state, the writer lock and persistence. */
class Store(initial: StoreState, private val persistence: Persistence) {
    private val current = AtomicRef(initial)

    /** Set under [writeLock] (or when waiting for it timed out); read by other threads, hence atomic. */
    private val closed = AtomicRef(false)

    /** Held by the one transaction that may write. */
    val writeLock = Lock()

    fun snapshot(): StoreState {
        if (closed.get()) throw DbClosedException("the database is closed")
        return current.get()
    }

    /**
     * Commits [writer]. The caller holds [writeLock], and [writer] must start from the current state
     * (the caller checks this when the lock is taken). On failure nothing changes.
     */
    fun commit(writer: StoreWriter) {
        if (closed.get()) throw DbClosedException("the database is closed")
        check(writer.base === current.get()) { "writer is not based on the current state" }
        if (writer.operations.isEmpty()) return
        val seq = writer.base.seq + 1
        val newState = StateBuilder(writer.state).build(seq)
        persistence.commit(seq, writer.operations, newState)
        current.set(newState)
    }

    /**
     * Closes the store. Waits up to [timeoutMillis] for a transaction that is writing, so that closing
     * never races a commit (which could fold an old state into the snapshot and empty the WAL under
     * a commit that is about to be reported as done). If the writer does not finish in time, the
     * files are released without a final snapshot; its commit then fails, or, if it already reached
     * the WAL, is replayed on the next open.
     */
    fun close(timeoutMillis: Long) {
        if (writeLock.tryLock(timeoutMillis)) {
            try {
                if (closed.get()) return
                closed.set(true)
                persistence.close(current.get())
            } finally {
                writeLock.unlock()
            }
        } else {
            if (closed.get()) return
            closed.set(true)
            persistence.close(null)
        }
    }
}
