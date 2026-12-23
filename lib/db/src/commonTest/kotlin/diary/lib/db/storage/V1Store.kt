package diary.lib.db.storage

import diary.lib.concurrent.AtomicRef
import diary.lib.concurrent.Lock
import diary.lib.db.DbClosedException

/*
 * The writing side of storage v1. The app only reads v1 files any more (to move them to v2); the tests
 * still make such files, and use v1 as the model that v2 must agree with.
 */

/**
 * Where committed operations go: the file DB (jvmMain) appends them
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
}

/** The write side of one transaction (v1): builds the next state from [base] by applying operations. */
class StoreWriter(override val base: StoreState) : WriteTransaction {
    private val builder = StateBuilder(base)
    private val ops = ArrayList<Op>()
    private var cached: StoreState? = base

    /** The current state including this transaction's changes. */
    val state: StoreState
        get() = cached ?: builder.build().also { cached = it }

    val operations: List<Op> get() = ops

    override val isEmpty: Boolean get() = ops.isEmpty()

    override fun view(): TreeSource = state

    private fun record(op: Op) {
        builder.apply(op)
        ops += op
        cached = null
    }

    override fun tree(id: Int): Tree = builder.tree(id)

    override fun treeIds(): Set<Int> = builder.treeIds().toSet()

    override fun checkStorage(): List<String> = emptyList()

    override fun hasTree(id: Int): Boolean = builder.hasTree(id)

    override fun nextTreeId(): Int = (builder.treeIds().maxOrNull() ?: 0) + 1

    override fun createTree(id: Int, descending: List<Boolean>) = record(Op.CreateTree(id, descending))
    override fun dropTree(id: Int) = record(Op.DropTree(id))
    override fun put(tree: Int, key: Key, row: Row) = record(Op.Put(tree, key, row))
    override fun delete(tree: Int, key: Key) = record(Op.Delete(tree, key))
    override fun setCounter(tree: Int, value: Long) = record(Op.SetCounter(tree, value))

    private class V1Mark(val owner: StoreWriter, val state: StoreState, val opCount: Int) : WriteTransaction.Mark

    override fun mark(): WriteTransaction.Mark = V1Mark(this, state, ops.size)

    override fun rollbackTo(m: WriteTransaction.Mark) {
        check(m is V1Mark && m.owner === this) { "mark of another transaction" }
        builder.reset(m.state)
        while (ops.size > m.opCount) ops.removeAt(ops.lastIndex)
        cached = m.state
    }
}

/** Storage v1's engine: the current state, the writer lock and persistence. */
class Store(initial: StoreState, private val persistence: Persistence) : StorageEngine {
    private val current = AtomicRef(initial)

    /** Set under [writeLock] (or when waiting for it timed out); read by other threads, hence atomic. */
    private val closed = AtomicRef(false)

    private val acquired = AtomicRef(0)

    override val writeLock = Lock()

    private fun adjust(delta: Int) {
        while (true) {
            val n = acquired.get()
            if (acquired.compareAndSet(n, n + delta)) return
        }
    }

    override fun acquire(): StoreState {
        if (closed.get()) throw DbClosedException("the database is closed")
        // v1 never overwrites what a snapshot reads (states are immutable): the count is kept for tests.
        val s = current.get()
        adjust(1)
        return s
    }

    override fun retain(s: Snapshot) = adjust(1)

    override fun release(s: Snapshot) = adjust(-1)

    override fun openSnapshots(): Int = acquired.get()

    override fun currentSeq(): Long = current.get().seq

    override fun begin(base: Snapshot): StoreWriter {
        check(base === current.get()) { "writer is not based on the current state" }
        return StoreWriter(base as StoreState)
    }

    override fun snapshotBytes(): ByteArray {
        if (closed.get()) throw DbClosedException("the database is closed")
        return Codec.encodeSnapshot(current.get())
    }

    /**
     * Commits [w]. The caller holds [writeLock], and [w] must start from the current state
     * (the caller checks this when the lock is taken). On failure nothing changes.
     */
    override fun commit(w: WriteTransaction) {
        if (closed.get()) throw DbClosedException("the database is closed")
        val writer = w as StoreWriter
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
    override fun close(timeoutMillis: Long) {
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
