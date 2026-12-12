package diary.lib.db

import java.nio.file.Files
import java.nio.file.Path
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

/**
 * Storage v1 on disk (PLAN.md 2.3): reopening, WAL replay, torn writes, checkpoints interrupted at
 * each step, the lock, and refusing files that are not ours.
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class FileDatabaseTest {
    private val dir: Path = createTempDirectory("dbtest")
    private val path: Path = dir.resolve("diary.db")
    private val wal: Path get() = dir.resolve("diary.db-wal")

    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun count(db: Database, table: String = "t"): Long =
        db.withConnection { (it.queryList("SELECT COUNT(*) FROM $table")[0][0] as SqlValue.Int).value }

    private fun ok(db: Database) = db.withConnection { c ->
        assertEquals(listOf(listOf<SqlValue>(SqlValue.Text("ok"))), c.queryList("PRAGMA integrity_check"))
    }

    /** Copies the files as a crash would leave them: everything fsynced so far, nothing more. */
    private fun crashCopy(name: String, walBytes: ByteArray? = null, from: Path = path): Path {
        val d = dir.resolve(name)
        Files.createDirectory(d)
        Files.copy(from, d.resolve("diary.db"))
        d.resolve("diary.db-wal").writeBytes(walBytes ?: from.resolveSibling("diary.db-wal").readBytes())
        return d.resolve("diary.db")
    }

    private val noCheckpoint = DatabaseOptions(checkpointWalBytes = Long.MAX_VALUE)

    @Test
    fun dataSurvivesCloseAndReopen() {
        Database.open(path).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, v TEXT UNIQUE)")
                c.execute("INSERT INTO t (v) VALUES ('a'), ('b')")
                c.execute("DELETE FROM t WHERE v = 'b'")
            }
        }
        assertEquals(8L, wal.fileSize(), "closing folds the WAL into the snapshot")
        Database.open(path).use { db ->
            assertEquals(1, count(db))
            db.withConnection { c ->
                // The AUTOINCREMENT counter survived too.
                assertEquals(3, c.execute("INSERT INTO t (v) VALUES ('c')").lastInsertRowid)
                assertFailsWith<ConstraintException> { c.execute("INSERT INTO t (v) VALUES ('a')") }
            }
            ok(db)
        }
    }

    @Test
    fun commitsAreReplayedFromTheWalAfterACrash() {
        Database.open(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (v INTEGER)")
                for (i in 1..20) c.execute("INSERT INTO t VALUES (?)", i)
            }
            val copy = crashCopy("crash")
            Database.open(copy).use { assertEquals(20, count(it)); ok(it) }
        }
    }

    @Test
    fun aTornLastCommitIsDroppedAtEveryCutPoint() {
        Database.open(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
                c.execute("CREATE INDEX t_v ON t (v)")
                for (i in 1..5) c.execute("INSERT INTO t (v) VALUES (?)", "row $i")
                val before = wal.fileSize()
                c.execute("INSERT INTO t (v) VALUES ('last'), ('one')")
                val full = wal.readBytes()
                for (cut in before.toInt()..full.size) {
                    val copy = crashCopy("cut$cut", full.copyOf(cut))
                    Database.open(copy).use { d ->
                        assertEquals(if (cut == full.size) 7 else 5, count(d), "cut at $cut")
                        ok(d)
                    }
                    // The torn bytes were cut off, so the WAL is clean for the next commit.
                    Database.open(copy).use { d -> d.withConnection { it.execute("INSERT INTO t (v) VALUES ('after')") } }
                    Database.open(copy).use { d -> assertEquals(if (cut == full.size) 8 else 6, count(d)) }
                }
            }
        }
    }

    @Test
    fun aCorruptedLastCommitIsDropped() {
        Database.open(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (v INTEGER)")
                c.execute("INSERT INTO t VALUES (1)")
                val before = wal.fileSize().toInt()
                c.execute("INSERT INTO t VALUES (2)")
                val bytes = wal.readBytes()
                for (i in before until bytes.size) {
                    val bad = bytes.copyOf()
                    bad[i] = (bad[i].toInt() xor 0x01).toByte()
                    Database.open(crashCopy("flip$i", bad)).use { d -> assertEquals(1, count(d), "flip at $i") }
                }
            }
        }
    }

    @Test
    fun aCheckpointInterruptedAtAnyStepRecovers() {
        val walBefore: ByteArray
        Database.open(path, noCheckpoint).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (v INTEGER)")
                for (i in 1..10) c.execute("INSERT INTO t VALUES (?)", i)
            }
            walBefore = wal.readBytes()
        }
        // close() wrote the new snapshot and emptied the WAL. Crash between the two steps: new snapshot, old WAL.
        Database.open(crashCopy("between", walBefore)).use { assertEquals(10, count(it)); ok(it) }
        // Crash while writing the temp file: it is ignored and removed.
        val d = crashCopy("tmp")
        d.resolveSibling("diary.db-tmp").writeBytes(byteArrayOf(1, 2, 3))
        Database.open(d).use { assertEquals(10, count(it)) }
        assertFalse(d.resolveSibling("diary.db-tmp").exists())
        // Crash while emptying the WAL (truncated, header not yet written).
        Database.open(crashCopy("reset", ByteArray(0))).use { assertEquals(10, count(it)) }
        Database.open(crashCopy("reset2", "PDKT".encodeToByteArray())).use { assertEquals(10, count(it)) }
    }

    @Test
    fun checkpointsHappenWhenTheWalGrows() {
        Database.open(path, DatabaseOptions(checkpointWalBytes = 2_000)).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (v TEXT)")
                repeat(100) { c.execute("INSERT INTO t VALUES (?)", "x".repeat(50)) }
            }
            assertTrue(wal.fileSize() < 2_000)
            Database.open(crashCopy("c")).use { assertEquals(100, count(it)) }
        }
    }

    /** True if another process can take the lock on [walFile] (it runs a one-file Java program). */
    private fun lockableFromAnotherProcess(walFile: Path): Boolean {
        val probe = dir.resolve("LockProbe.java")
        probe.writeBytes(
            """
            import java.nio.channels.FileChannel;
            import java.nio.file.*;
            public class LockProbe {
                public static void main(String[] a) throws Exception {
                    try (FileChannel c = FileChannel.open(Path.of(a[0]), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                        System.exit(c.tryLock() != null ? 0 : 3);
                    }
                }
            }
            """.trimIndent().encodeToByteArray(),
        )
        val java = ProcessHandle.current().info().command().orElse("java")
        val p = ProcessBuilder(java, probe.toString(), walFile.toString()).inheritIO().start()
        return when (val code = p.waitFor()) {
            0 -> true
            3 -> false
            else -> error("lock probe failed with exit code $code")
        }
    }

    @Test
    fun theDatabaseIsLockedWhileOpen() {
        Database.open(path).use {
            assertFailsWith<DbLockedException> { Database.open(path) }
            // The same file through another path (a symbolic link to the directory) is the same DB.
            val link = Files.createSymbolicLink(dir.resolve("link"), dir)
            assertFailsWith<DbLockedException> { Database.open(link.resolve("diary.db")) }
            assertFailsWith<DbLockedException> { Database.open(dir.resolve("./diary.db")) }
            // The failed attempts must not have released the lock (POSIX locks are dropped when the
            // process closes any descriptor of the file).
            assertFalse(lockableFromAnotherProcess(wal), "another process could take the lock")
        }
        assertTrue(lockableFromAnotherProcess(wal), "closing releases the lock")
        Database.open(path).close()
    }

    @Test
    fun closeWaitsForATransactionThatIsWriting() {
        val db = Database.open(path)
        db.withConnection { it.execute("CREATE TABLE t (v INTEGER)") }
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val writer = Thread {
            db.withConnection { c ->
                c.transaction {
                    c.execute("INSERT INTO t VALUES (1)")
                    inside.countDown()
                    release.await()
                }
            }
        }.apply { start() }
        inside.await()
        val closer = Thread { db.close() }.apply { start() }
        closer.join(300)
        assertTrue(closer.isAlive, "close waits for the writer")
        release.countDown()
        writer.join()
        closer.join()
        Database.open(path).use { assertEquals(1, count(it)); ok(it) }
    }

    @Test
    fun closeGivesUpOnAWriterThatDoesNotFinish() {
        val db = Database.open(path, DatabaseOptions(busyTimeoutMillis = 200))
        db.withConnection { it.execute("CREATE TABLE t (v INTEGER)"); it.execute("INSERT INTO t VALUES (1)") }
        val inside = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        var failure: Throwable? = null
        val writer = Thread {
            db.withConnection { c ->
                try {
                    c.transaction {
                        c.execute("INSERT INTO t VALUES (2)")
                        inside.countDown()
                        release.await()
                    }
                } catch (e: Throwable) {
                    failure = e
                }
            }
        }.apply { start() }
        inside.await()
        db.close() // returns after the timeout, without a final snapshot
        release.countDown()
        writer.join()
        assertTrue(failure is DbClosedException, "the late commit fails: $failure")
        Database.open(path).use { assertEquals(1, count(it)); ok(it) }
    }

    @Test
    fun aFailedWalResetDoesNotBreakTheNextOpen() {
        Database.open(path, DatabaseOptions(checkpointWalBytes = 300)).use { db ->
            db.withConnection { c ->
                c.execute("CREATE TABLE t (v TEXT)")
                FilePersistence.failWalHeaderWriteForTest = true
                try {
                    // Each checkpoint writes the snapshot, empties the WAL and then fails.
                    repeat(30) { c.execute("INSERT INTO t VALUES (?)", "x".repeat(40)) }
                } finally {
                    FilePersistence.failWalHeaderWriteForTest = false
                }
                c.execute("INSERT INTO t VALUES ('last')")
            }
            Database.open(crashCopy("reset")).use { assertEquals(31, count(it)); ok(it) }
        }
    }

    @Test
    fun anSqliteFileIsRefusedUntouched() {
        val sqlite = "SQLite format 3\u0000".encodeToByteArray() + ByteArray(100)
        path.writeBytes(sqlite)
        assertFailsWith<SqliteFileException> { Database.open(path) }
        assertFalse(wal.exists(), "nothing was created next to it")
        assertTrue(path.readBytes().contentEquals(sqlite))
    }

    @Test
    fun foreignAndDamagedFilesAreRefused() {
        path.writeBytes("hello".encodeToByteArray())
        assertFailsWith<DbCorruptException> { Database.open(path) }
        Files.delete(path)
        Files.delete(wal)

        Database.open(path).use { db -> db.withConnection { it.execute("CREATE TABLE t (v INTEGER)") } }
        val bytes = path.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0x40).toByte()
        path.writeBytes(bytes)
        assertFailsWith<DbCorruptException> { Database.open(path) }
    }

    @Test
    fun aWalWithoutItsDatabaseFileIsAnError() {
        Database.open(path, noCheckpoint).use { db ->
            db.withConnection { it.execute("CREATE TABLE t (v INTEGER)") }
            val d = crashCopy("orphan")
            Files.delete(d)
            assertFailsWith<DbCorruptException> { Database.open(d) }
        }
    }

    @Test
    fun aMissingDirectoryIsAnError() {
        assertFailsWith<DbIoException> { Database.open(dir.resolve("no/such/dir/x.db")) }
    }

    /**
     * Random writes checked against a simple model, with crash copies, reopens and checkpoints in
     * between (PLAN.md 2.3: model-based testing of the storage).
     */
    @Test
    fun randomWorkloadMatchesAModelAcrossCrashes() {
        val rnd = Random(2026)
        val model = HashMap<Long, String>()
        var current = path
        var db = Database.open(current, DatabaseOptions(checkpointWalBytes = 3_000))
        db.withConnection { it.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT NOT NULL)"); it.execute("CREATE INDEX t_v ON t (v)") }
        fun check(d: Database) {
            val rows = d.withConnection { c -> c.queryList("SELECT id, v FROM t ORDER BY id") }
            assertEquals(model.keys.sorted(), rows.map { (it[0] as SqlValue.Int).value })
            assertEquals(model.keys.sorted().map { model[it] }, rows.map { (it[1] as SqlValue.Text).value })
            ok(d)
        }
        for (step in 0 until 400) {
            db.withConnection { c ->
                val id = rnd.nextLong(1, 60)
                when (rnd.nextInt(4)) {
                    0, 1 -> {
                        val v = "v${rnd.nextInt(1000)}" + "é".repeat(rnd.nextInt(3))
                        if (id in model) c.execute("UPDATE t SET v = ? WHERE id = ?", v, id)
                        else c.execute("INSERT INTO t (id, v) VALUES (?, ?)", id, v)
                        model[id] = v
                    }
                    2 -> { c.execute("DELETE FROM t WHERE id = ?", id); model.remove(id) }
                    else -> {
                        // A transaction that is sometimes rolled back.
                        val commit = rnd.nextBoolean()
                        try {
                            c.transaction {
                                c.execute("INSERT INTO t (id, v) VALUES (?, 'tx')", 1000 + step)
                                c.execute("UPDATE t SET v = v || '!' WHERE id = ?", id)
                                check(commit) { "roll back" }
                            }
                            model[1000L + step] = "tx"
                            model[id]?.let { model[id] = "$it!" }
                        } catch (_: IllegalStateException) {
                        }
                    }
                }
            }
            when (rnd.nextInt(40)) {
                0 -> { // crash: continue from a copy of the files
                    val copy = crashCopy("step$step", from = current)
                    db.close()
                    current = copy
                    db = Database.open(current, DatabaseOptions(checkpointWalBytes = 3_000))
                    check(db)
                }
                1 -> { db.close(); db = Database.open(current, DatabaseOptions(checkpointWalBytes = 3_000)); check(db) }
            }
        }
        check(db)
        db.close()
    }

    @Test
    fun theFilesAreForTheirOwnerOnly() {
        // The DB holds the diary and the login secrets: other users of the Mac must not read it.
        fun perms(p: Path) = java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(p))
        Database.open(path).use { db -> db.withConnection { it.execute("CREATE TABLE t (id INTEGER PRIMARY KEY)") } }
        assertEquals("rw-------", perms(path))
        assertEquals("rw-------", perms(wal))
        // Files from before (made with the default umask) are tightened when opened.
        Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        Files.setPosixFilePermissions(wal, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw-r--"))
        Database.open(path).use { }
        assertEquals("rw-------", perms(path))
        assertEquals("rw-------", perms(wal))
    }
}
