package diary.lib.db.storage

import diary.lib.db.DbClosedException
import diary.lib.db.DbCorruptException
import diary.lib.db.DbException
import diary.lib.db.DbIoException
import diary.lib.db.SqlValue
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Two files in memory that log every operation, so that the state after a power loss at any moment can
 * be made afterwards: what was fsynced is there, of the rest any 512-byte sectors may be missing.
 */
private class FakeDisk(db: ByteArray, wal: ByteArray) {
    class Op(val file: Int, val at: Long, val bytes: ByteArray?, val truncate: Boolean)

    private val initial = listOf(db, wal)
    val log = ArrayList<Op>()

    /** Makes operations fail: called with the number of the operation. */
    var fails: (Int) -> Boolean = { false }
    private var opNo = 0
    /** The length of the log when an operation last failed. */
    var failedAt = 0

    val files = List(2) { File(it, initial[it].copyOf()) }

    inner class File(private val id: Int, var data: ByteArray) : DbFile {
        private fun before(what: String) {
            if (fails(opNo++)) { failedAt = log.size; throw DbIoException("injected: $what") }
        }

        override fun size() = data.size.toLong()

        override fun read(at: Long, into: ByteArray): Int {
            val n = minOf(into.size.toLong(), data.size - at).coerceAtLeast(0).toInt()
            if (n > 0) data.copyInto(into, 0, at.toInt(), at.toInt() + n)
            return n
        }

        override fun write(at: Long, bytes: ByteArray) {
            try {
                before("write")
            } catch (e: DbIoException) {
                // A failed write may have got some of the way.
                apply(Op(id, at, bytes.copyOf(bytes.size / 2), false))
                throw e
            }
            apply(Op(id, at, bytes, false))
        }

        override fun truncate(size: Long) { before("truncate"); apply(Op(id, size, null, true)) }
        override fun sync() { before("sync"); log += Op(id, 0, null, false) }
        override fun close() = Unit

        private fun apply(op: Op) { log += op; data = applyTo(data, op) }
    }

    private fun applyTo(data: ByteArray, op: Op, keepSector: (() -> Boolean)? = null): ByteArray {
        if (op.truncate) return if (op.at < data.size) data.copyOf(op.at.toInt()) else data
        val b = op.bytes ?: return data
        var out = data
        var from = 0
        while (from < b.size) {
            val at = op.at.toInt() + from
            val n = minOf(b.size - from, 512 - at % 512)
            if (keepSector == null || keepSector()) {
                if (out.size < at + n) out = out.copyOf(at + n)
                b.copyInto(out, at, from, from + n)
            }
            from += n
        }
        return out
    }

    /** The files after a power loss when [ops] operations were done; [keep] says what of the unsynced ones survived. */
    fun afterCrash(ops: Int, keepTruncate: () -> Boolean, keep: () -> Boolean): FakeDisk {
        val out = initial.map { it.copyOf() }.toMutableList()
        for (f in 0..1) {
            val mine = log.subList(0, ops).filter { it.file == f }
            val synced = mine.indexOfLast { it.bytes == null && !it.truncate }
            for ((i, op) in mine.withIndex()) {
                if (i <= synced) out[f] = applyTo(out[f], op)
                else if (!op.truncate || keepTruncate()) out[f] = applyTo(out[f], op, keep)
            }
        }
        return FakeDisk(out[0], out[1])
    }

    fun afterCrash(ops: Int, keep: () -> Boolean): FakeDisk = afterCrash(ops, keep, keep)

    var lastStore: WalPageStore? = null

    fun open(checkpointBytes: Long = 20_000, pool: Int = 50): PagedEngine {
        val o = WalPageStore.open(files[0], files[1], checkpointBytes, pool)
        lastStore = o.store
        return PagedEngine.open(o.store, o.header, o.source)
    }

    companion object {
        /** A new DB of small pages, so that a little data already makes trees with several levels. */
        fun new() = FakeDisk(PagedEngine.create(MemoryPageStore(512)).snapshotBytes(), ByteArray(0))
    }
}

class WalPageStoreTest {
    private fun int(v: Long) = SqlValue.Int(v)
    private fun text(s: String) = SqlValue.Text(s)

    private fun dump(s: TreeSource) = s.treeIds().sorted().associateWith { id -> s.tree(id).let { t -> t.counter to t.map { it.key to it.value } } }

    private fun dump(e: PagedEngine): Map<Int, Pair<Long, List<Pair<Key, Row>>>> {
        val s = e.acquire()
        try {
            assertEquals(emptyList(), s.checkStorage())
            return dump(s)
        } finally {
            e.release(s)
        }
    }

    private fun PagedEngine.write(block: (PagedWriter) -> Unit) {
        val s = acquire()
        try {
            commit(begin(s).also(block))
        } finally {
            release(s)
        }
    }

    private fun change(w: PagedWriter, rnd: Random) {
        repeat(rnd.nextInt(1, 6)) {
            val ids = w.treeIds().toList()
            val id = ids.random(rnd)
            val key: Key = listOf(int(rnd.nextLong(0, 60)))
            when (rnd.nextInt(16)) {
                0 -> w.createTree(w.nextTreeId(), emptyList())
                1 -> if (id != StorageEngine.SCHEMA_TREE) w.dropTree(id)
                2, 3, 4, 5 -> w.delete(id, key)
                6 -> w.put(id, key, listOf(text("長い本文".repeat(rnd.nextInt(20, 150)))))
                else -> w.put(id, key, listOf(text("x".repeat(rnd.nextInt(60)))))
            }
        }
        w.setCounter(StorageEngine.SCHEMA_TREE, rnd.nextLong()) // never an empty commit
    }

    /** A workload with checkpoints; the state and the length of the log after each commit. */
    private class Run(val disk: FakeDisk, val states: List<Any>, val logged: List<Int>)

    private fun run(seed: Int, commits: Int): Run {
        val rnd = Random(seed)
        val disk = FakeDisk.new()
        val e = disk.open()
        val states = arrayListOf<Any>(dump(e))
        val logged = arrayListOf(disk.log.size)
        repeat(commits) {
            e.write { w -> change(w, rnd) }
            states += dump(e)
            logged += disk.log.size
        }
        e.close(0)
        return Run(disk, states, logged)
    }

    /** Opens [disk] after a crash when commit [acked] was the last one reported done; returns the commit found. */
    private fun recovered(disk: FakeDisk, run: Run, acked: Int, what: String): Int {
        val e = try { disk.open() } catch (x: DbException) { throw AssertionError("$what: ${x.message}", x) }
        val seq = e.currentSeq().toInt()
        assertTrue(seq == acked || seq == acked + 1, "$what: found commit $seq, $acked was done")
        assertEquals(run.states[seq], dump(e), what)
        return seq
    }

    private fun powerLoss(seed: Int) {
        val run = run(seed, 45)
        assertTrue(run.disk.log.count { it.file == 0 && it.bytes == null } >= 4, "several checkpoints")
        val rnd = Random(seed + 100)
        for (ops in 0..run.disk.log.size) {
            val acked = run.logged.indexOfLast { it <= ops }.coerceAtLeast(0)
            for (mode in 0..2) {
                val keep: () -> Boolean = when (mode) { 0 -> { { false } }; 1 -> { { true } }; else -> { { rnd.nextBoolean() } } }
                val what = "seed $seed, crash after operation $ops, mode $mode"
                val disk = run.disk.afterCrash(ops, keep)
                val found = recovered(disk, run, acked, what)
                if (mode != 2) continue
                // The power fails again during the recovery, or in the commit and the checkpoint after it.
                val e = disk.open(checkpointBytes = if (rnd.nextBoolean()) 1 else Long.MAX_VALUE)
                e.write { it.setCounter(StorageEngine.SCHEMA_TREE, 4711) }
                val next = dump(e)
                repeat(2) {
                    val again = disk.afterCrash(rnd.nextInt(0, disk.log.size + 1)) { rnd.nextInt(3) > 0 }.open()
                    val seq = again.currentSeq().toInt()
                    assertTrue(seq in found..found + 1, "$what, then again")
                    assertEquals(if (seq == found) run.states[found] else next, dump(again), "$what, then again")
                }
            }
        }
    }

    @Test
    fun everyCommitSurvivesAPowerLossAtAnyMoment1() = powerLoss(1)

    @Test
    fun everyCommitSurvivesAPowerLossAtAnyMoment2() = powerLoss(2)

    @Test
    fun aFailingOperationLosesNothing() {
        val total = run(3, 25).disk.log.size
        for (forever in listOf(false, true)) {
            for (n in 3 until total) { // the first three make the WAL
                val what = "operation $n fails${if (forever) ", and all after it" else ""}"
                val rnd = Random(3)
                val disk = FakeDisk.new()
                disk.fails = { if (forever) it >= n else it == n }
                val e = disk.open()
                var state: Any = dump(e)
                var tried: Any = state
                var refused = 0
                repeat(25) {
                    val base = e.acquire()
                    val w = e.begin(base)
                    change(w, rnd)
                    val want = dump(w)
                    try {
                        e.commit(w)
                        state = want
                    } catch (x: DbException) {
                        assertTrue(x is DbIoException || x is DbClosedException, "$what: $x")
                        if (x is DbIoException) tried = want
                        refused++
                    }
                    e.release(base)
                    assertEquals(state, dump(e), what)
                }
                if (!forever) assertTrue(refused <= 1, "$what: $refused commits refused after one failure")
                e.close(0)
                disk.fails = { false }
                val now = dump(disk.open())
                // A commit whose failure could not be undone may still be found, whole.
                assertTrue(now == state || (forever && now == tried), what)
            }
        }
    }

    /** An operation fails (so a commit is undone, or a checkpoint stops half-way) and later the power does. */
    @Test
    fun aFailureAndThenAPowerLossLoseNothing() {
        val rnd = Random(8)
        val total = run(4, 20).disk.log.size
        for (n in 3 until total) {
            val disk = FakeDisk.new()
            disk.fails = { it == n }
            val e = disk.open(checkpointBytes = 5_000)
            val changes = Random(4)
            // Each commit tried: where the log was before and after it, and the state it makes; after is null if it failed.
            class Try(val from: Int, val to: Int?, val seq: Long, val state: Any)
            val tries = arrayListOf(Try(0, 0, 0, dump(e)))
            repeat(20) {
                val base = e.acquire()
                val w = e.begin(base).also { w -> change(w, changes) }
                val state = dump(w)
                val from = disk.log.size
                val done = try { e.commit(w); true } catch (_: DbIoException) { false }
                e.release(base)
                tries += Try(from, if (done) disk.log.size else null, base.seq + 1, state)
            }
            repeat(24) { i ->
                // Mostly soon after the failure, while what it left undone is still not on the disk.
                val ops = if (i % 4 == 0) rnd.nextInt(3, disk.log.size + 1) else (disk.failedAt + rnd.nextInt(12)).coerceIn(3, disk.log.size)
                val written = if (i % 2 == 0) 10 else 5
                val what = "operation $n failed, power loss after operation $ops"
                val back = try {
                    disk.afterCrash(ops, { rnd.nextBoolean() }) { rnd.nextInt(10) < written }.open()
                } catch (x: DbException) {
                    throw AssertionError("$what: ${x.message}", x)
                }
                val acked = tries.last { it.to != null && it.to <= ops }
                val possible = listOf(acked) + tries.filter { it.from in acked.to!!..ops && it.seq == acked.seq + 1 }
                val found = dump(back)
                assertTrue(possible.any { it.seq == back.currentSeq() && it.state == found }, "$what: found commit ${back.currentSeq()}, ${acked.seq} was done")
            }
        }
    }

    /** Every snapshot reads its own state, whatever the pool holds and whenever checkpoints move pages. */
    @Test
    fun snapshotsStayTrueAcrossCheckpointsAndEviction() {
        for (seed in 0 until 40) {
            val rnd = Random(seed)
            val e = FakeDisk.new().open(checkpointBytes = 1, pool = rnd.nextInt(1, 30))
            // The same changes in memory give the expected states.
            val model = PagedEngine.create(MemoryPageStore(512))
            val a = Random(seed)
            val b = Random(seed)
            val held = ArrayList<Pair<PagedState, PagedState>>()
            repeat(60) {
                if (rnd.nextInt(3) > 0) { e.write { w -> change(w, a) }; model.write { w -> change(w, b) } }
                if (rnd.nextInt(3) == 0) held += e.acquire() to model.acquire()
                for ((x, y) in held) if (rnd.nextBoolean()) {
                    val id = y.treeIds().random(rnd)
                    assertEquals(y.tree(id).map { it.key to it.value }, x.tree(id).map { it.key to it.value }, "seed $seed")
                }
                if (held.isNotEmpty() && rnd.nextInt(2) == 0) held.removeAt(rnd.nextInt(held.size)).let { (x, y) -> e.release(x); model.release(y) }
                val now = e.acquire()
                val id = now.treeIds().random(rnd)
                val want = model.acquire()
                assertEquals(want.tree(id).map { it.key to it.value }, now.tree(id).map { it.key to it.value }, "seed $seed")
                e.release(now)
                model.release(want)
            }
            for ((x, y) in held) { assertEquals<Any>(dump(y), dump(x)); e.release(x) }
            assertEquals(0, e.openSnapshots())
        }
    }

    /** The one order of events in which only the old version of a page is left in the pool at a checkpoint. */
    @Test
    fun aCheckpointDropsOldVersionsFromThePool() {
        val e = FakeDisk.new().open(checkpointBytes = 1, pool = 4)
        val key: Key = listOf(int(1))
        e.write { w -> for (t in 2..6) { w.createTree(t, emptyList()); w.put(t, key, listOf(text("old"))) } }
        val old = e.acquire()
        e.write { it.put(2, key, listOf(text("new"))) }
        for (t in listOf(4, 5, 6, 2)) assertEquals(listOf<SqlValue>(text("old")), old.tree(t)[key])
        e.release(old)
        e.write { it.put(3, key, listOf(text("new"))) } // and the checkpoint
        val now = e.acquire()
        assertEquals(listOf<SqlValue>(text("new")), now.tree(2)[key])
        e.release(now)
    }

    @Test
    fun aCheckpointWaitsForOldSnapshots() {
        val disk = FakeDisk.new()
        val e = disk.open(checkpointBytes = 1, pool = 1)
        val rnd = Random(5)
        e.write { change(it, rnd) }
        assertEquals(WalPageStore.WAL_HEADER.toLong(), disk.files[1].size(), "checkpointed at once")
        val old = e.acquire()
        val contents = dump(old)
        repeat(10) { e.write { w -> change(w, rnd) } }
        assertTrue(disk.files[1].size() > 10_000, "the WAL grows while an old state is read")
        assertEquals(contents, dump(old))
        e.release(old)
        // The latest state may be in use: it stays readable across the checkpoint.
        e.write { change(it, rnd) }
        assertEquals(WalPageStore.WAL_HEADER.toLong(), disk.files[1].size())
        val latest = e.acquire()
        val now = dump(latest)
        e.close(0)
        assertFailsWith<DbClosedException> { dump(latest) }
        assertEquals<Any>(now, dump(disk.open()))
    }

    @Test
    fun thePoolIsBounded() {
        val disk = FakeDisk.new()
        val e = disk.open(pool = 7)
        val rnd = Random(6)
        repeat(30) {
            e.write { w -> change(w, rnd) }
            dump(e)
            assertTrue(disk.lastStore!!.pooled() <= 7)
        }
    }

    @Test
    fun filesThatDoNotBelongTogetherAreRefused() {
        val a = FakeDisk.new()
        val e = a.open(checkpointBytes = Long.MAX_VALUE)
        val rnd = Random(7)
        repeat(5) { e.write { w -> change(w, rnd) } }
        val wal = a.files[1].data
        // The WAL's commits start after commit 3 of a database that has only commit 0.
        val late = FakeDisk(FakeDisk.new().files[0].data, ByteArray(0))
        val le = late.open(checkpointBytes = 1)
        repeat(3) { le.write { w -> change(w, rnd) } }
        val b = FakeDisk(late.files[0].data, late.files[1].data).also { d -> d.open(Long.MAX_VALUE).write { w -> change(w, rnd) } }
        assertFailsWith<DbCorruptException> { FakeDisk(FakeDisk.new().files[0].data, b.files[1].data).open() }
        // Not a WAL, not a DB, and a DB file cut short.
        assertFailsWith<DbCorruptException> { FakeDisk(a.files[0].data, wal.copyOf().also { it[3] = 9 }).open() }
        assertFailsWith<DbCorruptException> { FakeDisk(ByteArray(2000), ByteArray(0)).open() }
        assertFailsWith<DbCorruptException> { FakeDisk(a.files[0].data.copyOf(1024), ByteArray(0)).open() }
        // A damaged header page is restored from the WAL, but not without one.
        val torn = a.files[0].data.copyOf().also { it[30] = 77 }
        assertEquals(5, FakeDisk(torn, wal).open().currentSeq())
        assertFailsWith<DbCorruptException> { FakeDisk(torn, ByteArray(0)).open() }
    }
}
