package diary.lib.db

import diary.lib.db.storage.Codec
import diary.lib.db.storage.Op
import diary.lib.db.storage.PagedState
import diary.lib.db.storage.WalPageStore
import diary.lib.db.storage.firstDifference
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Opening files of storage v1 moves them to v2 (PLAN.md 2.3, "v1 からの移行"). */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class V1MigrationTest {
    private val dir: Path = createTempDirectory("dbv1")
    private val noCheckpoint = DatabaseOptions(checkpointWalBytes = Long.MAX_VALUE)

    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private fun wal(db: Path): Path = db.resolveSibling("${db.name}-wal")
    private fun kept(db: Path): Path = db.resolveSibling("${db.name}.v1")
    private fun names(db: Path) = db.parent.listDirectoryEntries().map { it.name }.toSet()
    private val migrated = setOf("diary.db", "diary.db-wal", "diary.db.v1")

    private fun place(name: String, db: ByteArray, wal: ByteArray?): Path {
        val d = Files.createDirectory(dir.resolve(name))
        wal?.let { d.resolve("diary.db-wal").writeBytes(it) }
        return d.resolve("diary.db").also { it.writeBytes(db) }
    }

    /** Every table with every row, by rowid, and the schema with its tree numbers. */
    private fun dump(db: Database): Map<String, List<List<SqlValue>>> = db.withConnection { c ->
        val schema = c.queryList("SELECT * FROM db_schema ORDER BY name")
        schema.filter { it[0] == SqlValue.Text("table") }.map { (it[1] as SqlValue.Text).value }.associateWith { t -> c.queryList("SELECT * FROM $t") } + ("db_schema" to schema)
    }

    private fun ok(db: Database) = db.withConnection { c -> assertEquals(listOf(listOf<SqlValue>(SqlValue.Text("ok"))), c.queryList("PRAGMA integrity_check")) }

    private fun fill(c: Connection) {
        c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY AUTOINCREMENT, v TEXT UNIQUE, body TEXT, b BLOB, f BOOLEAN)")
        c.execute("CREATE INDEX t_v ON t (v DESC, id)")
        c.execute("CREATE TABLE gone (v TEXT)")
        c.execute("CREATE TABLE kid (id INTEGER PRIMARY KEY, t INTEGER REFERENCES t (id) ON DELETE CASCADE)")
        val rnd = Random(5)
        c.transaction {
            for (i in 1..400) c.execute("INSERT INTO t (v, body, b, f) VALUES (?, ?, X'00ff10', ?)", "v$i", if (i % 7 == 0) null else "本文".repeat(rnd.nextInt(0, 3000) / (1 + i % 9)), i % 2 == 0)
            for (i in 1..50) c.execute("INSERT INTO kid (t) VALUES (?)", i * 3)
        }
        c.execute("DELETE FROM t WHERE id > 390") // the counter stays at 400
        c.execute("DROP TABLE gone")
        c.execute("ALTER TABLE kid ADD COLUMN note TEXT DEFAULT 'none'") // rows shorter than the table
    }

    /** Files of v1 as a crash leaves them, part of the commits in the WAL, and what is in them. */
    private class V1(val db: ByteArray, val wal: ByteArray, val dump: Map<String, List<List<SqlValue>>>, val walBeforeLast: Int, val dumpBeforeLast: Map<String, List<List<SqlValue>>>)

    private val v1: V1 by lazy {
        val path = Files.createDirectory(dir.resolve("make")).resolve("diary.db")
        Database.openV1(path).use { db -> db.withConnection { fill(it) } }
        Database.openV1(path, noCheckpoint).use { db ->
            db.withConnection { it.execute("UPDATE t SET body = 'only in the WAL' WHERE id = 1") }
            val before = dump(db)
            val size = wal(path).fileSize().toInt()
            db.withConnection { it.execute("INSERT INTO t (v, body) VALUES ('last', 'commit')") }
            V1(path.readBytes(), wal(path).readBytes(), dump(db), size, before)
        }
    }

    private fun assertMigrated(path: Path, want: Map<String, List<List<SqlValue>>> = v1.dump) {
        Database.open(path).use { db -> assertEquals(want, dump(db)); ok(db) }
        assertContentEquals("PDKTDB\u0000\u0002".encodeToByteArray(), path.readBytes().copyOf(8))
        assertEquals(WalPageStore.WAL_HEADER.toLong(), wal(path).fileSize())
        // The kept file alone, without a WAL, is the old DB with all of its commits.
        val old = place("kept-${path.parent.name}-${System.nanoTime()}", kept(path).readBytes(), null)
        Database.openV1(old).use { assertEquals(want, dump(it)) }
    }

    @Test
    fun everythingIsMovedAndTheOldFileKept() {
        val path = place("a", v1.db, v1.wal)
        assertMigrated(path)
        assertEquals(migrated, names(path))
        for (p in path.parent.listDirectoryEntries()) assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(p)), "$p")
        assertEquals(listOf(kept(path)), Database.keptV1Files(path.toString()))
        val before = kept(path).readBytes()
        Database.open(path).use { db ->
            db.withConnection { c ->
                assertEquals(402, c.execute("INSERT INTO t (v) VALUES ('new')").lastInsertRowid, "the AUTOINCREMENT counter")
                assertFailsWith<ConstraintException> { c.execute("INSERT INTO t (v) VALUES ('v5')") }
                assertFailsWith<ConstraintException> { c.execute("INSERT INTO kid (t) VALUES (9999)") }
                assertEquals(1, c.queryList("SELECT note FROM kid WHERE id = 1 AND note = 'none'").size)
            }
            ok(db)
        }
        assertContentEquals(before, kept(path).readBytes(), "later opens do not touch it")
        assertEquals(migrated, names(path))
    }

    /** Files written by the last version of the app with storage v1 (invented entries). */
    @Test
    fun filesOfTheRealOldVersionAreMoved() {
        fun res(n: String) = javaClass.getResourceAsStream("/v1/$n")!!.use { it.readBytes() }
        val path = place("real", res("diary.db"), res("diary.db-wal"))
        Database.open(path).use { db ->
            ok(db)
            db.withConnection { c ->
                val rows = c.queryList("SELECT id, entry_date, body, version FROM entries ORDER BY id")
                assertEquals(listOf(7L, 9L), rows.map { (it[0] as SqlValue.Int).value })
                assertEquals(listOf<SqlValue>(SqlValue.Text("WAL にだけある本文"), SqlValue.Int(5)), rows[0].drop(2))
                assertEquals(SqlValue.Text("長い本文。".repeat(2000)), rows[1][2])
                assertEquals(1, c.queryList("SELECT * FROM images WHERE entry_id = 7").size)
                assertEquals(13, c.execute("INSERT INTO entries (entry_date, created_at, updated_at) VALUES ('2024-04-01', 'x', 'x')").lastInsertRowid)
            }
        }
        assertTrue(kept(path).exists())
    }

    @Test
    fun aTornOrDamagedLastCommitOfTheOldWalIsDropped() {
        val from = v1.walBeforeLast
        for (cut in from..v1.wal.size step 5) assertMigrated(place("cut$cut", v1.db, v1.wal.copyOf(cut)), if (cut == v1.wal.size) v1.dump else v1.dumpBeforeLast)
        assertMigrated(place("whole", v1.db, v1.wal))
        for (i in from until v1.wal.size step 11) {
            assertMigrated(place("flip$i", v1.db, v1.wal.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }), v1.dumpBeforeLast)
        }
    }

    @Test
    fun walsOfAnInterruptedV1CheckpointAreRead() {
        val folded = place("fold", v1.db, v1.wal).also { Database.openV1(it).close() }.readBytes()
        assertMigrated(place("folded", folded, v1.wal)) // the new snapshot, the old WAL
        for (n in listOf(0, 4, 8)) assertMigrated(place("wal$n", folded, Codec.WAL_MAGIC.copyOf(n)))
        assertMigrated(place("nowal", folded, null))
    }

    private class Crash : RuntimeException()

    /**
     * Each step ends with an fsync, so a power loss leaves what a step left, or that and a part of the
     * next one's temp file (which never counts).
     */
    @Test
    fun aMigrationInterruptedAnywhereIsFinishedByTheNextOpen() {
        val steps = ArrayList<String>()
        openFiles(place("steps", v1.db, v1.wal), DatabaseOptions()) { steps += it }.close()
        assertEquals(3, steps.size)
        for ((n, stop) in steps.withIndex()) {
            val path = place("stop$n", v1.db, v1.wal)
            assertFailsWith<Crash> { openFiles(path, DatabaseOptions()) { if (it == stop) throw Crash() } }
            assertFalse(names(path).contains("diary.db-tmp"))
            // The unfinished temp file of the next step. A second crash at the same place changes nothing.
            path.resolveSibling("diary.db-tmp").writeBytes(byteArrayOf(1, 2, 3))
            runCatching { openFiles(path, DatabaseOptions()) { if (it == stop) throw Crash() }.close() }
            path.resolveSibling("diary.db-tmp").writeBytes(v1.db.copyOf(5000))
            assertMigrated(path)
            assertEquals(migrated, names(path), "after $stop")
        }
        // The WAL cut off before it was synced as a new one.
        val path = place("reset", v1.db, v1.wal).also { Database.open(it).close() }
        for (n in listOf(0, 5, 8, 12)) {
            wal(path).writeBytes(wal(path).readBytes().copyOf(n))
            assertMigrated(path)
        }
    }

    @Test
    fun anOlderKeptFileIsNotOverwritten() {
        val path = place("again", v1.db, v1.wal)
        kept(path).writeBytes("an older diary".encodeToByteArray())
        Database.open(path).use { assertEquals(v1.dump, dump(it)) }
        assertEquals("an older diary", kept(path).readBytes().decodeToString())
        val second = path.resolveSibling("diary.db.v1-2")
        assertEquals(listOf(kept(path), second), Database.keptV1Files(path.toString()))
        Database.openV1(place("second", second.readBytes(), null)).use { assertEquals(v1.dump, dump(it)) }
    }

    private fun contents(db: Path) = db.parent.listDirectoryEntries().associate { it.name to it.readBytes().toList() }

    /** Refused twice (so the lock was released), with every file as it was. */
    private inline fun <reified E : DbException> assertRefused(path: Path, message: String) {
        val before = contents(path)
        repeat(2) {
            val e = assertFailsWith<E> { Database.open(path).close() }
            assertTrue(message in e.message.orEmpty(), e.message)
            assertEquals(before, contents(path))
        }
    }

    @Test
    fun whatCannotBeMovedIsLeftAsItIs() {
        assertRefused<DbCorruptException>(place("crc", v1.db.copyOf().also { it[100] = (it[100] + 1).toByte() }, v1.wal), "checksum")
        assertRefused<DbCorruptException>(place("foreign", v1.db, "something else".encodeToByteArray()), "not a WAL file")
        // A commit missing in between.
        val gap = Codec.WAL_MAGIC + Codec.encodeWalRecord(1_000, listOf(Op.SetCounter(1, 5)))
        assertRefused<DbCorruptException>(place("gap", v1.db, gap), "WAL commit 1000")
        // A key that v2 does not take.
        val long = place("long", v1.db, v1.wal)
        Database.openV1(long).use { db -> db.withConnection { it.execute("INSERT INTO t (v) VALUES (?)", "k".repeat(2000)) } }
        assertRefused<DbException>(long, "key too large")
        // Inconsistent before: an index entry is missing behind valid checksums.
        val state = Codec.decodeSnapshot(v1.db)
        val index = state.treeIds().first { id -> id != 1 && state.tree(id).descending.firstOrNull() == true }
        val record = Codec.encodeWalRecord(state.seq + 1, listOf(Op.Delete(index, state.tree(index).first().key)))
        assertRefused<DbCorruptException>(place("index", v1.db, Codec.WAL_MAGIC + record), "it is damaged")
    }

    @Test
    fun anOldWalBesideANewDatabaseMustNotHaveMore() {
        val path = place("mixed", v1.db, v1.wal).also { Database.open(it).close() }
        val seq = Codec.scanWal(v1.wal, Codec.WAL_MAGIC.size).records.last().seq
        wal(path).writeBytes(v1.wal + Codec.encodeWalRecord(seq + 1, listOf(Op.SetCounter(1, 5))))
        assertRefused<DbCorruptException>(path, "commits of the old file format")
        wal(path).writeBytes(v1.wal)
        assertMigrated(path)
    }

    @Test
    fun differencesAreFound() {
        val state = Codec.decodeSnapshot(v1.db)
        val path = place("diff", v1.db, null).also { Database.open(it).close() }
        val copy = PagedState.ofFileBytes(path.readBytes())
        assertNull(firstDifference(state, copy))
        val t = state.treeIds().max()
        val key = state.tree(t).first().key
        for (op in listOf(Op.SetCounter(t, 77), Op.Delete(t, key), Op.Put(t, key, listOf(SqlValue.Int(1))), Op.DropTree(t), Op.CreateTree(99, emptyList()))) {
            val other = diary.lib.db.storage.StateBuilder(state).also { it.apply(op) }.build()
            assertNotNull(firstDifference(other, copy), "$op")
            assertNotNull(firstDifference(copy, other), "$op")
        }
    }
}
