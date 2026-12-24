package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap
import diary.lib.db.Database
import diary.lib.db.DatabaseOptions
import diary.lib.db.DbCorruptException
import diary.lib.db.DbIoException
import diary.lib.db.SqlExecutionException
import diary.lib.db.SqlValue
import diary.lib.db.btree.FileHeader
import diary.lib.db.btree.FreeListPage
import diary.lib.db.btree.OverflowPage
import diary.lib.db.btree.Page
import diary.lib.db.btree.PageCodec
import diary.lib.db.btree.PageGeometry
import diary.lib.db.btree.PageSource
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Storage v2 against v1's in-memory state as the model (PLAN.md 2.3, "M8 の設計"). */
class PagedEngineTest {
    private fun int(v: Long) = SqlValue.Int(v)
    private fun text(s: String) = SqlValue.Text(s)
    private val schema = StorageEngine.SCHEMA_TREE

    private fun dump(s: TreeSource) = s.treeIds().sorted().associateWith { id ->
        val t = s.tree(id)
        t.counter to t.map { it.key to it.value }
    }

    private fun assertSameContents(want: TreeSource, got: TreeSource, what: String) {
        assertEquals(dump(want), dump(got), what)
        assertEquals(emptyList(), got.checkStorage(), what)
    }

    private fun row(rnd: Random): Row = when (rnd.nextInt(10)) {
        0 -> emptyList()
        in 1..7 -> listOf(int(rnd.nextLong()), text("x".repeat(rnd.nextInt(40))))
        else -> listOf(text("本文".repeat(rnd.nextInt(20, 400))))
    }

    private fun randomOps(seed: Int, pageSize: Int, encode: Boolean) {
        val rnd = Random(seed)
        val engine = PagedEngine.create(MemoryPageStore(pageSize, encode))
        var model = StoreState.initial()
        val held = ArrayList<Pair<PagedState, StoreState>>()
        repeat(120) { txNo ->
            val base = engine.acquire()
            val w = engine.begin(base)
            val m = StoreWriter(model)
            var mark: Pair<WriteTransaction.Mark, WriteTransaction.Mark>? = null
            var frozen: Pair<TreeSource, TreeSource>? = null
            repeat(rnd.nextInt(0, 40)) {
                val ids = m.treeIds().toList()
                val id = ids.random(rnd)
                val key: Key = listOf(text("k" + rnd.nextInt(60)), int(rnd.nextLong(0, 5)))
                when (rnd.nextInt(24)) {
                    0, 1 -> {
                        val n = w.nextTreeId()
                        assertEquals(m.nextTreeId(), n)
                        val dirs = List(rnd.nextInt(3)) { rnd.nextBoolean() }
                        w.createTree(n, dirs); m.createTree(n, dirs)
                    }
                    2 -> if (id != schema) { w.dropTree(id); m.dropTree(id) }
                    3 -> { val c = rnd.nextLong(); w.setCounter(id, c); m.setCounter(id, c) }
                    4 -> mark = w.mark() to m.mark()
                    5 -> mark?.let { (a, b) -> w.rollbackTo(a); m.rollbackTo(b) }
                    6 -> frozen = w.view() to m.view()
                    in 7..12 -> { w.delete(id, key); m.delete(id, key) }
                    else -> { val r = row(rnd); w.put(id, key, r); m.put(id, key, r) }
                }
            }
            frozen?.let { (a, b) -> assertSameContents(b, a, "frozen view, seed $seed tx $txNo") }
            assertSameContents(m, w, "in the transaction, seed $seed tx $txNo")
            if (rnd.nextInt(4) != 0) {
                engine.commit(w)
                if (!w.isEmpty) model = StateBuilder(m.state).build(model.seq + 1)
                assertEquals(model.seq, engine.currentSeq())
            }
            engine.release(base)
            val now = engine.acquire()
            assertSameContents(model, now, "after, seed $seed tx $txNo")
            if (rnd.nextInt(10) == 0) held += now to model else engine.release(now)
        }
        // Snapshots taken along the way still read their own state.
        for ((s, want) in held) { assertSameContents(want, s, "old snapshot"); engine.release(s) }
        assertEquals(0, engine.openSnapshots())
    }

    // One test per seed: together they come close to the time limit of a test on Node.
    @Test
    fun matchesTheModelOnSmallPages1() = randomOps(1, 512, encode = true)

    @Test
    fun matchesTheModelOnSmallPages2() = randomOps(2, 512, encode = true)

    @Test
    fun matchesTheModelOnSmallPages3() = randomOps(3, 512, encode = true)

    @Test
    fun matchesTheModelOnSmallPages4() = randomOps(4, 512, encode = true)

    @Test
    fun matchesTheModelWithoutEncoding() = randomOps(5, 4096, encode = false)

    private fun <T> PagedEngine.write(block: (PagedWriter) -> T): T {
        val s = acquire()
        try {
            val w = begin(s)
            return block(w).also { commit(w) }
        } finally {
            release(s)
        }
    }

    @Test
    fun versionsChangeExactlyWithTheContents() {
        val e = PagedEngine.create(MemoryPageStore())
        fun version(id: Int): Any { val s = e.acquire(); return s.tree(id).version.also { e.release(s) } }
        e.write { it.createTree(2, emptyList()) }
        val v1 = version(schema)
        val t1 = version(2)
        e.write { it.put(2, listOf(int(1)), emptyList()) }
        assertSame(v1, version(schema))
        assertNotSame(t1, version(2))
        val t2 = version(2)
        e.write { w ->
            val m = w.mark()
            w.put(schema, listOf(int(1)), emptyList())
            assertNotSame(v1, w.tree(schema).version)
            w.rollbackTo(m)
            assertSame(v1, w.tree(schema).version)
            w.delete(2, listOf(int(99)))
            w.setCounter(2, 7)
        }
        assertSame(t2, version(2))
        // Also after further writes and the commit, the rolled-back version is gone.
        assertSame(v1, version(schema))
        // A tree made again under the same number is another tree.
        e.write { it.dropTree(2); it.createTree(2, emptyList()) }
        assertNotSame(t2, version(2))
    }

    @Test
    fun freedPagesAreUsedAgain() {
        val e = PagedEngine.create(MemoryPageStore(512))
        fun pageCount(): Int { val s = e.acquire(); return s.header.pageCount.also { e.release(s) } }
        fun fill() = e.write { w ->
            w.createTree(2, emptyList())
            // Enough pages that the free list itself takes several pages.
            for (i in 1..1500L) w.put(2, listOf(int(i)), listOf(text("row $i ".repeat(10))))
        }
        fill()
        val full = pageCount()
        assertTrue(full > 3 * PageGeometry(512).freeListCapacity, "$full pages")
        repeat(3) {
            e.write { it.dropTree(2) }
            val s = e.acquire()
            assertEquals(emptyList(), s.checkStorage())
            e.release(s)
            fill()
            assertEquals(full, pageCount())
        }
    }

    @Test
    fun aFailedCommitChangesNothing() {
        var fail = false
        val memory = MemoryPageStore()
        val e = PagedEngine.create(object : PageStore by memory {
            override fun commit(header: FileHeader, changed: PersistentSortedMap<Int, Page>): PageSource =
                if (fail) throw DbIoException("injected") else memory.commit(header, changed)
        })
        e.write { it.put(schema, listOf(int(1)), emptyList()) }
        fail = true
        assertFailsWith<DbIoException> { e.write { it.put(schema, listOf(int(2)), emptyList()) } }
        fail = false
        assertEquals(1, e.currentSeq())
        val s = e.acquire()
        assertEquals(1, s.tree(schema).count())
        e.release(s)
    }

    /** The pages of a DB file as bytes. */
    private class Image(val bytes: ByteArray, override val geometry: PageGeometry) : PageSource {
        override fun page(pageNo: Int): Page =
            PageCodec.decode(bytes.copyOfRange(pageNo * geometry.pageSize, (pageNo + 1) * geometry.pageSize), pageNo)
    }

    @Test
    fun aSnapshotIsACompleteFileWithoutDeletedText() {
        val db = Database.inMemory()
        val secret = "消した日記"
        db.withConnection { c ->
            c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, body TEXT)")
            c.execute("INSERT INTO t VALUES (1, ?), (2, 'kept')", secret.repeat(5000))
            c.execute("DELETE FROM t WHERE id = 1")
        }
        val bytes = db.snapshotBytes()
        assertFalse(secret in bytes.decodeToString())
        val header = FileHeader.decode(bytes)
        assertEquals(header.pageCount * header.pageSize, bytes.size)
        assertEquals(3, header.seq)
        val state = PagedState(Image(bytes, PageGeometry(header.pageSize)), header, PersistentSortedMap.empty())
        assertEquals(emptyList(), state.checkStorage())
        assertEquals(listOf<Row>(listOf(int(2), text("kept"))), state.tree(2).map { it.value })
        for (at in listOf(0, 9, 20, 4000)) {
            val bad = bytes.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertFailsWith<DbCorruptException> { FileHeader.decode(bad) }
        }
    }

    @Test
    fun checkStorageFindsLostAndSharedPages() {
        val e = PagedEngine.create(MemoryPageStore())
        e.write { it.createTree(2, emptyList()); it.put(2, listOf(int(1)), listOf(text("本文".repeat(5000)))) }
        val s = e.acquire()
        assertEquals(emptyList(), s.checkStorage())
        val h = s.header
        fun damaged(pageCount: Int = h.pageCount, freeList: Int = h.freeList, extra: Map<Int, Page> = emptyMap()): List<String> {
            val pages = object : PageSource {
                override val geometry = s.pages.geometry
                override fun page(pageNo: Int) = extra[pageNo] ?: s.pages.page(pageNo)
            }
            return PagedState(pages, FileHeader(h.pageSize, pageCount, freeList, h.directory, h.seq), s.versions).checkStorage()
        }
        assertTrue(damaged(pageCount = h.pageCount + 1).any { "page ${h.pageCount} is not used" in it })
        assertTrue(damaged(pageCount = h.pageCount - 1).any { "past the end" in it })
        val free = h.pageCount
        assertEquals(emptyList(), damaged(free + 1, free, mapOf(free to FreeListPage(0, emptyList()))))
        assertTrue(damaged(free + 1, free, mapOf(free to FreeListPage(0, listOf(3)))).any { "page 3 is used by" in it })
        assertTrue(damaged(free + 1, free, mapOf(free to FreeListPage(free, emptyList()))).any { "free list is broken" in it })
        e.release(s)
    }

    /** The catalog is cached by the schema tree's version: a rolled-back schema must not come back. */
    @Test
    fun aRolledBackSchemaIsNotServedFromTheCache() {
        Database.inMemory().withConnection { c ->
            c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
            c.execute("INSERT INTO t VALUES (1, 'a')")
            c.execute("BEGIN")
            c.execute("ALTER TABLE t ADD COLUMN w INTEGER DEFAULT 7")
            assertEquals(3, c.queryList("SELECT * FROM t").single().size)
            c.execute("ROLLBACK")
            assertEquals(2, c.queryList("SELECT * FROM t").single().size)
            c.execute("INSERT INTO t VALUES (2, 'b')")
            assertEquals(2, c.queryList("SELECT * FROM t WHERE id = 2").single().size)
        }
    }

    @Test
    fun aKeyOverTheLimitUndoesTheStatementOnly() {
        Database.inMemory(DatabaseOptions()).withConnection { c ->
            c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
            c.execute("CREATE INDEX t_v ON t (v)")
            c.execute("BEGIN")
            c.execute("INSERT INTO t VALUES (1, 'a')")
            val e = assertFailsWith<SqlExecutionException> { c.execute("INSERT INTO t VALUES (2, 'b'), (3, ?)", "x".repeat(1000)) }
            assertTrue("key too large" in e.message!!)
            c.execute("COMMIT")
            assertEquals(listOf(listOf<SqlValue>(int(1), text("a"))), c.queryList("SELECT * FROM t"))
            assertEquals(listOf(listOf<SqlValue>(text("ok"))), c.queryList("PRAGMA integrity_check"))
        }
    }

    @Test
    fun treesThatDoNotMatchTheSchemaAreFound() {
        val table = 2
        val index = 3
        fun problems(change: (WriteTransaction) -> Unit): List<String> {
            val e = PagedEngine.create(MemoryPageStore())
            return Database(e, DatabaseOptions()).use { db ->
                db.withConnection { c ->
                    c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                    c.execute("CREATE INDEX t_v ON t (v DESC)")
                }
                e.write { assertEquals(setOf(1, table, index), it.treeIds()); change(it) }
                db.withConnection { c -> c.queryList("PRAGMA integrity_check").map { (it[0] as SqlValue.Text).value } }
            }
        }
        assertEquals(listOf("ok"), problems { it.setCounter(table, 5) })
        assertEquals(listOf("tree 4 belongs to no table or index"), problems { it.createTree(4, emptyList()) })
        assertEquals(listOf("the data of t_v is missing from the database file"), problems { it.dropTree(index) })
        assertEquals(listOf("t_v: its data is sorted in another direction"), problems { it.dropTree(index); it.createTree(index, listOf(false)) })
    }

    @Test
    fun countingRowsDoesNotReadTheLongOnes() {
        val memory = MemoryPageStore()
        var overflowReads = 0
        fun counting(s: PageSource) = object : PageSource {
            override val geometry get() = s.geometry
            override fun page(pageNo: Int): Page = s.page(pageNo).also { if (it is OverflowPage) overflowReads++ }
        }
        val pages = object : PageStore by memory {
            override fun commit(header: FileHeader, changed: PersistentSortedMap<Int, Page>): PageSource = counting(memory.commit(header, changed))
        }
        Database(PagedEngine.create(pages), DatabaseOptions()).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, body TEXT)")
                repeat(300) { c.execute("INSERT INTO t (body) VALUES (?)", "本文".repeat(3000)) }
                fun count(sql: String) = (c.queryList(sql).single().single() as SqlValue.Int).value
                overflowReads = 0
                assertEquals(300, count("SELECT COUNT(*) FROM t"))
                assertEquals(0, overflowReads)
                assertEquals(299, count("SELECT COUNT(*) FROM t WHERE id > 1"))
                assertEquals(0, count("SELECT COUNT(*) FROM t WHERE body = 'x'"))
                assertTrue(overflowReads > 300)
            }
        }
    }
}
