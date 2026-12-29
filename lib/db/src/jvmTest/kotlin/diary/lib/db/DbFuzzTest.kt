package diary.lib.db

import diary.lib.db.btree.PageGeometry
import diary.lib.db.sql.Insert
import diary.lib.db.storage.Codec
import diary.lib.db.storage.WalPageStore
import diary.lib.fuzz.Fuzz
import diary.lib.zip.Crc32
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Fuzzing of the DB (PLAN.md S2): SQL text through the whole engine, and damaged database files.
 * SQL may be refused with the engine's errors, and whatever it runs leaves the data consistent
 * (`PRAGMA integrity_check`). A damaged file is refused as corrupt or opens into a consistent DB.
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class DbFuzzTest {
    private val dir: Path = createTempDirectory("dbfuzz")

    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private val schema = """
        CREATE TABLE entries (
            id INTEGER PRIMARY KEY AUTOINCREMENT, entry_date TEXT NOT NULL UNIQUE, body TEXT NOT NULL DEFAULT '',
            version INTEGER NOT NULL DEFAULT 1, created_at TEXT NOT NULL, updated_at TEXT NOT NULL
        );
        CREATE TABLE images (
            id INTEGER PRIMARY KEY AUTOINCREMENT, entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
            filename TEXT NOT NULL, original_name TEXT NOT NULL, sort_order INTEGER NOT NULL DEFAULT 0, created_at TEXT NOT NULL
        );
        CREATE INDEX images_entry ON images (entry_id, sort_order);
        INSERT INTO entries (entry_date, body, created_at, updated_at) VALUES
            ('2024-03-15', '一月一日。晴れ', '2024-03-15T10:00:00+09:00', '2024-03-15T10:00:00+09:00'),
            ('2024-03-16', 'abc%_\', '2024-03-16T10:00:00+09:00', '2024-03-16T11:00:00+09:00');
        INSERT INTO images (entry_id, filename, original_name, sort_order, created_at) VALUES
            (1, 'a.png', 'a.png', 0, 'x'), (1, 'b.jpg', '写真.jpg', 1, 'x'), (2, 'c.gif', 'c.gif', 0, 'x');
    """.trimIndent()

    private fun integrity(c: Connection) =
        assertEquals(listOf(listOf<SqlValue>(SqlValue.Text("ok"))), c.queryList("PRAGMA integrity_check"), "integrity_check")

    /** The engine's own refusals; corruption and I/O errors cannot come from SQL on a sound DB. */
    private fun refusal(t: Throwable) = t is DbException && t !is DbCorruptException && t !is DbIoException

    @Test
    fun sql() {
        val seeds = listOf(
            "SELECT id, entry_date, body FROM entries WHERE entry_date >= '2024-01-01' AND entry_date <= ? ORDER BY entry_date DESC LIMIT 20 OFFSET 0",
            "SELECT COUNT(*) FROM entries WHERE body LIKE '%晴%' ESCAPE '\\' OR body LIKE ?",
            "UPDATE entries SET body = 'x' || body, version = version + 1 WHERE entry_date = '2024-03-15' AND version = 1",
            "DELETE FROM entries WHERE id = 1; SELECT * FROM images",
            "INSERT INTO images (entry_id, filename, original_name, created_at) VALUES (2, 'd', 'd', 'x'), (3, 'e', 'e', 'x')",
            "BEGIN; INSERT INTO entries (entry_date, created_at, updated_at) VALUES ('2025-01-01', 'a', 'b'); ROLLBACK",
            "EXPLAIN SELECT * FROM images WHERE entry_id = 1 ORDER BY sort_order",
            "CREATE TABLE t (a INTEGER PRIMARY KEY, b TEXT UNIQUE, c REAL CHECK (c > 0)); INSERT INTO t VALUES (1, 'x', 1.5); SELECT a, -b, c * 2 FROM t",
            "SELECT CASE WHEN id IN (1, 2) THEN 'a' ELSE NULL END, length(body), substr(body, 2, 3), coalesce(NULL, 1) FROM entries",
            "SELECT substr(entry_date, 1, 4) AS y, COUNT(*), SUM(length(body)), MIN(id) FROM entries WHERE id IN (1, 2, ?) GROUP BY y HAVING COUNT(DISTINCT body) >= 1 ORDER BY y DESC, MAX(id) LIMIT 5",
            "SELECT DISTINCT entry_id, sort_order + 1 FROM images WHERE filename NOT IN ('a', 'b') ORDER BY 2, 1; SELECT MAX(entry_date) FROM entries",
            "SELECT e.id, i.* FROM entries AS e LEFT JOIN images i ON i.entry_id = e.id AND i.sort_order >= e.version WHERE i.id IS NULL OR e.id > 1 ORDER BY e.entry_date DESC, i.id",
            "SELECT a.id, COUNT(*) FROM entries a, entries b JOIN images c ON c.entry_id = b.id CROSS JOIN images d GROUP BY a.id",
            "SELECT id, (SELECT COUNT(*) FROM images i WHERE i.entry_id = e.id) FROM entries e WHERE EXISTS (SELECT 1 FROM images WHERE entry_id = e.id) AND e.id NOT IN (SELECT sort_order FROM images)",
            "UPDATE entries SET version = (SELECT MAX(version) FROM entries) WHERE id IN (SELECT entry_id FROM images); INSERT INTO images (entry_id, filename, original_name, created_at) SELECT id, body, 'o', 'x' FROM entries",
            "SELECT e.id, x.n FROM entries e LEFT JOIN (SELECT entry_id AS k, COUNT(*) AS n FROM images GROUP BY entry_id) AS x ON x.k = e.id WHERE EXISTS (SELECT 1 FROM (SELECT id FROM images WHERE entry_id = e.id LIMIT 1) y) ORDER BY x.n",
            "WITH a (k, n) AS (SELECT entry_id, COUNT(*) FROM images GROUP BY entry_id), b AS (SELECT MAX(n) AS n FROM a) SELECT p.k, (SELECT n FROM b) FROM a AS p",
            "WITH a AS (SELECT MAX(version) AS v FROM entries) UPDATE entries SET version = (SELECT v + 1 FROM a); WITH a AS (SELECT id FROM images) DELETE FROM images WHERE id IN (SELECT id FROM a); INSERT INTO images (entry_id, filename, original_name, created_at) WITH a AS (SELECT 1 AS v) SELECT v, 'f', 'o', 'x' FROM a",
            "SELECT id, entry_date AS d FROM entries UNION SELECT entry_id, filename FROM images WHERE id > 1 EXCEPT SELECT 1, 'a.png' ORDER BY d DESC, 1 LIMIT 3",
            "WITH a AS (SELECT id FROM entries UNION ALL SELECT entry_id FROM images INTERSECT SELECT ?) SELECT id FROM entries WHERE id IN (SELECT id FROM a EXCEPT SELECT 9)",
            "WITH RECURSIVE r (n, t) AS (SELECT 1, 'x' UNION ALL SELECT n + 1, t || t FROM r WHERE n < 5) SELECT * FROM r LEFT JOIN entries e ON e.id = n; WITH RECURSIVE r AS (SELECT 1 AS id UNION SELECT i.entry_id FROM r JOIN images i ON i.id = r.id LIMIT 9) SELECT id FROM r",
            "SELECT id, LAG(body, 1, 'x') OVER (ORDER BY id), SUM(version) OVER (PARTITION BY body ORDER BY id DESC, body) FROM entries ORDER BY RANK() OVER (ORDER BY body), id LIMIT 2; SELECT entry_id, SUM(COUNT(*)) OVER (ORDER BY entry_id) FROM images GROUP BY entry_id",
            "SELECT i FROM (SELECT id AS i, ROW_NUMBER() OVER (PARTITION BY entry_id ORDER BY sort_order) AS n, LEAD(id, sort_order) OVER () AS l FROM images) x WHERE n = 1 AND EXISTS (SELECT DENSE_RANK() OVER () FROM entries)",
            "PRAGMA table_info(entries); DROP INDEX images_entry; CREATE UNIQUE INDEX u ON images (filename)",
        ).map { it.encodeToByteArray() }
        val tokens = listOf(
            "SELECT ", "FROM ", "WHERE ", "AND ", "OR ", "NOT ", "NULL", "IS ", "IN (", "LIKE ", "GROUP BY ", "HAVING ", "DISTINCT ", "COUNT(", "SUM(", "OVER (", "OVER ()", "PARTITION BY ", "ROW_NUMBER() OVER (", "RANK() OVER (ORDER BY ", "LAG(", "LEAD(", "MIN(", "MAX(", "ESCAPE ", "BETWEEN ", "ORDER BY ", "DESC", "JOIN ", "LEFT JOIN ", "CROSS JOIN ", "ON ", "EXISTS (SELECT ", "(SELECT ", "IN (SELECT ", "FROM (SELECT ", ") AS a", "WITH a AS (SELECT ", "WITH RECURSIVE a AS (SELECT ", "RECURSIVE ", ", b AS (SELECT ", "FROM a ", "UNION ", "UNION ALL ", "UNION SELECT ", "INTERSECT ", "EXCEPT ", "e.", ".*",
            "LIMIT ", "OFFSET ", "INSERT INTO ", "VALUES (", "UPDATE ", "SET ", "DELETE ", "CREATE TABLE ", "CREATE INDEX ", "DROP TABLE ",
            "PRIMARY KEY", "UNIQUE", "REFERENCES entries(id)", "ON DELETE CASCADE", "DEFAULT ", "CHECK (", "BEGIN", "COMMIT", "ROLLBACK",
            "(", ")", "((((((((", ",", ";", "'", "''", "\"", "?", "?1", "*", "/", "%", "||", "-", "--", "/*", "*/", "=", "<>", ">=",
            "9223372036854775807", "-9223372036854775808", "1e308", "0x", "CAST(", " AS ", "INTEGER", "TEXT", "REAL", "BLOB", "X'00ff'",
        ).map { it.encodeToByteArray() }
        // Messages end with the name or text they are about ("no such column: x"): leave that out.
        val describe = { m: String -> m.substringBefore(": ").substringBefore(" (at offset").substringBefore(" starting with ") }
        // A recursion multiplies the work too, however few tables there are.
        val small = DatabaseOptions(maxRecursiveRows = 50, maxRecursiveText = 10_000)
        Fuzz.run(Fuzz.Target("sql", seeds, tokens, maxLength = 4096, weight = 0.5, rejects = ::refusal, describe = describe) { input ->
            Database.inMemory(small).use { db ->
                db.withConnection { c ->
                    c.executeScript(schema)
                    val statements = c.prepareScript(input.decodeToString()).take(20)
                    var rows = 0
                    var copied = 0
                    try {
                        for (ps in statements) {
                            // Every further table multiplies the work, also in a subquery (each place that reads a query of WITH counts too), and INSERT … SELECT
                            // the rows, so mutated queries could run for hours.
                            val s = ps.parsed.statement
                            val tables = s.toString().split("TableRef(").size - 1
                            val copies = s is Insert && s.query != null
                            if (tables > (if (copies) 2 else 4) || (copies && ++copied > 3)) continue
                            // Unbound parameters stay NULL; a few get values.
                            runCatching { ps.bindAll("2024-12-31", "%a%") }
                            if (ps.returnsRows) ps.query().use { rows += it.toList().size } else ps.execute()
                        }
                    } finally {
                        if (c.inTransaction) runCatching { c.execute("ROLLBACK") }
                        integrity(c)
                    }
                    "${statements.size} statements"
                }
            }
        })
    }

    // --- files ---

    private val walMagic = Codec.WAL_MAGIC.size

    /** A database file and a WAL (as a crash leaves them), with the app's tables and some data. */
    private fun files(open: (Path, DatabaseOptions) -> Database): Pair<ByteArray, ByteArray> {
        val d = createTempDirectory(dir, "src")
        val path = d.resolve("diary.db")
        val db = open(path, DatabaseOptions(checkpointWalBytes = Long.MAX_VALUE))
        db.withConnection { c ->
            c.executeScript(schema)
        }
        db.close() // folds the WAL into the snapshot
        open(path, DatabaseOptions(checkpointWalBytes = Long.MAX_VALUE)).let { opened ->
            opened.withConnection { c ->
                c.execute("UPDATE entries SET body = 'changed', version = 2 WHERE id = 1")
                c.execute("DELETE FROM images WHERE id = 2")
                c.execute("INSERT INTO entries (entry_date, body, created_at, updated_at) VALUES ('2024-03-17', 'new', 'a', 'b')")
                c.execute("CREATE TABLE extra (k TEXT PRIMARY KEY, v BLOB)")
            }
            // Copied while open: what a crash would leave.
            val files = Files.readAllBytes(path) to Files.readAllBytes(d.resolve("diary.db-wal"))
            opened.close()
            return files
        }
    }

    /** Puts right CRCs on a damaged file, so that the damage reaches the decoder behind them. */
    private fun fixSnapshotCrc(b: ByteArray) {
        if (b.size < 4) return
        val crc = Crc32.of(b, 0, b.size - 4)
        for (k in 0 until 4) b[b.size - 4 + k] = (crc ushr (24 - 8 * k)).toByte()
    }

    private fun fixWalCrcs(b: ByteArray) {
        var pos = walMagic
        while (b.size - pos >= 8) {
            val len = (0 until 4).fold(0L) { v, k -> (v shl 8) or (b[pos + k].toLong() and 0xFF) }
            if (len < 9 || len > (b.size - pos - 8).toLong()) return
            val crc = Crc32.of(b, pos + 8, len.toInt())
            for (k in 0 until 4) b[pos + 4 + k] = (crc ushr (24 - 8 * k)).toByte()
            pos += 8 + len.toInt()
        }
    }

    private fun openDamaged(snapshot: ByteArray, wal: ByteArray): String {
        val d = createTempDirectory(dir, "run")
        try {
            val path = d.resolve("diary.db")
            Files.write(path, snapshot)
            Files.write(d.resolve("diary.db-wal"), wal)
            return Database.open(path).use { db ->
                db.withConnection { c ->
                    val check = c.queryList("PRAGMA integrity_check")
                    // Read every row of the tables that were made (damage may have lost one).
                    for (t in listOf("entries", "images", "extra")) {
                        try {
                            c.queryList("SELECT * FROM $t")
                        } catch (_: SqlSemanticException) {
                        }
                    }
                    if (check == listOf(listOf<SqlValue>(SqlValue.Text("ok")))) "opened" else "opened, integrity_check: ${check.size} problems"
                }
            }
        } finally {
            d.deleteRecursively()
        }
    }

    /** Files of storage v1, which opening moves to v2. */
    @Test
    fun damagedFiles() {
        val (snapshot, wal) = files { p, o -> Database.openV1(p, o) }
        // Damage can make a key longer than v2 takes: then the DB is not moved.
        val rejects = { t: Throwable -> t is DbCorruptException || t is SqliteFileException || t is DbException && "cannot be moved" in t.message.orEmpty() }
        Fuzz.run(Fuzz.Target("db-snapshot", listOf(snapshot), maxLength = 64 * 1024, weight = 0.3, rejects = rejects) { input ->
            fixSnapshotCrc(input)
            openDamaged(input, wal)
        })
        Fuzz.run(Fuzz.Target("db-wal", listOf(wal), listOf(Codec.WAL_MAGIC), maxLength = 64 * 1024, weight = 0.3, rejects = rejects) { input ->
            fixWalCrcs(input)
            openDamaged(snapshot, input)
        })
    }

    // --- files of storage v2 ---

    private val page = PageGeometry.DEFAULT_PAGE_SIZE

    private fun putCrc(b: ByteArray, at: Int, crc: Long) {
        for (k in 0 until 4) b[at + k] = (crc ushr (24 - 8 * k)).toByte()
    }

    /** Puts a right CRC on the page at [at]: the header page if [no] is 0. */
    private fun fixPageCrc(b: ByteArray, at: Int, no: Int) {
        val crcAt = at + if (no == 0) 8 else 0
        putCrc(b, crcAt, Crc32.of(b, crcAt + 4, at + page - crcAt - 4))
    }

    private fun fixWalFrames(b: ByteArray) {
        if (b.size < WalPageStore.WAL_HEADER) return
        putCrc(b, 12, Crc32.of(b, 0, 12))
        var at = WalPageStore.WAL_HEADER
        while (at + WalPageStore.FRAME_HEADER + page <= b.size) {
            val body = at + WalPageStore.FRAME_HEADER
            fixPageCrc(b, body, if (b.copyOfRange(at, at + 4).all { it == 0.toByte() }) 0 else 1)
            putCrc(b, at + 16, Crc32.of(b.copyOfRange(at, at + 16) + b.copyOfRange(body, body + page)))
            at = body + page
        }
    }

    @Test
    fun damagedPagedFiles() {
        val (db, wal) = files { p, o -> Database.open(p, o) }
        val rejects = { t: Throwable -> t is DbCorruptException || t is SqliteFileException }
        // Page types and small page numbers: damage that looks like structure.
        val tokens = listOf(byteArrayOf(0, 0, 0, 1), byteArrayOf(0, 0, 0, 2), byteArrayOf(0, 0, 0, 3), byteArrayOf(1), byteArrayOf(2), byteArrayOf(3), byteArrayOf(4), byteArrayOf(5))
        val empty = ByteArray(0)
        Fuzz.run(Fuzz.Target("db-pages", listOf(db), tokens, maxLength = 512 * 1024, weight = 0.3, rejects = rejects) { input ->
            for (no in 0 until input.size / page) fixPageCrc(input, no * page, no)
            openDamaged(input, empty)
        })
        Fuzz.run(Fuzz.Target("db-page-wal", listOf(wal), tokens, maxLength = 512 * 1024, weight = 0.3, rejects = rejects) { input ->
            fixWalFrames(input)
            openDamaged(db, input)
        })
    }
}
