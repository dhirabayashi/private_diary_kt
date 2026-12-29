package diary.lib.db

import diary.lib.db.plan.Binder
import diary.lib.db.sql.Parser
import diary.lib.db.sql.Select
import diary.lib.db.storage.TreeReader
import diary.lib.db.storage.TreeSource
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Behaviour of the SQL layer on an in-memory DB (runs on the JVM and on JS). */
class SqlTest {
    private val db = Database.inMemory()
    private val c = db.connect()

    @AfterTest
    fun close() = db.close()

    private fun rows(sql: String, vararg params: Any?): List<List<Any?>> =
        c.queryList(sql, *params).map { r -> r.map { v -> plain(v) } }

    private fun plain(v: SqlValue): Any? = when (v) {
        SqlValue.Null -> null
        is SqlValue.Int -> v.value
        is SqlValue.Text -> v.value
        is SqlValue.Bool -> v.value
        is SqlValue.Blob -> v.bytes().toList()
    }

    /** The schema of the original Go app (internal/infra/db/sqlite.go). */
    private fun diarySchema() {
        c.executeScript(
            """
            CREATE TABLE IF NOT EXISTS entries (
                id         INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_date TEXT    NOT NULL UNIQUE,
                body       TEXT    NOT NULL DEFAULT '',
                version    INTEGER NOT NULL DEFAULT 1,
                created_at TEXT    NOT NULL,
                updated_at TEXT    NOT NULL
            );
            CREATE TABLE IF NOT EXISTS images (
                id            INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id      INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
                filename      TEXT    NOT NULL,
                original_name TEXT    NOT NULL,
                sort_order    INTEGER NOT NULL DEFAULT 0,
                created_at    TEXT    NOT NULL
            );
            """,
        )
    }

    private fun addEntry(date: String, body: String): Long =
        c.execute("INSERT INTO entries (entry_date, body, version, created_at, updated_at) VALUES (?, ?, 1, ?, ?)", date, body, "t", "t").lastInsertRowid!!

    @Test
    fun theOriginalAppsQueriesWork() {
        diarySchema()
        assertEquals(1, addEntry("2026-01-01", "first day"))
        assertEquals(2, addEntry("2026-01-03", "rainy, then Sunny"))
        assertEquals(3, addEntry("2026-01-02", "sunny"))
        // Search with LIKE (ASCII case-insensitive), date range, newest first, paging.
        val where = " WHERE 1=1 AND body LIKE ? AND entry_date >= ? AND entry_date <= ?"
        assertEquals(listOf(listOf(1L)), rows("SELECT COUNT(*) FROM entries$where", "%sunny%", "2026-01-01", "2026-01-02"))
        assertEquals(listOf(listOf(2L)), rows("SELECT COUNT(*) FROM entries$where", "%sunny%", "2026-01-01", "2026-01-03"))
        assertEquals(
            listOf(listOf("2026-01-02", "sunny"), listOf("2026-01-03", "rainy, then Sunny")).reversed(),
            rows("SELECT entry_date, body FROM entries$where ORDER BY entry_date DESC LIMIT ? OFFSET ?", "%SUNNY%", "2026-01-01", "2026-12-31", 10, 0),
        )
        // Optimistic locking: the update matches only the expected version.
        val upd = "UPDATE entries SET body = ?, updated_at = ?, version = version + 1 WHERE entry_date = ? AND version = ?"
        assertEquals(1, c.execute(upd, "edited", "t2", "2026-01-01", 1).rowsAffected)
        assertEquals(0, c.execute(upd, "stale", "t3", "2026-01-01", 1).rowsAffected)
        assertEquals(listOf(listOf("edited", 2L)), rows("SELECT body, version FROM entries WHERE entry_date = ?", "2026-01-01"))
        // Images go with their entry.
        c.execute("INSERT INTO images (entry_id, filename, original_name, sort_order, created_at) VALUES (?, ?, ?, ?, ?)", 1, "a.jpg", "A.JPG", 1, "t")
        c.execute("INSERT INTO images (entry_id, filename, original_name, sort_order, created_at) VALUES (?, ?, ?, ?, ?)", 1, "b.jpg", "B.JPG", 0, "t")
        assertEquals(listOf(listOf("b.jpg"), listOf("a.jpg")), rows("SELECT filename FROM images WHERE entry_id = ? ORDER BY sort_order ASC", 1))
        assertEquals(1, c.execute("DELETE FROM entries WHERE entry_date = ?", "2026-01-01").rowsAffected)
        assertEquals(listOf(listOf(0L)), rows("SELECT COUNT(*) FROM images"))
        // The original's migration check, through PRAGMA table_info.
        assertEquals(listOf(listOf("version")), rows("PRAGMA table_info(entries)").filter { it[1] == "version" }.map { listOf(it[1]) })
        assertEquals(listOf(listOf("ok")), rows("PRAGMA integrity_check"))
    }

    @Test
    fun autoincrementNeverReusesIds() {
        diarySchema()
        addEntry("2026-01-01", "a")
        val id = addEntry("2026-01-02", "b")
        c.execute("DELETE FROM entries WHERE id = ?", id)
        assertEquals(id + 1, addEntry("2026-01-03", "c"))
        c.execute("CREATE TABLE plain (id INTEGER PRIMARY KEY, v TEXT)")
        c.execute("INSERT INTO plain (v) VALUES ('a'), ('b')")
        c.execute("DELETE FROM plain WHERE id = 2")
        assertEquals(2, c.execute("INSERT INTO plain (v) VALUES ('c')").lastInsertRowid)
        c.execute("INSERT INTO plain (id, v) VALUES (10, 'x')")
        assertEquals(11, c.execute("INSERT INTO plain (v) VALUES ('y')").lastInsertRowid)
    }

    @Test
    fun constraintsAreEnforced() {
        diarySchema()
        addEntry("2026-01-01", "a")
        val dup = assertFailsWith<ConstraintException> { addEntry("2026-01-01", "b") }
        assertEquals(ConstraintKind.UNIQUE, dup.kind)
        assertEquals("UNIQUE constraint failed: entries.entry_date", dup.message)
        val nn = assertFailsWith<ConstraintException> {
            c.execute("INSERT INTO entries (entry_date, body, created_at) VALUES ('2026-02-01', 'x', 't')")
        }
        assertEquals("NOT NULL constraint failed: entries.updated_at", nn.message)
        val fk = assertFailsWith<ConstraintException> {
            c.execute("INSERT INTO images (entry_id, filename, original_name, created_at) VALUES (99, 'f', 'o', 't')")
        }
        assertEquals(ConstraintKind.FOREIGN_KEY, fk.kind)
        val pk = assertFailsWith<ConstraintException> {
            c.execute("INSERT INTO entries (id, entry_date, created_at, updated_at) VALUES (1, '2026-03-01', 't', 't')")
        }
        assertEquals(ConstraintKind.PRIMARY_KEY, pk.kind)
        c.execute("CREATE TABLE t (a INTEGER CHECK (a > 0), b TEXT, CHECK (b <> 'bad'))")
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO t VALUES (0, 'x')") }
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO t VALUES (1, 'bad')") }
        c.execute("INSERT INTO t VALUES (NULL, NULL)") // NULL passes a CHECK
        // A failed multi-row statement has no effect at all.
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO t VALUES (5, 'ok'), (-1, 'no')") }
        assertEquals(listOf(listOf(1L)), rows("SELECT COUNT(*) FROM t"))
    }

    @Test
    fun foreignKeysRestrictWithoutCascade() {
        c.executeScript(
            """
            CREATE TABLE p (id INTEGER PRIMARY KEY, code TEXT UNIQUE);
            CREATE TABLE ch (id INTEGER PRIMARY KEY, pcode TEXT REFERENCES p (code));
            INSERT INTO p (id, code) VALUES (1, 'a'), (2, 'b');
            INSERT INTO ch (pcode) VALUES ('a'), (NULL);
            """,
        )
        assertFailsWith<ConstraintException> { c.execute("DELETE FROM p WHERE id = 1") }
        assertFailsWith<ConstraintException> { c.execute("UPDATE p SET code = 'z' WHERE id = 1") }
        c.execute("UPDATE p SET code = 'y' WHERE id = 2")
        assertFailsWith<SqlSemanticException> { c.execute("DROP TABLE p") }
        c.execute("DELETE FROM ch")
        c.execute("DELETE FROM p WHERE id = 1")
        c.execute("DROP TABLE ch")
        c.execute("DROP TABLE p")
    }

    @Test
    fun staticTypesAreChecked() {
        c.execute("CREATE TABLE t (n INTEGER, s TEXT, b BOOLEAN, x BLOB)")
        assertFailsWith<SqlSemanticException> { c.execute("INSERT INTO t (n) VALUES ('1')") }
        assertFailsWith<SqlSemanticException> { c.query("SELECT * FROM t WHERE n = 'a'") }
        assertFailsWith<SqlSemanticException> { c.query("SELECT * FROM t WHERE n") }
        assertFailsWith<SqlSemanticException> { c.query("SELECT s || n FROM t") }
        assertFailsWith<SqlSemanticException> { c.prepare("SELECT * FROM t WHERE ? = ?").query() }
        assertFailsWith<SqlExecutionException> { c.execute("INSERT INTO t (n) VALUES (?)", "text") }
        c.execute("INSERT INTO t VALUES (?, ?, ?, ?)", 1, "s", true, byteArrayOf(1, 2))
        assertEquals(listOf(listOf(1L, "s", true, listOf<Byte>(1, 2))), rows("SELECT * FROM t WHERE b AND x = X'0102'"))
        assertFailsWith<SqlSemanticException> { c.query("SELECT nope FROM t") }
        assertFailsWith<SqlSemanticException> { c.query("SELECT * FROM nope") }
        assertFailsWith<SqlSyntaxException> { c.query("SELECT 1.5") }
        assertFailsWith<SqlSyntaxException> { c.query("SELEC 1") }
    }

    @Test
    fun threeValuedLogicAndNullOrdering() {
        c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, a INTEGER)")
        c.execute("INSERT INTO t (a) VALUES (1), (NULL), (3)")
        assertEquals(listOf(listOf(3L)), rows("SELECT id FROM t WHERE NOT (a = 1) AND a IS NOT NULL"))
        assertEquals(listOf(listOf(1L), listOf(3L)), rows("SELECT id FROM t WHERE a = 1 OR a > 2"))
        assertEquals(listOf(listOf(null, null, false, null, true)), rows("SELECT NULL = 1, NULL AND TRUE, NULL AND FALSE, NULL OR FALSE, NULL OR TRUE"))
        assertEquals(listOf(listOf(null), listOf(1L), listOf(3L)), rows("SELECT a FROM t ORDER BY a"))
        assertEquals(listOf(listOf(3L), listOf(1L), listOf(null)), rows("SELECT a FROM t ORDER BY a DESC"))
        assertEquals(listOf(listOf(true, false)), rows("SELECT NULL IS NULL, 1 IS NULL"))
    }

    @Test
    fun expressionsAndFunctions() {
        assertEquals(
            listOf(listOf(7L, -1L, 2L, 1L, null, null, "ab", 3L, "abc", "ABC")),
            rows("SELECT 1 + 2 * 3, -1, 7 / 3, 7 % 3, 1 / 0, 1 % 0, 'a' || 'b', LENGTH('日本語'), LOWER('AbC'), UPPER('abc')"),
        )
        assertEquals(listOf(listOf("ÄB")), rows("SELECT UPPER('Äb')")) // ASCII only, like SQLite
        assertEquals(listOf(listOf("bc", "c", "ab", "")), rows("SELECT SUBSTR('abc', 2), SUBSTR('abc', -1), SUBSTR('abc', 0, 3), SUBSTR('abc', 5)"))
        assertEquals(listOf(listOf("x", 2L)), rows("SELECT COALESCE(NULL, 'x'), COALESCE(NULL, NULL, 2)"))
        assertEquals(listOf(listOf(true, false, true)), rows("SELECT 5 BETWEEN 1 AND 5, 0 BETWEEN 1 AND 5, 0 NOT BETWEEN 1 AND 5"))
        assertFailsWith<SqlExecutionException> { rows("SELECT 9223372036854775807 + 1") }
        assertEquals(listOf(listOf(Long.MIN_VALUE)), rows("SELECT -9223372036854775808"))
    }

    @Test
    fun likeMatchesSqlite() {
        assertEquals(
            listOf(listOf(true, true, false, true, true, false, true, true)),
            rows(
                "SELECT 'ABC' LIKE 'a%', 'abc' LIKE '_b_', 'abc' LIKE 'b%', 'Ünï' LIKE 'Ün_', '' LIKE '%', " +
                    "'é' LIKE 'É', '10%' LIKE '10!%' ESCAPE '!', 'a\\b' LIKE 'a\\b'",
            ),
        )
        assertEquals(listOf(listOf(false)), rows("SELECT '10x' LIKE '10!%' ESCAPE '!'"))
        assertFailsWith<SqlExecutionException> { rows("SELECT 'a' LIKE 'a' ESCAPE 'ab'") }
        assertEquals(listOf(listOf(true)), rows("SELECT 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaab' LIKE '%a%a%a%a%a%a%a%b'"))
    }

    @Test
    fun indexesAreUsedAndMaintained() {
        c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, a INTEGER, b TEXT)")
        c.execute("CREATE INDEX t_a ON t (a)")
        for (i in 1..50) c.execute("INSERT INTO t (a, b) VALUES (?, ?)", i % 10, "v$i")
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value.trim() }
        assertTrue(plan("SELECT * FROM t WHERE a = 3").last().startsWith("SEARCH t USING INDEX t_a (a = 3)"))
        assertTrue(plan("SELECT * FROM t WHERE id = 3").last().startsWith("SEARCH t USING ROWID (id = 3)"))
        assertTrue(plan("SELECT * FROM t WHERE id > 3 AND id <= 10").last().startsWith("SEARCH t USING ROWID (id > 3 AND id <= 10)"))
        assertTrue(plan("SELECT * FROM t WHERE b = 'x'").last().startsWith("SCAN t"))
        val ordered = plan("SELECT * FROM t ORDER BY id DESC LIMIT 3")
        assertTrue(ordered.none { it.startsWith("SORT") } && ordered.last().endsWith("REVERSE"), ordered.toString())
        assertEquals(listOf(listOf(50L), listOf(49L), listOf(48L)), rows("SELECT id FROM t ORDER BY id DESC LIMIT 3"))
        assertEquals(5, rows("SELECT id FROM t WHERE a = 3").size)
        c.execute("UPDATE t SET a = 100 WHERE a = 3")
        assertEquals(0, rows("SELECT id FROM t WHERE a = 3").size)
        assertEquals(5, rows("SELECT id FROM t WHERE a = 100").size)
        c.execute("DELETE FROM t WHERE a = 100")
        assertEquals(45, rows("SELECT id FROM t WHERE a >= 0").size)
        assertEquals(listOf(listOf("ok")), rows("PRAGMA integrity_check"))
        c.execute("CREATE UNIQUE INDEX t_b ON t (b)")
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO t (a, b) VALUES (1, 'v1')") }
        c.execute("INSERT INTO t (a, b) VALUES (1, 'w')")
        assertFailsWith<ConstraintException> { c.execute("CREATE UNIQUE INDEX t_a2 ON t (a)") }
        c.execute("DROP INDEX t_a")
        assertEquals(46, rows("SELECT id FROM t WHERE a >= 0").size)
    }

    @Test
    fun alterTableAddColumn() {
        c.execute("CREATE TABLE e (id INTEGER PRIMARY KEY, body TEXT NOT NULL)")
        c.execute("INSERT INTO e (body) VALUES ('old')")
        c.execute("ALTER TABLE e ADD COLUMN version INTEGER NOT NULL DEFAULT 1")
        assertEquals(listOf(listOf(1L, "old", 1L)), rows("SELECT * FROM e"))
        c.execute("UPDATE e SET version = version + 1")
        assertEquals(listOf(listOf(2L)), rows("SELECT version FROM e"))
        assertFailsWith<SqlSemanticException> { c.execute("ALTER TABLE e ADD COLUMN x INTEGER NOT NULL") }
        assertFailsWith<SqlSemanticException> { c.execute("ALTER TABLE e ADD COLUMN version TEXT") }
        assertEquals(
            listOf(listOf("CREATE TABLE e (id INTEGER PRIMARY KEY, body TEXT NOT NULL, version INTEGER NOT NULL DEFAULT (1))")),
            rows("SELECT sql FROM db_schema WHERE name = 'e'"),
        )
    }

    @Test
    fun returningAndNamedParameters() {
        c.execute("CREATE TABLE t (id INTEGER PRIMARY KEY, v TEXT)")
        val rs = c.prepare("INSERT INTO t (v) VALUES (:v), (:v || '2') RETURNING id, v").bind("v", "x").query()
        assertEquals(listOf("id", "v"), rs.columns)
        assertEquals(listOf(listOf(SqlValue.Int(1), SqlValue.Text("x")), listOf(SqlValue.Int(2), SqlValue.Text("x2"))), rs.toList())
        assertEquals(listOf(listOf(1L)), rows("DELETE FROM t WHERE v = 'x' RETURNING id"))
    }

    @Test
    fun transactions() {
        c.execute("CREATE TABLE t (v INTEGER)")
        c.execute("BEGIN")
        c.execute("INSERT INTO t VALUES (1)")
        val other = db.connect()
        assertEquals(listOf(listOf(SqlValue.Int(0))), other.queryList("SELECT COUNT(*) FROM t")) // not visible yet
        assertEquals(listOf(listOf(1L)), rows("SELECT COUNT(*) FROM t"))
        // A failing statement inside the transaction is undone alone.
        assertFailsWith<SqlSemanticException> { c.execute("INSERT INTO t VALUES ('x')") }
        c.execute("COMMIT")
        assertEquals(listOf(listOf(SqlValue.Int(1))), other.queryList("SELECT COUNT(*) FROM t"))

        c.execute("BEGIN")
        c.execute("DELETE FROM t")
        c.execute("ROLLBACK")
        assertEquals(listOf(listOf(1L)), rows("SELECT COUNT(*) FROM t"))

        assertFailsWith<TransactionStateException> { c.execute("COMMIT") }
        c.transaction { c.execute("INSERT INTO t VALUES (2)") }
        assertFailsWith<IllegalStateException> { c.transaction { c.execute("INSERT INTO t VALUES (3)"); error("boom") } }
        assertEquals(listOf(listOf(2L)), rows("SELECT COUNT(*) FROM t"))
        assertFalse(c.inTransaction)
    }

    @Test
    fun deferredTransactionCannotWriteOnAStaleSnapshot() {
        c.execute("CREATE TABLE t (v INTEGER)")
        val other = Database.inMemory().let { db }.connect()
        c.execute("BEGIN")
        assertEquals(listOf(listOf(0L)), rows("SELECT COUNT(*) FROM t"))
        other.execute("INSERT INTO t VALUES (1)")
        assertFailsWith<DbBusyException> { c.execute("INSERT INTO t VALUES (2)") }
        c.execute("ROLLBACK")
        c.execute("INSERT INTO t VALUES (2)")
        assertEquals(listOf(listOf(2L)), rows("SELECT COUNT(*) FROM t"))
    }

    @Test
    fun ddlIsTransactional() {
        c.execute("BEGIN")
        c.execute("CREATE TABLE t (v INTEGER)")
        c.execute("INSERT INTO t VALUES (1)")
        c.execute("ROLLBACK")
        assertFailsWith<SqlSemanticException> { c.query("SELECT * FROM t") }
        assertFailsWith<SqlSemanticException> { c.execute("CREATE TABLE db_x (v INTEGER)") }
        assertFailsWith<SqlSemanticException> { c.execute("INSERT INTO db_schema VALUES ('table', 'x', 'x', 9, NULL)") }
    }

    @Test
    fun orderByAliasesAndPositions() {
        c.execute("CREATE TABLE t (a INTEGER, b TEXT)")
        c.execute("INSERT INTO t VALUES (2, 'x'), (1, 'y'), (3, 'z')")
        assertEquals(listOf(listOf(-3L), listOf(-2L), listOf(-1L)), rows("SELECT -a AS n FROM t ORDER BY n"))
        assertEquals(listOf(listOf("z"), listOf("y"), listOf("x")), rows("SELECT b FROM t ORDER BY 1 DESC"))
        assertEquals(listOf(listOf(1L)), rows("SELECT a FROM t ORDER BY a LIMIT 1"))
        assertEquals(listOf(listOf(2L), listOf(3L)), rows("SELECT a FROM t ORDER BY a LIMIT -1 OFFSET 1"))
    }

    @Test
    fun snapshotsAreReleased() {
        c.execute("CREATE TABLE t (a INTEGER PRIMARY KEY, b TEXT)")
        c.execute("INSERT INTO t VALUES (1, 'x'), (2, 'y'), (3, 'z')")
        assertEquals(0, db.openSnapshots())

        // A result holds its snapshot until it is read to the end or closed.
        val partial = c.query("SELECT a FROM t ORDER BY a")
        assertTrue(partial.next())
        assertEquals(1, db.openSnapshots())
        partial.close()
        assertEquals(0, db.openSnapshots())
        val whole = c.query("SELECT a FROM t")
        while (whole.next()) Unit
        assertEquals(0, db.openSnapshots())

        // Results that need no snapshot, failures, and statements whose rows are not asked for.
        c.queryList("EXPLAIN SELECT a FROM t")
        c.queryList("PRAGMA integrity_check")
        c.queryList("INSERT INTO t VALUES (4, 'w') RETURNING a")
        c.execute("SELECT a FROM t")
        assertFailsWith<SqlSemanticException> { c.query("SELECT nope FROM t") }
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO t VALUES (1, 'dup')") }
        assertEquals(0, db.openSnapshots())

        // A transaction holds one snapshot; a result read in it holds its own, past the commit.
        c.execute("BEGIN")
        c.execute("UPDATE t SET b = 'q' WHERE a = 1")
        val inTx = c.query("SELECT b FROM t WHERE a = 1")
        assertEquals(2, db.openSnapshots())
        c.execute("COMMIT")
        assertEquals(1, db.openSnapshots())
        assertTrue(inTx.next())
        assertEquals("q", inTx.getString(0))
        assertFalse(inTx.next())
        assertEquals(0, db.openSnapshots())

        c.execute("BEGIN")
        c.execute("DELETE FROM t")
        c.execute("ROLLBACK")
        runCatching { c.transaction { c.execute("DELETE FROM t"); error("abort") } }
        c.execute("BEGIN IMMEDIATE")
        c.close()
        assertEquals(0, db.openSnapshots())
        assertEquals(4, db.connect().use { it.queryList("SELECT a FROM t").size })
        assertEquals(0, db.openSnapshots())
    }

    // --- aggregates, DISTINCT, IN (compared with SQLite in DifferentialTest) ---

    private fun yearly() {
        diarySchema()
        for ((d, b) in listOf("2024-01-01" to "aa", "2025-02-02" to "b", "2024-05-05" to "日記", "2026-01-01" to "", "2025-03-03" to "b")) addEntry(d, b)
    }

    @Test
    fun groupsAndAggregates() {
        yearly()
        assertEquals(
            listOf(listOf("2024", 2L, 4L), listOf("2025", 2L, 2L)),
            rows("SELECT SUBSTR(entry_date, 1, 4) AS y, COUNT(*), SUM(LENGTH(body)) FROM entries GROUP BY y HAVING COUNT(*) >= ? ORDER BY y", 2),
        )
        assertEquals(listOf("y", "COUNT(*)", "n"), c.prepare("SELECT version AS y, COUNT(*), COUNT(DISTINCT body) AS n FROM entries GROUP BY y").query().use { it.columns })
        assertEquals(listOf(listOf(4L, 5L)), rows("SELECT COUNT(DISTINCT body), COUNT(body) FROM entries"))
        assertEquals(listOf(listOf(null, null, 0L)), rows("SELECT SUM(id), MIN(body), COUNT(id) FROM entries WHERE id > 9"))
        assertEquals(listOf(listOf("b"), listOf("aa"), listOf("日記"), listOf("")).sortedBy { it[0] }, rows("SELECT DISTINCT body FROM entries ORDER BY body"))
        // A named parameter is the same expression each time; two ? are not.
        val byPrefix = "SELECT SUBSTR(entry_date, 1, %s), COUNT(*) FROM entries GROUP BY SUBSTR(entry_date, 1, %s)"
        assertEquals(3, rows(byPrefix.replace("%s", ":n"), 4).size)
        assertFailsWith<SqlSemanticException> { rows(byPrefix.replace("%s", "?"), 4, 4) }
        c.execute("CREATE TABLE b (v BLOB)")
        c.execute("INSERT INTO b VALUES (X'01'), (X'01'), (X'02'), (NULL), (NULL)")
        assertEquals(listOf(listOf(null, 2L), listOf(listOf<Byte>(1), 2L), listOf(listOf<Byte>(2), 1L)), rows("SELECT v, COUNT(*) FROM b GROUP BY v ORDER BY v"))
    }

    @Test
    fun inTakesParameters() {
        yearly()
        assertEquals(listOf(listOf(1L), listOf(3L)), rows("SELECT id FROM entries WHERE id IN (?, ?, ?) ORDER BY id", 3, 1, null))
        assertEquals(listOf(listOf(4L)), rows("SELECT id FROM entries WHERE ? IN (body)", ""))
        assertEquals(emptyList(), rows("SELECT id FROM entries WHERE body IN ()"))
        assertFailsWith<SqlExecutionException> { rows("SELECT id FROM entries WHERE id IN (?)", "x") }
        assertFailsWith<SqlSemanticException> { rows("SELECT ? IN (?)", 1, 1) }
    }

    /** The type of a placeholder does not depend on where a NULL stands. */
    @Test
    fun placeholdersNextToNullGetTheirType() {
        yearly()
        fun ids(where: String, vararg params: Any?) = rows("SELECT id FROM entries WHERE $where ORDER BY id", *params).map { it[0] }
        assertEquals(listOf<Any?>(2L), ids("? IN (NULL, id)", 2))
        assertEquals(listOf<Any?>(2L), ids("? IN (id, NULL)", 2))
        assertEquals(emptyList(), ids("NULL IN (?, 1)", 1))
        assertEquals(emptyList(), ids("NULL IN (1, ?)", 1))
        assertEquals(listOf<Any?>(3L, 4L, 5L), ids("(? BETWEEN NULL AND id) IS NULL", 3))
        assertEquals(emptyList(), ids("NULL BETWEEN ? AND 1", 1))
        assertEquals(listOf<Any?>(4L), ids("COALESCE(NULL, ?, id) = id", 4))
        assertEquals(listOf<Any?>(1L, 2L, 3L, 4L, 5L), ids("COALESCE(NULL, ?, id) = id", null))
        // The type reaches a placeholder inside an operand, too.
        assertEquals(listOf<Any?>(5L), ids("id IN (COALESCE(?, ?))", null, 5))
        assertEquals(listOf<Any?>(5L), ids("id BETWEEN COALESCE(?, ?) AND 9", null, 5))
        assertEquals(listOf<Any?>(3L), ids("id = COALESCE(?, NULL, ?)", null, 3))
        for (sql in listOf("? IN (NULL)", "? IN (?)", "NULL BETWEEN ? AND ?", "COALESCE(NULL, ?) IS NULL")) {
            val e = assertFailsWith<SqlSemanticException>(sql) { ids(sql, *arrayOfNulls(sql.count { it == '?' })) }
            assertTrue("could not determine the type of parameter" in e.message!!, "$sql: ${e.message}")
        }
    }

    /** Binding an operand twice would take 2^200 steps here. */
    @Test
    fun deepNestingIsBoundOnce() {
        yearly()
        val n = 200
        assertEquals(listOf(listOf<Any?>(true)), rows("SELECT id IN (1)" + " IN (TRUE)".repeat(n) + " FROM entries WHERE id = 1"))
        assertEquals(listOf(listOf<Any?>(true)), rows("SELECT id BETWEEN 1 AND 2" + " BETWEEN TRUE AND TRUE".repeat(n) + " FROM entries WHERE id = 1"))
        assertEquals(listOf(listOf<Any?>(1L)), rows("SELECT " + "COALESCE(".repeat(n) + "id" + ", 9)".repeat(n) + " FROM entries WHERE id = 1"))
    }

    @Test
    fun aggregateErrorsSayWhatIsWrong() {
        diarySchema()
        for ((sql, part) in listOf(
            "SELECT body, COUNT(*) FROM entries" to "column body must be in GROUP BY or inside an aggregate",
            "SELECT id FROM entries GROUP BY body" to "column id must be in GROUP BY",
            "SELECT body FROM entries GROUP BY body ORDER BY id" to "column id must be in GROUP BY",
            "SELECT id FROM entries WHERE COUNT(*) > 1" to "COUNT() is not allowed here",
            "SELECT MAX(COUNT(*)) FROM entries" to "COUNT() is not allowed here",
            "SELECT COUNT(*) AS n FROM entries GROUP BY n" to "aggregates are not allowed in GROUP BY",
            "SELECT body FROM entries HAVING body = 'x'" to "HAVING needs GROUP BY or an aggregate",
            "SELECT DISTINCT body FROM entries ORDER BY id" to "ORDER BY can only use the selected expressions",
            "SELECT AVG(id) FROM entries" to "SUM(x) / COUNT(x)",
            "SELECT LENGTH(DISTINCT body) FROM entries" to "DISTINCT is only for aggregates",
            "SELECT MIN(id, 1) FROM entries" to "wrong number of arguments",
            "SELECT id IN (1, 'x') FROM entries" to "IN operands must have the same type",
            "UPDATE entries SET version = MAX(version)" to "MAX() is not allowed here",
            "DELETE FROM entries RETURNING COUNT(*)" to "COUNT() is not allowed here",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { c.executeScript(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
    }

    @Test
    fun explainShowsGroups() {
        diarySchema()
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value.trim() }
        assertEquals(
            listOf("PROJECT LENGTH(body), COUNT(*)", "LIMIT 3", "SORT COUNT(*) DESC", "HAVING COUNT(*) > 1", "GROUP BY LENGTH(body) AGGREGATE COUNT(*)", "FILTER id IN (1, 2)", "SCAN entries"),
            plan("SELECT LENGTH(body), COUNT(*) FROM entries WHERE id IN (1, 2) GROUP BY 1 HAVING COUNT(*) > 1 ORDER BY 2 DESC LIMIT 3"),
        )
        assertEquals(listOf("PROJECT body", "DISTINCT", "SCAN entries"), plan("SELECT DISTINCT body FROM entries"))
        // The lowest and highest value of an index are at its ends.
        assertEquals(listOf("PROJECT MIN(entry_date)", "AGGREGATE MIN(entry_date) (FIRST VALUE)", "SCAN entries USING INDEX db_autoindex_entries_1"), plan("SELECT MIN(entry_date) FROM entries"))
        assertEquals(listOf("PROJECT MAX(id)", "AGGREGATE MAX(id) (FIRST VALUE)", "SCAN entries REVERSE"), plan("SELECT MAX(id) FROM entries"))
        assertEquals("SCAN entries", plan("SELECT MIN(entry_date), MAX(entry_date) FROM entries").last())
        assertEquals("AGGREGATE MAX(body)", plan("SELECT MAX(body) FROM entries")[1])
    }

    @Test
    fun joinsUseIndexesAndTheOuterOrder() {
        diarySchema()
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value.trim() }
        val byDate = "SELECT e.id, i.filename FROM entries AS e LEFT JOIN images AS i ON i.entry_id = e.id AND i.sort_order > e.version WHERE e.entry_date >= '2026' AND i.id IS NULL ORDER BY e.entry_date"
        c.execute("CREATE INDEX images_entry ON images (entry_id, sort_order)")
        assertEquals(
            listOf(
                "PROJECT e.id, i.filename",
                "NESTED LOOP",
                "SEARCH entries AS e USING INDEX db_autoindex_entries_1 (entry_date >= '2026') FILTER e.entry_date >= '2026'",
                "LEFT SEARCH images AS i USING INDEX images_entry (entry_id = e.id AND sort_order > e.version) ON (i.entry_id = e.id) AND (i.sort_order > e.version) FILTER i.id IS NULL",
            ),
            plan(byDate),
        )
        // WHERE on the right table of a LEFT JOIN is not used to search for partners.
        assertEquals("LEFT SCAN images ON images.filename = entries.body FILTER images.entry_id = 3", plan("SELECT entries.id FROM entries LEFT JOIN images ON images.filename = entries.body WHERE images.entry_id = 3").last())
        assertTrue(plan("SELECT entries.id FROM entries JOIN images ON images.filename = entries.body WHERE images.entry_id = 3").last().startsWith("SEARCH images USING INDEX images_entry (entry_id = 3)"))
        assertTrue(plan("SELECT i.id FROM images i JOIN entries e ON i.entry_id = e.id ORDER BY i.id").none { it.startsWith("SORT") })
        assertTrue(plan("SELECT i.id FROM images i JOIN entries e ON i.entry_id = e.id ORDER BY e.id").any { it.startsWith("SORT") })
        assertTrue(plan("SELECT i.id FROM images i JOIN entries e ON i.entry_id = e.id ORDER BY i.id, e.id").any { it.startsWith("SORT") })
    }

    @Test
    fun joinErrors() {
        diarySchema()
        for ((sql, part) in listOf(
            "SELECT id FROM entries JOIN images ON entry_id = entries.id" to "ambiguous column name: id",
            "SELECT 1 FROM entries, entries" to "table name used more than once: entries",
            "SELECT 1 FROM entries JOIN images ON i.id = 1 JOIN images i ON TRUE" to "no such column: i.id",
            "SELECT x.* FROM entries" to "no such table: x",
            "SELECT entries.* FROM entries e" to "no such table: entries",
            "SELECT 1 FROM entries JOIN images ON 1" to "ON must be BOOLEAN",
            "SELECT 1 FROM entries e0" + (1..64).joinToString("") { ", entries e$it" } to "too many tables",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        for ((sql, part) in listOf(
            "SELECT 1 FROM entries JOIN images" to "needs an ON condition",
            "SELECT 1 FROM entries JOIN images USING (id)" to "USING is not supported",
            "SELECT 1 FROM entries CROSS JOIN images ON TRUE" to "takes no condition",
            "SELECT 1 FROM entries NATURAL JOIN images" to "NATURAL JOIN is not supported",
            "SELECT 1 FROM entries FULL JOIN images ON TRUE" to "FULL JOIN is not supported",
        )) {
            val e = assertFailsWith<SqlSyntaxException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
    }

    @Test
    fun joinPlaceholdersNamesAndEarlyClose() {
        diarySchema()
        for (i in 1..3) addEntry("2026-01-0$i", "b$i")
        c.execute("INSERT INTO images (entry_id, filename, original_name, created_at) VALUES (2, 'f', 'o', 't')")
        assertEquals(listOf(listOf(2L, "f")), rows("SELECT e.id, filename FROM entries e JOIN images i ON i.entry_id = e.id AND i.filename = ? WHERE e.entry_date > ?", "f", "2026"))
        c.prepare("SELECT e.*, i.id FROM entries e, images i").query().use { r ->
            assertEquals(listOf("id", "entry_date", "body", "version", "created_at", "updated_at", "id"), r.columns)
            assertTrue(r.next())
            assertEquals(1, db.openSnapshots())
        }
        assertEquals(0, db.openSnapshots())
    }

    /** The words of a join are not reserved: the catalog stores such names without quotes. */
    @Test
    fun joinWordsAreStillNames() {
        c.executeScript("CREATE TABLE left (id INTEGER PRIMARY KEY, inner TEXT, cross INTEGER, using INTEGER); INSERT INTO left (inner, cross) VALUES ('v', 1)")
        val sql = (c.queryList("SELECT sql FROM db_schema WHERE name = 'left'")[0][0] as SqlValue.Text).value
        assertFalse('"' in sql, sql)
        c.execute("ALTER TABLE left ADD COLUMN right INTEGER DEFAULT 2")
        assertEquals(listOf(listOf("v", 1L, 2L)), rows("SELECT inner, left.cross, right FROM left"))
        assertEquals(listOf(listOf(1L, 1L)), rows("SELECT left.id, l.id FROM left LEFT JOIN left AS l ON l.id = left.id"))
    }

    @Test
    fun explainShowsSubqueries() {
        diarySchema()
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value }
        assertEquals(
            listOf(
                "PROJECT id, (SUBQUERY 1)",
                "  FILTER (entry_date > 'x') AND EXISTS (SUBQUERY 2) AND (id IN (SUBQUERY 3))",
                "    SCAN entries",
                "SUBQUERY 1 (PER ROW)",
                "  PROJECT COUNT(*)",
                "    AGGREGATE COUNT(*)",
                "      FILTER id = entries.version",
                "        SEARCH images USING ROWID (id = entries.version)",
                "SUBQUERY 2 (ONCE)",
                "  PROJECT 1",
                "    SCAN images",
                "SUBQUERY 3 (ONCE)",
                "  PROJECT entry_id",
                "    SCAN images",
            ).joinToString("\n"),
            plan("SELECT id, (SELECT COUNT(*) FROM images WHERE images.id = version) FROM entries WHERE EXISTS (SELECT 1 FROM images) AND id IN (SELECT entry_id FROM images) AND entry_date > 'x'").joinToString("\n").replace(" USING INDEX db_autoindex_entries_1 (entry_date > 'x')", "").replace("SEARCH entries", "SCAN entries"),
        )
        assertTrue("  SEARCH entries USING ROWID (id = (SUBQUERY 1))" in plan("SELECT body FROM entries WHERE id = (SELECT MAX(id) FROM entries)").map { "  " + it.trim() })
    }

    @Test
    fun subqueryErrorsAndLimits() {
        diarySchema()
        addEntry("2026-01-01", "a")
        addEntry("2026-01-02", "b")
        for ((sql, part) in listOf(
            "SELECT (SELECT id, body FROM entries)" to "must have one column, not 2",
            "SELECT id IN (SELECT body FROM entries) FROM entries" to "cannot compare INTEGER with TEXT in IN",
            "SELECT body, (SELECT COUNT(*) FROM images WHERE entry_id = entries.id) FROM entries GROUP BY body" to "column id must be in GROUP BY",
            "SELECT (SELECT MAX(entries.id) FROM images) FROM entries" to "only columns from outside the subquery",
            "SELECT id FROM entries LIMIT (SELECT entries.id)" to "no such column: id",
            "CREATE TABLE z (x INTEGER CHECK (x IN (SELECT 1)))" to "subqueries are not allowed here",
            "UPDATE entries SET version = 1 RETURNING (SELECT 1)" to "subqueries are not allowed here",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { c.executeScript(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        assertTrue("more than one row" in assertFailsWith<SqlExecutionException> { rows("SELECT (SELECT id FROM entries)") }.message!!)
        fun nested(n: Int) = "SELECT " + "(SELECT ".repeat(n) + "1" + ")".repeat(n)
        assertEquals(listOf(listOf(1L)), rows(nested(32)))
        assertFailsWith<SqlSyntaxException> { rows(nested(33)) }
        assertEquals(listOf(listOf(2L)), rows("SELECT id FROM entries WHERE id IN (SELECT ? + 1) AND ? IN (SELECT body FROM entries)", 1, "a"))
        assertEquals(0, db.openSnapshots())
    }

    /** SQLite takes the alias, standard SQL the outer column: neither, so that nobody is surprised. */
    @Test
    fun aliasesInSubqueriesDoNotHideOuterColumns() {
        c.executeScript("CREATE TABLE a (id INTEGER PRIMARY KEY, y INTEGER); CREATE TABLE b (x INTEGER); INSERT INTO a VALUES (1, 5), (2, 6); INSERT INTO b VALUES (5), (7)")
        for (sql in listOf(
            "SELECT id, (SELECT b.x AS y FROM b WHERE y = 5) FROM a",
            "SELECT id, (SELECT b.x AS Y FROM b JOIN b AS c ON y = c.x) FROM a",
            "SELECT id, (SELECT b.x AS y FROM b GROUP BY b.x HAVING y = 5) FROM a",
            "SELECT id, (SELECT b.x AS y FROM b GROUP BY y + 0) FROM a",
            "SELECT id, (SELECT b.x AS y FROM b ORDER BY -y LIMIT 1) FROM a",
            "SELECT id, (SELECT b.x AS y FROM b WHERE EXISTS (SELECT 1 WHERE y = 5)) FROM a",
            "DELETE FROM a WHERE EXISTS (SELECT b.x AS y FROM b WHERE y = 5)",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { c.execute(sql) }
            assertTrue("write a.y" in e.message!!, "$sql: ${e.message}")
        }
        assertEquals(listOf(listOf(1L, 5L), listOf(2L, null)), rows("SELECT id, (SELECT b.x AS y FROM b WHERE b.x = a.y) FROM a ORDER BY id"))
        assertEquals(listOf(listOf(1L, 7L), listOf(2L, 7L)), rows("SELECT id, (SELECT b.x AS y FROM b ORDER BY y DESC LIMIT 1) FROM a ORDER BY id"))
        assertEquals(listOf(listOf(6L), listOf(7L)), rows("SELECT (SELECT y + 1 AS y) FROM a ORDER BY id"))
        // Its own column of that name comes first, as in SQLite.
        assertEquals(listOf(listOf(1L, 7L), listOf(2L, 7L)), rows("SELECT id, (SELECT -x AS x FROM b WHERE x = 7) + 14 FROM a ORDER BY id"))
    }

    /** A subquery that would fail if it ran shows whether the other conditions come first. */
    @Test
    fun subqueriesRunOnlyForRowsThatPassTheRest() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2)")
        val fails = "(SELECT x FROM a) = 1"
        assertFailsWith<SqlExecutionException> { rows("SELECT x FROM a WHERE $fails") }
        assertEquals(0, rows("SELECT x FROM a WHERE $fails AND x + 0 > 99").size)
        assertEquals(listOf(listOf(1L, null), listOf(2L, null)), rows("SELECT a.x, b.x FROM a LEFT JOIN a AS b ON $fails AND b.x + 0 > 99 ORDER BY a.x"))
        assertEquals(0, c.execute("UPDATE a SET x = 9 WHERE $fails AND x + 0 > 99").rowsAffected)
        assertEquals(0, c.execute("DELETE FROM a WHERE $fails AND x + 0 > 99").rowsAffected)
        assertEquals(1, c.execute("DELETE FROM a WHERE (SELECT COUNT(*) FROM a) = 2 AND x + 0 > 1").rowsAffected)
    }

    @Test
    fun existsComputesNoOutputs() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2)")
        val overflow = "9223372036854775807 + x"
        for (q in listOf("SELECT $overflow FROM a", "SELECT DISTINCT $overflow FROM a", "SELECT x FROM a ORDER BY $overflow", "SELECT x FROM a ORDER BY $overflow LIMIT 1 OFFSET 1")) {
            assertEquals(listOf(listOf(true)), rows("SELECT EXISTS ($q)"), q)
        }
        // With OFFSET, DISTINCT decides whether a row is left.
        assertEquals(listOf(listOf(true, false)), rows("SELECT EXISTS (SELECT 1 FROM a LIMIT 1 OFFSET 1), EXISTS (SELECT DISTINCT 1 FROM a LIMIT 1 OFFSET 1)"))
        assertEquals(listOf(listOf(false, false)), rows("SELECT EXISTS (SELECT DISTINCT x FROM a LIMIT 0), EXISTS (SELECT x FROM a ORDER BY x LIMIT 0)"))
    }

    /** What a subquery without outer columns returned must not outlive the run of the statement. */
    @Test
    fun preparedSubqueriesSeeLaterWrites() {
        diarySchema()
        c.prepare("SELECT (SELECT COUNT(*) FROM entries), 2 IN (SELECT id FROM entries)").let { ps ->
            fun run() = ps.query().use { r -> r.toList().map { row -> row.map { plain(it) } } }
            assertEquals(listOf(listOf(0L, false)), run())
            addEntry("2026-01-01", "a")
            addEntry("2026-01-02", "b")
            assertEquals(listOf(listOf(2L, true)), run())
        }
    }

    /** Unlike SQLite, whose UPDATE sees the rows it has already changed (PLAN.md 2.3). */
    @Test
    fun writesReadTheDataAsItWasAtTheirStart() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, p INTEGER); INSERT INTO a VALUES (1, 1), (2, 2), (3, 3)")
        c.execute("UPDATE a SET p = (SELECT SUM(q.p) FROM a AS q WHERE q.x <> a.x)")
        assertEquals(listOf(5L, 4L, 3L), rows("SELECT p FROM a ORDER BY x").map { it[0] })
        c.execute("DELETE FROM a WHERE (SELECT COUNT(*) FROM a AS q WHERE q.p > a.p) >= 1")
        assertEquals(listOf(listOf(1L, 5L)), rows("SELECT * FROM a"))
        c.execute("INSERT INTO a (p) VALUES ((SELECT COUNT(*) FROM a)), ((SELECT COUNT(*) FROM a))")
        assertEquals(listOf(5L, 1L, 1L), rows("SELECT p FROM a ORDER BY x").map { it[0] })
        val r = c.execute("INSERT INTO a (p) SELECT p + ? FROM a ORDER BY x", 10)
        assertEquals(3, r.rowsAffected)
        assertEquals(6, r.lastInsertRowid)
        assertEquals(listOf(listOf(7L, 15L)), rows("INSERT INTO a (p) SELECT p FROM a WHERE x = 4 RETURNING x, p"))
        assertEquals(0, c.execute("INSERT INTO a (p) SELECT p FROM a WHERE x = 99").rowsAffected)
        // A statement that fails halfway leaves nothing behind.
        assertFailsWith<ConstraintException> { c.execute("INSERT INTO a SELECT 14 - x, p FROM a ORDER BY x DESC") }
        assertEquals(7L, rows("SELECT COUNT(*) FROM a")[0][0])
        assertFailsWith<SqlSemanticException> { c.execute("INSERT INTO a (p) SELECT 'text'") }
        assertFailsWith<SqlSemanticException> { c.execute("INSERT INTO a (p) SELECT x, p FROM a") }
        assertEquals(
            listOf("INSERT INTO a", "  PROJECT p", "    FILTER x = 1", "      SEARCH a USING ROWID (x = 1)"),
            rows("EXPLAIN INSERT INTO a (p) SELECT p FROM a WHERE x = 1").map { it[0] },
        )
        c.executeScript("CREATE TABLE b (x INTEGER PRIMARY KEY, later INTEGER); INSERT INTO b VALUES (1, 0), (2, 0), (3, 0)")
        c.execute("INSERT INTO b (later) SELECT (SELECT COUNT(*) FROM b AS q WHERE q.x > b.x) FROM b ORDER BY x")
        assertEquals(listOf(2L, 1L, 0L), rows("SELECT later FROM b WHERE x > 3 ORDER BY x").map { it[0] })
        repeat(8) { c.execute("INSERT INTO b (later) SELECT later FROM b") }
        assertEquals(6L * 256, rows("SELECT COUNT(*) FROM b")[0][0])
        assertTrue(rows("EXPLAIN UPDATE a SET p = (SELECT MAX(p) FROM a)").any { it[0] == "SUBQUERY 1 (ONCE)" })
        assertEquals(listOf(listOf("ok")), rows("PRAGMA integrity_check"))
    }

    @Test
    fun explainShowsQueriesInFrom() {
        diarySchema()
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value }
        assertEquals(
            listOf(
                "PROJECT e.id, x.n",
                "  NESTED LOOP",
                "    SCAN entries AS e",
                "    LEFT SCAN (SUBQUERY 1) AS x ON x.entry_id = e.id",
                "SUBQUERY 1 (ONCE)",
                "  PROJECT entry_id, COUNT(*)",
                "    GROUP BY entry_id AGGREGATE COUNT(*)",
                "      SCAN images",
            ),
            plan("SELECT e.id, x.n FROM entries e LEFT JOIN (SELECT entry_id, COUNT(*) AS n FROM images GROUP BY entry_id) AS x ON x.entry_id = e.id"),
        )
        // The order of a query in FROM is not relied on, and neither is there a shortcut for MIN.
        assertTrue(plan("SELECT id FROM (SELECT id FROM entries) x ORDER BY id LIMIT 1").any { it.trim() == "SORT id" })
        assertTrue(plan("SELECT MIN(id) FROM (SELECT id FROM entries) x").none { "FIRST VALUE" in it })
        val inner = plan("SELECT (SELECT COUNT(*) FROM (SELECT 1 FROM images WHERE entry_id = entries.id) x) FROM entries")
        assertTrue("SUBQUERY 1 (PER ROW)" in inner && "SUBQUERY 2 (PER ROW)" in inner, inner.joinToString("\n"))
        // The table beside it can still be searched with its values.
        assertTrue(plan("SELECT 1 FROM (SELECT 1 AS k) x JOIN entries e ON e.id = x.k").any { it.trim().startsWith("SEARCH entries AS e USING ROWID (id = x.k)") })
    }

    @Test
    fun queryInFromErrors() {
        diarySchema()
        for ((sql, part) in listOf(
            "SELECT a FROM (SELECT 1 AS a, 2 AS a) x" to "ambiguous column name: a",
            "SELECT x.a FROM (SELECT 1 AS a, 2 AS A) x" to "ambiguous column name: x.a",
            "SELECT 1 FROM entries e, (SELECT e.id) x" to "no such column: id",
            "SELECT 1 FROM entries x, (SELECT 1) x" to "table name used more than once: x",
            "SELECT * FROM (SELECT 'a' AS v) x WHERE v = 1" to "cannot compare TEXT with INTEGER",
            "SELECT (SELECT y FROM (SELECT version AS y FROM entries WHERE y = 1) q) FROM (SELECT 1 AS y) o" to "write o.y",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        for ((sql, part) in listOf(
            "SELECT 1 FROM (SELECT 1)" to "needs a name",
            "SELECT 1 FROM (SELECT 1) WHERE 1 = 1" to "needs a name",
            "SELECT 1 FROM (entries)" to "only a query",
            "SELECT 1 FROM (SELECT 1) AS x (a)" to "column names after an alias",
            "SELECT 1 FROM " + "(SELECT 1 FROM ".repeat(33) + "entries" + ") x".repeat(33) to "nested too deeply",
        )) {
            val e = assertFailsWith<SqlSyntaxException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        assertEquals(listOf(listOf(3L)), rows("SELECT a + ? FROM (SELECT ? + 1 AS a) x", 1, 1))
        assertTrue("could not determine the type" in assertFailsWith<SqlSemanticException> { rows("SELECT a + 1 FROM (SELECT ? AS a) x", 1) }.message!!)
    }

    /** A query that fails on its third row shows how far it was read. */
    @Test
    fun queriesInFromAreReadOnlyAsFarAsNeeded() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2), (3)")
        val fails = "(SELECT 9223372036854775805 + x AS y, x FROM a) AS q"
        assertFailsWith<SqlExecutionException> { rows("SELECT x FROM $fails WHERE y > 0") }
        assertEquals(listOf(listOf(1L), listOf(2L)), rows("SELECT x FROM $fails WHERE y > 0 LIMIT 2"))
        // Nothing to join it with: never read.
        assertEquals(0, rows("SELECT 1 FROM a JOIN $fails ON y > 0 WHERE a.x > 99").size)
        c.prepare("SELECT * FROM (SELECT x FROM a) q").query().use { r ->
            assertTrue(r.next())
            assertEquals(1, db.openSnapshots())
        }
        c.prepare("SELECT * FROM a JOIN (SELECT x FROM a) q ON TRUE").query().use { r -> assertTrue(r.next()) }
        assertEquals(0, db.openSnapshots())
    }

    /** Rows kept for one run of a statement, or of a subquery, must not be used in the next. */
    @Test
    fun rowsOfQueriesInFromAreKeptForOneRunOnly() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2)")
        val ps = c.prepare("SELECT COUNT(*), SUM(q.x) FROM a JOIN (SELECT x FROM a) q ON TRUE")
        fun run() = ps.query().use { r -> r.toList().single().map { plain(it) } }
        assertEquals(listOf<Any?>(4L, 6L), run())
        c.execute("INSERT INTO a VALUES (3)")
        assertEquals(listOf<Any?>(9L, 18L), run())
        assertEquals(
            listOf(listOf(1L, 3L), listOf(2L, 6L), listOf(3L, 9L)),
            rows("SELECT x, (SELECT SUM(q.y) FROM a AS b JOIN (SELECT a.x AS y) q ON TRUE) FROM a ORDER BY x"),
        )
    }

    @Test
    fun withErrors() {
        diarySchema()
        for ((sql, part) in listOf(
            "WITH a AS (SELECT id FROM a) SELECT 1" to "a is read in WITH before it is complete",
            "WITH entries AS (SELECT id FROM entries) SELECT 1" to "entries is read in WITH before it is complete",
            "WITH a AS (SELECT id FROM images), images AS (SELECT 1 AS id) SELECT 1" to "images is read in WITH before it is complete",
            "WITH a AS (SELECT 1), A AS (SELECT 2) SELECT 1" to "defines A more than once",
            "WITH a (x) AS (SELECT 1, 2) SELECT 1" to "a has 1 column names for 2 columns",
            "WITH a (x, x) AS (SELECT 1, 2) SELECT x FROM a" to "ambiguous column name: x",
            "SELECT (WITH a AS (SELECT version AS v) SELECT v FROM a) FROM entries" to "a in WITH uses entries.version of the query around it",
            "SELECT 1 FROM (WITH a AS (SELECT 1 AS v) SELECT v FROM a) x, a" to "no such table: a",
            "WITH a AS (SELECT 1 AS id) UPDATE a SET id = 2" to "no such table: a",
            "WITH a AS (SELECT 1 AS id) SELECT entries.id FROM a" to "no such column: entries.id",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { c.execute(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        for ((sql, part) in listOf(
            "WITH a AS NOT MATERIALIZED (SELECT 1) SELECT 1" to "MATERIALIZED is not supported",
            "WITH a AS (DELETE FROM entries) SELECT 1" to "only a SELECT",
            "WITH a AS (SELECT 1) DROP TABLE entries" to "after WITH",
        )) {
            val e = assertFailsWith<SqlSyntaxException>(sql) { c.execute(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
    }

    /** WITH is not reserved: the catalog stores such names without quotes. */
    @Test
    fun withIsStillAName() {
        c.executeScript("CREATE TABLE with (id INTEGER PRIMARY KEY, with INTEGER, recursive INTEGER); INSERT INTO with (with, recursive) VALUES (4, 5)")
        val sql = (c.queryList("SELECT sql FROM db_schema WHERE name = 'with'")[0][0] as SqlValue.Text).value
        assertFalse('"' in sql, sql)
        c.execute("ALTER TABLE with ADD COLUMN x INTEGER DEFAULT 2")
        assertEquals(listOf(listOf(4L, 5L, 5L, true)), rows("SELECT with, (with + 1), (with) + 1, 4 IN (with, 9) FROM with"))
        assertEquals(listOf(listOf(4L)), rows("WITH with AS (SELECT with FROM (SELECT 4 AS with) x) SELECT with FROM with"))
        assertEquals(listOf(listOf(1L)), rows("WITH recursive AS (SELECT 1 AS v) SELECT v FROM recursive"))
        assertEquals(listOf(listOf(1L)), rows("WITH recursive (v) AS (SELECT 1) SELECT v FROM recursive"))
        assertEquals(listOf(1L, 2L), rows("WITH RECURSIVE recursive (v) AS (SELECT 1 UNION ALL SELECT v + 1 FROM recursive WHERE v < 2) SELECT v FROM recursive").map { it[0] })
    }

    /** One that is read twice is computed once, whoever reads it; one that is not read, never. */
    @Test
    fun queriesOfWithAreComputedOnce() {
        diarySchema()
        addEntry("2026-01-01", "a")
        fun plan(sql: String) = c.queryList("EXPLAIN $sql").map { (it[0] as SqlValue.Text).value }
        assertEquals(
            listOf(
                "PROJECT a.v, x.v, (SUBQUERY 1)",
                "  NESTED LOOP",
                "    SCAN (CTE a)",
                "    SCAN (CTE a) AS x",
                "SUBQUERY 1 (ONCE)",
                "  PROJECT v",
                "    SCAN (CTE a #2)",
                "CTE a (ONCE)",
                "  PROJECT id",
                "    SCAN entries",
                "CTE a #2 (ONCE)",
                "  PROJECT 2",
                "    ONE ROW",
            ),
            plan("WITH a AS (SELECT id AS v FROM entries) SELECT a.v, x.v, (WITH a AS (SELECT 2 AS v) SELECT v FROM a) FROM a, a AS x"),
        )
        val fails = "SELECT 9223372036854775807 + id AS v FROM entries"
        assertEquals(listOf(listOf(1L)), rows("WITH a AS ($fails) SELECT 1"))
        assertFailsWith<SqlExecutionException> { rows("WITH a AS ($fails) SELECT v FROM a") }
        // 2^30 rows if every reader ran the query again; the binder must not repeat its work either.
        val chain = (1..30).joinToString(", ") { "c$it AS (SELECT p.v + q.v AS v FROM c${it - 1} p JOIN c${it - 1} q ON TRUE)" }
        assertEquals(listOf(listOf(1L shl 30)), rows("WITH c0 AS (SELECT 1 AS v), $chain SELECT v FROM c30"))
        assertEquals(0, db.openSnapshots())
    }

    @Test
    fun withInPreparedStatementsAndWrites() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, p INTEGER); INSERT INTO a VALUES (1, 1), (2, 2), (3, 3)")
        val ps = c.prepare("WITH s AS (SELECT SUM(p) AS v FROM a WHERE x > ?) SELECT s.v, t.v FROM s, s AS t")
        fun run() = ps.bindAll(1).query().use { r -> r.toList().single().map { plain(it) } }
        assertEquals(listOf<Any?>(5L, 5L), run())
        // Every row gets the value from the start of the statement.
        c.execute("WITH s AS (SELECT SUM(p) AS v FROM a) UPDATE a SET p = p + (SELECT v FROM s)")
        assertEquals(listOf(7L, 8L, 9L), rows("SELECT p FROM a ORDER BY x").map { it[0] })
        assertEquals(listOf<Any?>(17L, 17L), run())
        assertEquals(3, c.execute("WITH s AS (SELECT * FROM a) INSERT INTO a (p) SELECT p FROM s").rowsAffected)
        assertEquals(listOf(listOf(7L, 4L)), rows("WITH s AS (SELECT MIN(x) + 3 AS v FROM a) INSERT INTO a (p) SELECT v FROM s RETURNING x, p"))
        assertEquals(6, c.execute("WITH s AS (SELECT MAX(x) AS v FROM a) DELETE FROM a WHERE x < (SELECT v FROM s)").rowsAffected)
        assertEquals(listOf(listOf(7L)), rows("SELECT x FROM a"))
        assertEquals(0, db.openSnapshots())
    }

    /** How often tables are read shows whether the rows of a query are kept: reading them again gives the same result. */
    @Test
    fun rowsOfQueriesAreNotComputedAgain() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); CREATE TABLE b (y INTEGER); INSERT INTO a VALUES (1), (2), (3); INSERT INTO b VALUES (1), (2)")
        /** How often the statement reads b. */
        fun reads(sql: String): Int {
            val snapshot = db.store.acquire()
            try {
                val catalog = db.catalog(snapshot)
                val b = catalog.table("b")!!.treeId
                var n = 0
                val counting = object : TreeSource by snapshot {
                    override fun tree(id: Int): TreeReader { if (id == b) n++; return snapshot.tree(id) }
                }
                val parsed = Parser.parse(sql)
                val plan = Binder(catalog, parsed.parameterCount).bindSelect(parsed.statement as Select).plan
                db.executor.select(counting, plan, db.executor.evaluator(counting, emptyList())).toList()
                return n
            } finally {
                db.store.release(snapshot)
            }
        }
        assertEquals(1, reads("SELECT * FROM (SELECT y FROM b) q JOIN a ON TRUE"))
        assertEquals(1, reads("SELECT * FROM a JOIN (SELECT y FROM b) q ON TRUE"))
        assertEquals(1, reads("WITH q AS (SELECT y FROM b) SELECT (SELECT MAX(y) FROM q), (SELECT MIN(y) FROM q), y FROM q"))
        assertEquals(1, reads("WITH q AS (SELECT y FROM b), r AS (SELECT y FROM q) SELECT (SELECT MAX(y) FROM r), y FROM q"))
        // In a subquery that runs for each of the three rows of a.
        assertEquals(1, reads("SELECT (SELECT COUNT(*) FROM (SELECT y FROM b) q WHERE q.y = x) FROM a"))
        assertEquals(1, reads("SELECT (WITH q AS (SELECT y FROM b) SELECT COUNT(*) FROM q WHERE q.y = x) FROM a"))
        assertEquals(3, reads("SELECT (SELECT COUNT(*) FROM (SELECT y FROM b WHERE y = x) q) FROM a"))
        // In a SELECT that runs for each row of a recursion.
        val numbers = "r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r JOIN"
        assertEquals(1, reads("WITH RECURSIVE q AS (SELECT y FROM b), $numbers q ON y = 1 WHERE n < 9) SELECT n FROM r"))
        assertEquals(1, reads("WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM (SELECT y FROM b) q JOIN r ON y = 1 WHERE n < 9) SELECT n FROM r"))
        assertEquals(1, reads("WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + (SELECT MIN(y) FROM b) FROM r WHERE n < 9) SELECT n FROM r"))
        assertEquals(1, reads("WITH RECURSIVE r (n) AS (SELECT y FROM b UNION ALL SELECT n + 1 FROM r WHERE n < 9) SELECT p.n FROM r p JOIN r q ON TRUE"))
        assertEquals(3, reads("SELECT (SELECT COUNT(*) FROM a AS p JOIN (SELECT y FROM b WHERE y = a.x) q ON TRUE) FROM a"))
    }

    @Test
    fun queriesThatReadEachOtherHaveALimit() {
        c.executeScript("CREATE TABLE a (x INTEGER); INSERT INTO a VALUES (1), (2)")
        // [n] queries, each reading the one before, and the statement's own.
        fun chain(n: Int, next: (String) -> String) =
            "WITH c1 AS (SELECT x FROM a)" + (2..n).joinToString("") { ", c$it AS (${next("c${it - 1}")})" }
        val forms = listOf<(String) -> String>(
            { "SELECT x FROM $it" },
            { "SELECT x FROM $it ORDER BY x" },
            { "SELECT p.x FROM $it p JOIN $it q ON p.x = q.x" },
            { "SELECT x FROM a WHERE x <= (SELECT MAX(x) FROM $it)" },
        )
        for ((i, form) in forms.withIndex()) {
            // The last form has a subquery at each step, which counts too.
            val most = if (i == 3) Binder.MAX_DEPTH / 2 else Binder.MAX_DEPTH - 1
            assertEquals(listOf(listOf<Any?>(2L)), rows(chain(most, form) + " SELECT COUNT(*) FROM c$most"), "form $i")
            val e = assertFailsWith<SqlSemanticException>("form $i") { rows(chain(most + 1, form) + " SELECT COUNT(*) FROM c${most + 1}") }
            assertTrue("read each other" in e.message!!, e.message)
        }
        val deep = chain(Binder.MAX_DEPTH, forms[0])
        assertFailsWith<SqlSemanticException> { c.execute("$deep DELETE FROM a WHERE x IN (SELECT x FROM c${Binder.MAX_DEPTH})") }
        // Many queries beside each other are not deep.
        val many = (1..300).joinToString(", ") { "c$it AS (SELECT x FROM a)" }
        assertEquals(listOf(listOf<Any?>(2L)), rows("WITH $many, s AS (SELECT x FROM c300) SELECT COUNT(*) FROM s WHERE x <= (SELECT MAX(x) FROM c1)"))
    }

    @Test
    fun columnsHaveALimit() {
        fun columns(n: Int) = (1..n).joinToString(", ") { "$it AS c$it" }
        assertEquals(Binder.MAX_COLUMNS, rows("SELECT ${columns(Binder.MAX_COLUMNS)}").single().size)
        val half = "(SELECT ${columns(Binder.MAX_COLUMNS / 2)})"
        assertEquals(Binder.MAX_COLUMNS, rows("SELECT * FROM $half p, $half q").single().size)
        val doubling = "WITH d0 AS (SELECT 1 AS x)" + (1..30).joinToString("") { ", d$it AS (SELECT * FROM d${it - 1} p, d${it - 1} q)" }
        for ((sql, message) in listOf(
            "SELECT ${columns(Binder.MAX_COLUMNS + 1)}" to "too many columns in the result",
            "SELECT *, 1 FROM $half p, $half q" to "too many columns in the result",
            "SELECT 1 FROM $half p, $half q, (SELECT 1 AS z) r" to "too many columns in FROM",
            "$doubling SELECT COUNT(*) FROM d30" to "too many columns in FROM",
        )) {
            val e = assertFailsWith<SqlSemanticException> { rows(sql) }
            assertTrue(message in e.message!!, e.message)
        }
    }

    @Test
    fun combinedQueries() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, p INTEGER, except TEXT); INSERT INTO a VALUES (1, 1, 'i'), (2, NULL, 'j'), (3, NULL, 'k'), (4, 1, 'l')")
        // From left to right, INTERSECT too.
        assertEquals(listOf(listOf<Any?>(2L)), rows("SELECT 1 UNION SELECT 2 INTERSECT SELECT 2"))
        // The last one that removes equal rows does it for all before it.
        assertEquals(listOf(1L, 1L, 2L), rows("SELECT 1 AS v UNION SELECT 1 UNION ALL SELECT 1 UNION ALL SELECT 2 ORDER BY v").map { it[0] })
        assertEquals(listOf(1L, 2L), rows("SELECT 1 AS v UNION ALL SELECT 1 UNION ALL SELECT 2 UNION SELECT 2 ORDER BY 1").map { it[0] })
        assertEquals(listOf(null, 1L), rows("SELECT p FROM a EXCEPT SELECT 5 ORDER BY p").map { it[0] })
        assertEquals(listOf(listOf<Any?>(null)), rows("SELECT p FROM a INTERSECT SELECT NULL"))
        assertEquals(listOf("i", "x"), rows("SELECT except FROM a WHERE x = 1 UNION SELECT 'x' ORDER BY except").map { it[0] })
        assertEquals(listOf(listOf<Any?>(null, 1L), listOf<Any?>("t", null)), rows("SELECT NULL AS n, 1 AS m UNION ALL SELECT 't', NULL ORDER BY n"))
        // INTERSECT and EXCEPT are still names (not in SQLite).
        assertEquals(listOf(1L, 2L), rows("SELECT 1 AS intersect UNION SELECT 2 ORDER BY intersect").map { it[0] })
        // Placeholders get their type from the column they go to, or from the queries before.
        assertEquals(listOf(1L, 7L), rows("SELECT 1 AS v UNION SELECT ? ORDER BY v", 7).map { it[0] })
        assertEquals(listOf(5L, 6L), rows("SELECT x FROM a WHERE x IN (SELECT ? UNION SELECT 9) UNION ALL SELECT 5 UNION ALL SELECT 6 ORDER BY x", 99).map { it[0] })
        assertEquals(2, c.execute("INSERT INTO a (x, except) SELECT ?, 'm' UNION ALL SELECT x + 10, except FROM a WHERE x = ?", 9, 1).rowsAffected)
        c.execute("CREATE TABLE s (t TEXT)")
        assertEquals(2, c.execute("INSERT INTO s SELECT NULL UNION SELECT ?", "zz").rowsAffected)
        assertEquals(listOf(null, "zz"), rows("SELECT t FROM s ORDER BY t").map { it[0] })
        // Two equal rows are one, and OFFSET skips it. In EXISTS, SQLite leaves DISTINCT out and finds the other.
        for (q in listOf("SELECT DISTINCT p FROM a WHERE p = 1 UNION ALL SELECT p FROM a WHERE p > 9", "SELECT p FROM a WHERE p > 9 UNION ALL SELECT DISTINCT p FROM a WHERE p = 1")) {
            assertEquals(listOf(listOf<Any?>(false)), rows("SELECT EXISTS ($q LIMIT 2 OFFSET 1)"))
            assertEquals(0, rows("$q LIMIT 2 OFFSET 1").size)
        }
        // It reads what was there at the start.
        assertEquals(6, c.execute("INSERT INTO a (p) SELECT x FROM a UNION ALL SELECT 0 FROM a WHERE x < 0").rowsAffected)
        assertEquals(12L, rows("SELECT COUNT(*) FROM (SELECT x FROM a UNION SELECT x FROM a) q")[0][0])
        val ps = c.prepare("SELECT x FROM a WHERE x > ? EXCEPT SELECT x FROM a WHERE x > ? ORDER BY 1")
        for (n in listOf(1, 2)) assertEquals(listOf(n + 1L), ps.bindAll(n, n + 1).query().use { r -> r.toList().map { plain(it[0]) } })
        assertEquals(0, db.openSnapshots())
    }

    @Test
    fun combinedQueryErrors() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, y TEXT)")
        for ((sql, part) in listOf(
            "SELECT 1 UNION SELECT 1, 2" to "the queries around UNION have 1 and 2 columns",
            "SELECT x, y FROM a EXCEPT SELECT x, x FROM a" to "column 2 (y) of the queries around EXCEPT is TEXT and INTEGER",
            "SELECT NULL UNION SELECT 1 UNION SELECT 'a'" to "is INTEGER and TEXT",
            "SELECT x FROM a UNION SELECT 1 ORDER BY x + 1" to "can only use the names",
            "SELECT x FROM a UNION SELECT x AS z FROM a ORDER BY z" to "can only use the names",
            "SELECT x FROM a UNION SELECT 1 ORDER BY a.x" to "can only use the names",
            "SELECT x FROM a UNION SELECT 1 ORDER BY 2" to "out of range",
            "SELECT 1 AS v, 2 AS v UNION SELECT 1, 2 ORDER BY v" to "ambiguous column name: v",
            "SELECT 1 UNION SELECT x" to "no such column: x",
            "SELECT x FROM a UNION SELECT a.x" to "no such column: x",
            "SELECT ? UNION SELECT 1" to "could not determine the type",
            "SELECT (SELECT 1, 2 UNION SELECT 1, 2)" to "must have one column",
            "INSERT INTO a (x) SELECT 1 UNION SELECT 'a'" to "is INTEGER and TEXT",
        )) {
            val e = assertFailsWith<SqlSemanticException>(sql) { c.prepare(sql).let { if (it.returnsRows) it.query() else it.execute() } }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        for ((sql, part) in listOf(
            "SELECT 1 INTERSECT ALL SELECT 1" to "INTERSECT ALL is not supported",
            "SELECT 1 EXCEPT ALL SELECT 1" to "EXCEPT ALL is not supported",
            "SELECT 1 ORDER BY 1 UNION SELECT 2" to "after the last SELECT",
            "SELECT 1 LIMIT 1 EXCEPT SELECT 2" to "after the last SELECT",
            "SELECT 1 UNION (SELECT 2)" to "expected SELECT after UNION",
            "SELECT 1 UNION WITH a AS (SELECT 1) SELECT 2" to "expected SELECT after UNION",
        )) {
            val e = assertFailsWith<SqlSyntaxException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
    }

    @Test
    fun combinedQueriesRunOnlyAsFarAsNeeded() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2)")
        // Each fails when it is run, the second already before its first row.
        for (fails in listOf("SELECT 9223372036854775807 + x FROM a", "SELECT MAX(9223372036854775807 + x) FROM a")) {
            for (op in listOf("UNION", "UNION ALL")) {
                assertEquals(2, rows("SELECT x FROM a $op $fails LIMIT 2").size)
                assertFailsWith<SqlExecutionException> { rows("SELECT x FROM a $op $fails LIMIT 3") }
                assertEquals(listOf(listOf<Any?>(true)), rows("SELECT EXISTS (SELECT x FROM a $op $fails)"))
            }
        }
        assertEquals(
            listOf(
                "PROJECT x", "  LIMIT 3", "    SORT x", "      COMBINE", "        PROJECT x", "          SCAN a",
                "        UNION ALL", "        PROJECT x", "          FILTER x = 1", "            SEARCH a USING ROWID (x = 1)", "        EXCEPT", "        PROJECT (SUBQUERY 1)", "          ONE ROW",
                "SUBQUERY 1 (ONCE)", "  PROJECT 2", "    ONE ROW",
            ),
            c.queryList("EXPLAIN SELECT x FROM a UNION ALL SELECT x FROM a WHERE x = 1 EXCEPT SELECT (SELECT 2) ORDER BY x LIMIT 3").map { plain(it[0]) },
        )
        c.prepare("SELECT x FROM a UNION ALL SELECT x FROM a").query().use { r -> assertTrue(r.next()) }
        assertEquals(0, db.openSnapshots())
    }

    @Test
    fun combinedQueriesHaveALimit() {
        for (op in listOf("UNION ALL", "UNION", "INTERSECT", "EXCEPT")) {
            fun chain(n: Int) = (1..n).joinToString(" $op ") { "SELECT ${if (op == "INTERSECT") 1 else it} AS v" }
            val expected = if (op.startsWith("UNION")) Binder.MAX_TERMS.toLong() else 1L
            assertEquals(expected, rows("SELECT COUNT(*) FROM (${chain(Binder.MAX_TERMS)}) q")[0][0], op)
            assertTrue("too many queries combined" in assertFailsWith<SqlSemanticException> { rows(chain(Binder.MAX_TERMS + 1)) }.message!!)
        }
        // As deep as queries may read each other, each of them combined.
        val n = Binder.MAX_DEPTH - 1
        for (op in listOf("UNION", "EXCEPT")) {
            val deep = (1..n).joinToString(", ") { "c$it AS (SELECT v FROM c${it - 1} $op SELECT 0 $op SELECT 0)" }.replace("FROM c0", "FROM (SELECT 1 AS v) z")
            assertEquals(if (op == "UNION") 2L else 1L, rows("WITH ${deep.replace("c1 AS (SELECT v FROM (SELECT 1 AS v) z", "c1 AS (SELECT 1 AS v")} SELECT COUNT(*) FROM c$n")[0][0])
        }
    }

    private val numbers = "WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r"

    @Test
    fun recursiveQueries() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, p INTEGER); INSERT INTO a VALUES (1, NULL), (2, 1), (3, 1), (4, 2)")
        assertEquals(listOf(1L, 2L, 3L), rows("$numbers WHERE n < 3) SELECT n FROM r ORDER BY n").map { it[0] })
        val ps = c.prepare("WITH RECURSIVE r (x, depth) AS (SELECT x, 0 FROM a WHERE x = ? UNION ALL SELECT a.x, depth + 1 FROM r JOIN a ON a.p = r.x) SELECT COUNT(*), MAX(depth) FROM r")
        fun run() = ps.bindAll(1).query().use { r -> r.toList().single().map { plain(it) } }
        assertEquals(listOf<Any?>(4L, 2L), run())
        c.execute("INSERT INTO a VALUES (5, 4)")
        assertEquals(listOf<Any?>(5L, 3L), run())
        // A cycle: UNION ends, as it knows the first rows too, and NULL equals NULL.
        c.execute("UPDATE a SET p = 5 WHERE x = 1")
        assertEquals(5L, rows("WITH RECURSIVE r (x, z) AS (SELECT 1, p FROM a WHERE p = 99 UNION SELECT 1, NULL UNION SELECT a.x, NULL FROM r JOIN a ON a.p = r.x) SELECT COUNT(*) FROM r")[0][0])
        // It reads what was there at the start.
        assertEquals(5, c.execute("WITH RECURSIVE r (x) AS (SELECT 1 UNION SELECT a.x FROM r JOIN a ON a.p = r.x) INSERT INTO a (p) SELECT x FROM r").rowsAffected)
        assertEquals(listOf(7L, 8L), rows("WITH RECURSIVE r (n) AS (SELECT 7 UNION ALL SELECT ? FROM r WHERE n = 7) SELECT n FROM r ORDER BY n", 8).map { it[0] })
        assertEquals(0, db.openSnapshots())
    }

    /** Nothing in a recursion may call itself for each row, and each of its rows is read once. */
    @Test
    fun recursionCanBeLong() {
        assertEquals(listOf(listOf(100_000L, 100_000L)), rows("$numbers WHERE n < 100000) SELECT COUNT(*), MAX(n) FROM r"))
    }

    @Test
    fun recursiveQueriesRunOnlyAsFarAsNeeded() {
        assertEquals(listOf(1L, 2L, 3L), rows("$numbers) SELECT n FROM r LIMIT 3").map { it[0] })
        assertEquals(3L, rows("$numbers LIMIT 3) SELECT COUNT(*) FROM r p JOIN r q ON p.n = q.n")[0][0])
        assertEquals(listOf(listOf<Any?>(true)), rows("$numbers) SELECT EXISTS (SELECT 1 FROM r WHERE n = 50)"))
        // The third row fails.
        val fails = "WITH RECURSIVE r (n) AS (SELECT 9223372036854775806 UNION ALL SELECT n + 1 FROM r) SELECT n FROM r"
        assertEquals(2, rows("$fails LIMIT 2").size)
        assertFailsWith<SqlExecutionException> { rows("$fails LIMIT 3") }
        // Nor are the rows of one turn computed before they are asked for.
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY); INSERT INTO a VALUES (1), (2), (3)")
        for (turn in listOf("SELECT 9223372036854775805 + x FROM a UNION ALL SELECT n FROM r", "SELECT 0 UNION ALL SELECT 9223372036854775805 + x FROM r JOIN a ON TRUE")) {
            val most = if ("SELECT 0" in turn) 3 else 2
            assertEquals(most, rows("WITH RECURSIVE r (n) AS ($turn) SELECT n FROM r LIMIT $most").size)
            assertFailsWith<SqlExecutionException> { rows("WITH RECURSIVE r (n) AS ($turn) SELECT n FROM r LIMIT ${most + 1}") }
        }
        c.prepare("$numbers) SELECT n FROM r").query().use { r -> assertTrue(r.next()) }
        assertEquals(0, db.openSnapshots())
    }

    @Test
    fun recursionsHaveALimit() {
        Database.inMemory(DatabaseOptions(maxRecursiveRows = 10, maxRecursiveText = 31)).use { small ->
            small.withConnection { c ->
                fun count(sql: String) = c.queryList(sql).size
                assertEquals(10, count("$numbers WHERE n < 10) SELECT n FROM r"))
                assertEquals(10, count("$numbers) SELECT n FROM r LIMIT 10"))
                for (sql in listOf("$numbers WHERE n < 11) SELECT n FROM r", "$numbers) SELECT n FROM r LIMIT 11", "$numbers LIMIT 3 OFFSET 8) SELECT n FROM r")) {
                    assertTrue("more than 10 rows" in assertFailsWith<SqlExecutionException>(sql) { count(sql) }.message!!)
                }
                // Rows that are left out do not count.
                assertEquals(10, count("WITH RECURSIVE r (n) AS (SELECT 0 UNION SELECT (n + m) % 10 FROM r, (SELECT 1 AS m UNION SELECT 2 UNION SELECT 3) q) SELECT n FROM r"))
                // 1 + 2 + 4 + 8 + 16 = 31 characters.
                val doubling = "WITH RECURSIVE r (n, t) AS (SELECT 1, 'x' UNION ALL SELECT n + 1, t || t FROM r WHERE n < ?) SELECT n FROM r"
                assertEquals(5, c.prepare(doubling).bindAll(5).query().use { it.toList().size })
                val e = assertFailsWith<SqlExecutionException> { c.prepare(doubling).bindAll(6).query().use { it.toList() } }
                assertTrue("more than 31 characters" in e.message!!, e.message)
                assertFailsWith<SqlExecutionException> { count("WITH RECURSIVE r (n, t) AS (SELECT 1, X'${"00".repeat(16)}' UNION ALL SELECT n + 1, t FROM r WHERE n < 2) SELECT n FROM r") }
            }
            assertEquals(0, small.openSnapshots())
        }
    }

    @Test
    fun recursiveQueryErrors() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, y TEXT)")
        val onlyThere = "only in the FROM of its last SELECT"
        for ((query, part) in listOf(
            "SELECT n FROM r" to onlyThere,
            "SELECT n FROM r UNION ALL SELECT 1" to onlyThere,
            "SELECT 1 UNION ALL SELECT n FROM r UNION ALL SELECT n FROM r" to onlyThere,
            "SELECT 1 INTERSECT SELECT n FROM r" to onlyThere,
            "SELECT 1 EXCEPT SELECT n FROM r" to onlyThere,
            "SELECT 1 UNION ALL SELECT (SELECT n FROM r)" to onlyThere,
            "SELECT 1 UNION ALL SELECT n FROM r WHERE EXISTS (SELECT 1 FROM r)" to onlyThere,
            "SELECT 1 UNION ALL SELECT n FROM (SELECT n FROM r) q" to onlyThere,
            "SELECT 1 UNION ALL SELECT p.n FROM r p, r q" to "only once",
            "SELECT 1 UNION ALL SELECT x FROM a LEFT JOIN r ON n = x" to "right of a LEFT JOIN",
            "SELECT 1 UNION ALL SELECT MAX(n) FROM r" to "aggregates or GROUP BY",
            "SELECT 1 UNION ALL SELECT n FROM r GROUP BY n" to "aggregates or GROUP BY",
            "SELECT 1 UNION ALL SELECT DISTINCT n FROM r" to "DISTINCT",
            "SELECT 1 UNION ALL SELECT n FROM r ORDER BY 1" to "ORDER BY",
            "SELECT 1 UNION ALL SELECT n, 1 FROM r" to "have 1 and 2 columns",
            "SELECT 1 UNION ALL SELECT 'a' FROM r" to "is INTEGER and TEXT",
            "SELECT NULL UNION ALL SELECT 1 FROM r" to "column 1 (n) of r is always NULL in its first SELECT",
            "SELECT 1, 2 UNION ALL SELECT n, n FROM r" to "r has 1 column names for 2 columns",
            "SELECT 1 UNION ALL SELECT n FROM s" to "a query can only read the ones before it",
        )) {
            val sql = "WITH RECURSIVE r (n) AS ($query), s AS (SELECT 1 AS n) SELECT n FROM r"
            val e = assertFailsWith<SqlSemanticException>(sql) { rows(sql) }
            assertTrue(part in e.message!!, "$sql: ${e.message}")
        }
        for ((sql, part) in listOf(
            "WITH r (n) AS (SELECT 1 UNION ALL SELECT n FROM r) SELECT 1" to "needs WITH RECURSIVE",
            "SELECT (WITH RECURSIVE r (n) AS (SELECT x UNION ALL SELECT n FROM r) SELECT 1 FROM r) FROM a" to "r in WITH uses a.x",
        )) {
            assertTrue(part in assertFailsWith<SqlSemanticException>(sql) { rows(sql) }.message!!)
        }
        // A query of the same name further in is not itself.
        assertEquals(listOf(1L, 7L), rows("WITH RECURSIVE r (n) AS (WITH r AS (SELECT 7 AS n) SELECT 1 UNION ALL SELECT n FROM r) SELECT n FROM r ORDER BY n").map { it[0] })
    }

    @Test
    fun explainShowsRecursion() {
        c.execute("CREATE TABLE a (x INTEGER PRIMARY KEY, p INTEGER)")
        c.execute("CREATE INDEX a_p ON a (p)")
        assertEquals(
            listOf(
                "PROJECT x", "  SCAN (CTE r)", "CTE r (ONCE)", "  PROJECT x", "    LIMIT 9", "      RECURSIVE UNION", "        PROJECT 1", "          ONE ROW",
                "        PROJECT a.x", "          NESTED LOOP", "            SCAN (PREVIOUS ROW) AS q", "            SEARCH a USING INDEX a_p (p = q.x) FILTER a.p = q.x",
            ),
            c.queryList("EXPLAIN WITH RECURSIVE r (x) AS (SELECT 1 AS x UNION SELECT a.x FROM r AS q JOIN a ON a.p = q.x LIMIT 9) SELECT x FROM r").map { plain(it[0]) },
        )
    }

    @Test
    fun windowFunctions() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, g TEXT, y INTEGER); INSERT INTO a VALUES (1, 'p', 5), (2, 'q', 5), (3, 'p', 1)")
        // Prepared once, run again after a write; the default of LAG gets its type from the value.
        val ps = c.prepare("SELECT x, LAG(g, 1, ?) OVER (ORDER BY x), SUM(y + ?) OVER (ORDER BY y) FROM a ORDER BY x")
        fun run() = ps.bindAll("-", 1).query().use { q -> q.toList().map { r -> r.map { plain(it) } } }
        assertEquals(listOf(listOf(1L, "-", 14L), listOf(2L, "p", 14L), listOf(3L, "q", 2L)), run())
        c.execute("DELETE FROM a WHERE x = 1")
        assertEquals(listOf(listOf(2L, "-", 8L), listOf(3L, "q", 2L)), run())
        // The type of a value that may be NULL is that of the default.
        assertEquals(listOf(listOf<Any?>("d"), listOf<Any?>(null)), rows("SELECT LAG(NULL, 1, 'd') OVER (ORDER BY x) || '' FROM a ORDER BY x"))
        // LAG by a negative number is LEAD. (SQLite finds nothing more than one row ahead.)
        c.executeScript("INSERT INTO a VALUES (4, 'q', 0), (5, 'q', 0)")
        assertEquals(listOf(listOf(4L, null), listOf(5L, null), listOf(null, 2L), listOf(null, 3L)), rows("SELECT LAG(x, -2) OVER (ORDER BY x), LEAD(x, -2) OVER (ORDER BY x) FROM a ORDER BY x"))
        assertEquals(0, db.openSnapshots())
    }

    @Test
    fun windowsWordsAreNames() {
        c.executeScript("CREATE TABLE over (over INTEGER, partition INTEGER); INSERT INTO over (over, partition) VALUES (1, 2), (3, 4)")
        assertEquals(listOf(listOf(1L, 1L), listOf(3L, 4L)), rows("SELECT over, SUM(over) OVER (ORDER BY partition) FROM over ORDER BY over"))
        assertEquals(listOf(listOf(2L)), rows("SELECT over FROM (SELECT COUNT(*) over FROM over) AS x"))
    }

    @Test
    fun existsDoesNotComputeWindowFunctions() {
        c.executeScript("CREATE TABLE a (x INTEGER); INSERT INTO a VALUES (9223372036854775807), (1)")
        val sum = "SUM(x) OVER () FROM a"
        assertFailsWith<SqlExecutionException> { rows("SELECT $sum") }
        assertEquals(true, rows("SELECT EXISTS (SELECT $sum)")[0][0])
        assertFailsWith<SqlExecutionException> { rows("SELECT EXISTS (SELECT DISTINCT $sum LIMIT 1 OFFSET 1)") }
    }

    @Test
    fun windowFunctionErrors() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, y TEXT)")
        for ((sql, part) in listOf(
            "SELECT x FROM a WHERE RANK() OVER () = 1" to "not allowed here: RANK() OVER",
            "SELECT RANK() OVER () AS r FROM a GROUP BY r" to "not allowed in GROUP BY",
            "SELECT SUM(COUNT(*) OVER ()) OVER () FROM a" to "not allowed here: COUNT() OVER",
            "SELECT RANK() FROM a" to "RANK() needs OVER",
            "SELECT LOWER(y) OVER () FROM a" to "LOWER() is not a window function",
            "SELECT NTILE(2) OVER () FROM a" to "NTILE() is not supported",
            "SELECT COUNT(DISTINCT x) OVER () FROM a" to "DISTINCT is not supported in window functions",
            "SELECT RANK() OVER (ORDER BY 2) FROM a" to "ORDER BY 2 in OVER does not stand for a column",
            "SELECT RANK() OVER (PARTITION BY 2) FROM a" to "PARTITION BY 2 in OVER does not stand for a column",
            "SELECT LAG(x, 1, 'a') OVER () FROM a" to "the value and the default of LAG must have the same type",
            "SELECT LAG(x, 'a') OVER () FROM a" to "argument 2 of LAG",
            "SELECT LAG(NULL, 1, 'a') OVER () + 1 FROM a" to "operand of +",
            "SELECT SUM(y) OVER () FROM a" to "argument of SUM",
            "SELECT y, RANK() OVER (ORDER BY x) FROM a GROUP BY y" to "column x must be in GROUP BY",
            "SELECT DISTINCT x FROM a ORDER BY RANK() OVER (ORDER BY y)" to "ORDER BY can only use the selected",
            "WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT RANK() OVER () FROM r) SELECT n FROM r" to "cannot have window functions",
        )) {
            assertTrue(part in assertFailsWith<SqlSemanticException>(sql) { rows(sql) }.message!!, sql)
        }
        for ((sql, part) in listOf(
            "SELECT COUNT(*) OVER w FROM a" to "OVER needs a window in parentheses",
            "SELECT COUNT(*) OVER (ORDER BY x ROWS 1 PRECEDING) FROM a" to "ROWS in OVER is not supported",
            "SELECT COUNT(*) OVER (RANGE CURRENT ROW) FROM a" to "RANGE in OVER is not supported",
            "SELECT COUNT(*) FILTER (WHERE x > 1) FROM a" to "FILTER is not supported",
        )) {
            assertTrue(part in assertFailsWith<SqlSyntaxException>(sql) { rows(sql) }.message!!, sql)
        }
    }

    @Test
    fun explainShowsWindows() {
        c.executeScript("CREATE TABLE a (x INTEGER PRIMARY KEY, g TEXT); CREATE INDEX a_g ON a (g)")
        assertEquals(
            listOf(
                "PROJECT g, RANK() OVER (ORDER BY COUNT(*) DESC), SUM(COUNT(*)) OVER (ORDER BY COUNT(*) DESC), LAG(g, 1) OVER (PARTITION BY g)",
                "  LIMIT 1", "    SORT g", "      WINDOW (PARTITION BY g) LAG(g, 1)", "        WINDOW (ORDER BY COUNT(*) DESC) RANK(), SUM(COUNT(*))",
                "          GROUP BY g AGGREGATE COUNT(*)", "            SCAN a",
            ),
            c.queryList("EXPLAIN SELECT g, RANK() OVER (ORDER BY COUNT(*) DESC), SUM(COUNT(*)) OVER (ORDER BY COUNT(*) DESC), LAG(g, 1) OVER (PARTITION BY g) FROM a GROUP BY g ORDER BY g LIMIT 1").map { plain(it[0]) },
        )
        // The rows keep the order of the index, so no sort is left; EXISTS leaves the function out.
        assertEquals(
            listOf("PROJECT ROW_NUMBER() OVER (ORDER BY x)", "  WINDOW (ORDER BY x) ROW_NUMBER()", "    FILTER (g > 'm') AND EXISTS (SUBQUERY 1)", "      SEARCH a USING INDEX a_g (g > 'm')",
                "SUBQUERY 1 (ONCE)", "  PROJECT TRUE", "    SCAN a"),
            c.queryList("EXPLAIN SELECT ROW_NUMBER() OVER (ORDER BY x) FROM a WHERE g > 'm' AND EXISTS (SELECT RANK() OVER () FROM a) ORDER BY g").map { plain(it[0]) },
        )
    }
}
