package diary.lib.db

import diary.lib.db.btree.PageGeometry
import diary.lib.db.storage.WalPageStore
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Storage v2 on real files (PLAN.md 2.3, "M8 の設計"). Power loss at every step is in `WalPageStoreTest`. */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class PagedFileDatabaseTest {
    private val dir: Path = createTempDirectory("dbtest2")
    private val path: Path = dir.resolve("diary.db")
    private val wal: Path get() = dir.resolve("diary.db-wal")
    private val frame = WalPageStore.FRAME_HEADER + PageGeometry.DEFAULT_PAGE_SIZE
    private val noCheckpoint = DatabaseOptions(checkpointWalBytes = Long.MAX_VALUE)

    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun count(db: Database): Long = db.withConnection { (it.queryList("SELECT COUNT(*) FROM t")[0][0] as SqlValue.Int).value }

    private fun ok(db: Database) = db.withConnection { c ->
        assertEquals(listOf(listOf<SqlValue>(SqlValue.Text("ok"))), c.queryList("PRAGMA integrity_check"))
    }

    private fun crashCopy(name: String, walBytes: ByteArray? = null, from: Path = path): Path {
        val d = Files.createDirectory(dir.resolve(name))
        Files.copy(from, d.resolve("diary.db"))
        d.resolve("diary.db-wal").writeBytes(walBytes ?: from.resolveSibling("diary.db-wal").readBytes())
        return d.resolve("diary.db")
    }

    @Test
    fun dataSurvivesCloseAndReopen() {
        val long = "日記の本文。".repeat(3000)
        Database.openPaged(path).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, v TEXT)")
                c.execute("CREATE UNIQUE INDEX t_id ON t (id DESC)")
                c.execute("INSERT INTO t (v) VALUES (?), ('b')", long)
                c.execute("DELETE FROM t WHERE v = 'b'")
            }
        }
        assertEquals(WalPageStore.WAL_HEADER.toLong(), wal.fileSize(), "closing folds the WAL into the DB file")
        Database.openPaged(path, DatabaseOptions(bufferPoolPages = 1)).use { db ->
            db.withConnection { c ->
                assertEquals(long, (c.queryList("SELECT v FROM t").single().single() as SqlValue.Text).value)
                assertEquals(3, c.execute("INSERT INTO t (v) VALUES ('c')").lastInsertRowid)
            }
            ok(db)
            assertEquals(0, db.openSnapshots())
        }
    }

    @Test
    fun aTornOrDamagedLastCommitIsDropped() {
        Database.openPaged(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                for (i in 1..5) c.execute("INSERT INTO t (v) VALUES (?)", "row $i")
                val before = wal.fileSize().toInt()
                c.execute("INSERT INTO t (v) VALUES ('last'), ('one')")
                val full = wal.readBytes()
                assertTrue(full.size >= before + 2 * frame)
                val cuts = (before..full.size step 97) + (before..full.size step frame).flatMap { listOf(it - 1, it, it + 1, it + 19, it + 20) }
                for (cut in cuts.filter { it in before..full.size }.toSet()) {
                    val copy = crashCopy("cut$cut", full.copyOf(cut))
                    val want = if (cut == full.size) 7L else 5L
                    Database.openPaged(copy).use { d ->
                        assertEquals(want, count(d), "cut at $cut")
                        d.withConnection { it.execute("INSERT INTO t (v) VALUES ('after')") }
                    }
                    Database.openPaged(copy).use { d -> assertEquals(want + 1, count(d)); ok(d) }
                }
                val flips = (before until full.size step 131) + (before until full.size step frame).flatMap { it until it + 20 }
                for (i in flips.toSet()) {
                    val bad = full.copyOf().also { it[i] = (it[i].toInt() xor 0x10).toByte() }
                    Database.openPaged(crashCopy("flip$i", bad)).use { d -> assertEquals(5, count(d), "flip at $i") }
                }
            }
        }
    }

    @Test
    fun onlyChangedPagesAreWritten() {
        Database.openPaged(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                c.transaction { repeat(3000) { c.execute("INSERT INTO t (v) VALUES (?)", "x".repeat(500)) } }
                val before = wal.fileSize()
                c.execute("UPDATE t SET v = 'changed' WHERE id = 1500")
                assertEquals(2L * frame, wal.fileSize() - before, "the leaf and the header page")
            }
        }
        assertTrue(path.fileSize() > 1_500_000)
    }

    @Test
    fun deletedTextIsGoneFromTheFiles() {
        val short = "秘密の短い日記"
        val long = "秘密の長い日記。"
        Database.openPaged(path).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                c.execute("INSERT INTO t VALUES (1, ?), (2, ?), (3, 'kept')", short, long.repeat(2000))
            }
        }
        assertTrue(short in path.readBytes().decodeToString() && long in path.readBytes().decodeToString())
        Database.openPaged(path).use { db -> db.withConnection { it.execute("DELETE FROM t WHERE id < 3") } }
        for (f in listOf(path, wal)) {
            val s = f.readBytes().decodeToString()
            assertFalse(short in s || "長い日記" in s, "$f")
        }
        assertTrue("kept" in path.readBytes().decodeToString())
    }

    @Test
    fun theDatabaseIsLockedAndForItsOwnerOnly() {
        fun perms(p: Path) = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
        Database.openPaged(path).use {
            assertFailsWith<DbLockedException> { Database.openPaged(path) }
            assertFailsWith<DbLockedException> { Database.open(path) }
            assertEquals("rw-------", perms(path))
            assertEquals("rw-------", perms(wal))
        }
        Database.openPaged(path).close()
    }

    @Test
    fun filesOfOtherFormatsAreRefusedAndReleased() {
        path.writeBytes("SQLite format 3\u0000".encodeToByteArray() + ByteArray(100))
        assertFailsWith<SqliteFileException> { Database.openPaged(path) }
        assertFalse(wal.exists())
        path.writeBytes("hello".encodeToByteArray())
        repeat(2) { assertFailsWith<DbCorruptException> { Database.openPaged(path) } }
        Files.delete(path)
        Files.delete(wal)
        // v1 until the migration exists: refused, and left as it is.
        Database.open(path).close()
        val v1 = path.readBytes() to wal.readBytes()
        assertFailsWith<DbCorruptException> { Database.openPaged(path) }
        assertTrue(v1.first.contentEquals(path.readBytes()) && v1.second.contentEquals(wal.readBytes()))
        Database.open(path).close()
        // And v2 files by v1.
        Files.delete(path)
        Files.delete(wal)
        Database.openPaged(path, noCheckpoint).use { db ->
            db.withConnection { it.execute("CREATE TABLE t (v INTEGER)") }
            val orphan = crashCopy("orphan")
            assertFailsWith<DbCorruptException> { Database.open(orphan) }
            Files.delete(orphan)
            assertFailsWith<DbCorruptException> { Database.openPaged(orphan) }
        }
    }

    @Test
    fun closeGivesUpOnAWriterThatDoesNotFinish() {
        val db = Database.openPaged(path, DatabaseOptions(busyTimeoutMillis = 200))
        db.withConnection { it.execute("CREATE TABLE t (v INTEGER)"); it.execute("INSERT INTO t VALUES (1)") }
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        val writer = Thread {
            try {
                db.withConnection { c -> c.transaction { c.execute("INSERT INTO t VALUES (2)"); inside.countDown(); release.await() } }
            } catch (e: Throwable) {
                failure.set(e)
            }
        }.apply { start() }
        inside.await()
        db.close()
        release.countDown()
        writer.join()
        assertTrue(failure.get() is DbClosedException, "the late commit fails: ${failure.get()}")
        Database.openPaged(path).use { assertEquals(1, count(it)); ok(it) }
    }

    /** Each transaction moves an amount between rows, so every consistent state has the same sum. */
    @Test
    fun readersSeeConsistentStatesWhileCommitsAndCheckpointsRun() {
        val rows = 300
        Database.openPaged(path, DatabaseOptions(checkpointWalBytes = 60_000, bufferPoolPages = 8)).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, n INTEGER NOT NULL, pad TEXT)")
                c.transaction { for (i in 1..rows) c.execute("INSERT INTO t VALUES (?, 100, ?)", i, "p".repeat(300)) }
            }
            val stop = AtomicBoolean(false)
            val failure = AtomicReference<Throwable>()
            val reads = java.util.concurrent.atomic.AtomicInteger()
            fun worker(block: (Connection) -> Unit) = Thread {
                try {
                    db.withConnection { c -> while (!stop.get()) block(c) }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                    stop.set(true)
                }
            }.apply { start() }
            fun sum(c: Connection): Long = c.query("SELECT n FROM t").use { r -> var s = 0L; while (r.next()) s += r.getLong(0)!!; s }
            // With pauses: while reads always overlap, some old state is always in use and no checkpoint can run.
            val readers = List(3) { worker { c -> assertEquals(rows * 100L, sum(c)); reads.incrementAndGet(); Thread.sleep(15) } } +
                // Two reads in one transaction see the same state.
                worker { c ->
                    c.execute("BEGIN")
                    val a = c.queryList("SELECT id, n FROM t WHERE id < 50")
                    Thread.sleep(3)
                    assertEquals(a, c.queryList("SELECT id, n FROM t WHERE id < 50"))
                    c.execute("COMMIT")
                    Thread.sleep(15)
                }
            val rnd = Random(1)
            var smallest = Long.MAX_VALUE
            var last = 0L
            db.withConnection { c ->
                val end = System.nanoTime() + 3_000_000_000
                while (System.nanoTime() < end && !stop.get()) {
                    c.transaction {
                        val k = rnd.nextInt(1, 50)
                        c.execute("UPDATE t SET n = n - ? WHERE id = ?", k, rnd.nextInt(1, rows + 1))
                        c.execute("UPDATE t SET n = n + ? WHERE id = ?", k, rnd.nextInt(1, rows + 1))
                    }
                    val size = wal.fileSize()
                    if (size < last) smallest = minOf(smallest, size)
                    last = size
                }
            }
            stop.set(true)
            readers.forEach { it.join() }
            failure.get()?.let { throw AssertionError("a reader failed", it) }
            assertTrue(reads.get() > 20, "${reads.get()} reads")
            assertEquals(WalPageStore.WAL_HEADER.toLong(), smallest, "checkpoints ran in between")
            assertEquals(0, db.openSnapshots())
            ok(db)
        }
        Database.openPaged(path).use { ok(it); assertEquals(rows.toLong(), count(it)) }
    }

    @Test
    fun randomSqlMatchesStorageV1AcrossCrashes() {
        val rnd = Random(2027)
        var at = path
        val options = DatabaseOptions(checkpointWalBytes = 100_000, bufferPoolPages = 20)
        var db = Database.openPaged(at, options)
        Files.createDirectory(dir.resolve("v1"))
        Database.open(dir.resolve("v1/diary.db")).use { model ->
            fun both(sql: String, vararg p: Any?) {
                val a = runCatching { model.withConnection { it.execute(sql, *p).rowsAffected } }
                val b = runCatching { db.withConnection { it.execute(sql, *p).rowsAffected } }
                assertEquals(a.getOrNull(), b.getOrNull(), sql)
                assertEquals(a.exceptionOrNull()?.message, b.exceptionOrNull()?.message, sql)
            }
            fun compare() {
                for (q in listOf("SELECT * FROM t ORDER BY id", "SELECT id FROM t ORDER BY v DESC, id", "SELECT * FROM kid ORDER BY id")) {
                    assertEquals(model.withConnection { it.queryList(q) }, db.withConnection { it.queryList(q) }, q)
                }
                ok(db)
            }
            both("CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, v TEXT UNIQUE, body TEXT)")
            both("CREATE INDEX t_v ON t (v DESC)")
            both("CREATE TABLE kid (id INTEGER PRIMARY KEY, t INTEGER NOT NULL REFERENCES t (id) ON DELETE CASCADE)")
            for (step in 0 until 500) {
                val id = rnd.nextInt(1, 150)
                when (rnd.nextInt(8)) {
                    0, 1, 2 -> both("INSERT INTO t (v, body) VALUES (?, ?)", "v${rnd.nextInt(400)}", "本文".repeat(rnd.nextInt(0, 2500)))
                    3 -> both("UPDATE t SET body = ? WHERE id = ?", "x".repeat(rnd.nextInt(0, 9000)), id)
                    4 -> both("UPDATE t SET v = ? WHERE id = ?", "v${rnd.nextInt(400)}", id)
                    5 -> both("DELETE FROM t WHERE id = ?", id)
                    else -> both("INSERT INTO kid (t) VALUES (?)", id)
                }
                when (rnd.nextInt(50)) {
                    0 -> { val copy = crashCopy("s$step", from = at); db.close(); at = copy; db = Database.openPaged(at, options); compare() }
                    1 -> { db.close(); db = Database.openPaged(at, options); compare() }
                }
            }
            compare()
            db.close()
        }
    }
}
