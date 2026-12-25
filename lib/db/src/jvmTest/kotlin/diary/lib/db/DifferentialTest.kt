package diary.lib.db

import java.sql.Connection as JdbcConnection
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Differential tests (PLAN.md 2.3): the same SQL runs on this DB and on SQLite (through sqlite-jdbc,
 * a test-only dependency) and the results must match. BOOLEAN results compare as SQLite's 1 / 0.
 * Queries are generated well-typed, because this DB checks types statically where SQLite converts.
 */
class DifferentialTest {
    private val ours = Database.inMemory()
    private val oc = ours.connect()
    private val lite: JdbcConnection = DriverManager.getConnection("jdbc:sqlite::memory:").also {
        it.createStatement().use { s -> s.execute("PRAGMA foreign_keys = ON") }
    }

    @AfterTest
    fun close() {
        ours.close()
        lite.close()
    }

    private fun norm(v: SqlValue): Any? = when (v) {
        SqlValue.Null -> null
        is SqlValue.Int -> v.value
        is SqlValue.Bool -> if (v.value) 1L else 0L
        is SqlValue.Text -> v.value
        is SqlValue.Blob -> "blob:" + v.toString()
    }

    private fun normLite(v: Any?): Any? = when (v) {
        null -> null
        is Int -> v.toLong()
        is Long -> v
        is String -> v
        is ByteArray -> "blob:" + SqlValue.Blob(v).toString()
        is Double -> "double:$v"
        else -> "other:$v"
    }

    private class Outcome(val rows: List<List<Any?>>?, val error: String?)

    private fun runOurs(sql: String): Outcome = try {
        val p = oc.prepare(sql)
        Outcome(if (sql.trimStart().startsWith("SELECT", ignoreCase = true)) p.query().toList().map { r -> r.map { norm(it) } } else { p.execute(); emptyList() }, null)
    } catch (e: DbException) {
        Outcome(null, e.message)
    }

    private fun runLite(sql: String): Outcome = try {
        lite.createStatement().use { st ->
            if (st.execute(sql)) {
                val rs = st.resultSet
                val n = rs.metaData.columnCount
                val out = ArrayList<List<Any?>>()
                while (rs.next()) out += (1..n).map { normLite(rs.getObject(it)) }
                Outcome(out, null)
            } else Outcome(emptyList(), null)
        }
    } catch (e: java.sql.SQLException) {
        Outcome(null, e.message)
    }

    private var comparedRows = 0
    private var comparedErrors = 0

    private fun both(sql: String, ordered: Boolean = true) {
        val a = runOurs(sql)
        val b = runLite(sql)
        if ((a.error == null) != (b.error == null)) fail("only one side failed for: $sql\n  ours: ${a.error ?: a.rows}\n  sqlite: ${b.error ?: b.rows}")
        if (a.rows != null) {
            val x = if (ordered) a.rows else a.rows.sortedBy { it.toString() }
            val y = if (ordered) b.rows!! else b.rows!!.sortedBy { it.toString() }
            assertEquals(y, x, "different results for: $sql")
            comparedRows += x.size
        } else {
            comparedErrors++
        }
    }

    private fun script(sql: String) = sql.split(";").map { it.trim() }.filter { it.isNotEmpty() }.forEach { both(it) }

    @Test
    fun handWrittenCases() {
        script(
            """
            CREATE TABLE t (id INTEGER PRIMARY KEY, a INTEGER, b TEXT, c BOOLEAN);
            INSERT INTO t (a, b, c) VALUES (1, 'apple', TRUE), (NULL, 'Banana', FALSE), (3, NULL, NULL), (-2, 'cherry', TRUE), (3, 'apple', FALSE);
            SELECT * FROM t ORDER BY id;
            SELECT COUNT(*) FROM t WHERE 1 = 0;
            SELECT COUNT(*) FROM t WHERE a > 0;
            SELECT b FROM t ORDER BY b DESC, id;
            SELECT b FROM t ORDER BY b, id LIMIT 2 OFFSET 1;
            SELECT a / 2, a % 2, -a, a * a FROM t ORDER BY id;
            SELECT a / 0, a % 0 FROM t ORDER BY id;
            SELECT b LIKE 'A%', b LIKE '%an%', b NOT LIKE '_pple' FROM t ORDER BY id;
            SELECT a BETWEEN 0 AND 3, a NOT BETWEEN 0 AND 3 FROM t ORDER BY id;
            SELECT a IS NULL, a IS NOT NULL, a IS 3, a IS NOT 3 FROM t ORDER BY id;
            SELECT COALESCE(b, 'none'), LENGTH(b), UPPER(b), LOWER(b) FROM t ORDER BY id;
            SELECT SUBSTR(b, 2), SUBSTR(b, -2), SUBSTR(b, 0, 2), SUBSTR(b, 2, -1), SUBSTR(b, -10, 3) FROM t ORDER BY id;
            SELECT c, NOT c, c AND TRUE, c OR FALSE FROM t ORDER BY id;
            SELECT id FROM t WHERE c ORDER BY id;
            SELECT id FROM t WHERE NOT c ORDER BY id;
            UPDATE t SET a = a + 10 WHERE b = 'apple';
            SELECT * FROM t ORDER BY id;
            DELETE FROM t WHERE a IS NULL OR a < 0;
            SELECT * FROM t ORDER BY id;
            SELECT 1 LIMIT 0;
            SELECT 1 LIMIT -1;
            SELECT 'a' || 'b', 'x' || NULL;
            SELECT X'00FF', LENGTH(X'00FF');
            SELECT '日本語' LIKE '日_語', LENGTH('日本語'), SUBSTR('日本語', 2, 1);
            SELECT 'é' LIKE 'É', 'a' LIKE 'A', UPPER('é'), LOWER('ÀB');
            SELECT 'x_y' LIKE 'x!_y' ESCAPE '!', 'xzy' LIKE 'x!_y' ESCAPE '!', '100%' LIKE '100!%' ESCAPE '!';
            SELECT -9223372036854775808, 9223372036854775807;
            CREATE TABLE p (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE NOT NULL);
            CREATE TABLE ch (id INTEGER PRIMARY KEY, pid INTEGER REFERENCES p (id) ON DELETE CASCADE, v TEXT DEFAULT 'd');
            INSERT INTO p (name) VALUES ('x'), ('y');
            INSERT INTO ch (pid) VALUES (1), (1), (2);
            INSERT INTO ch (pid) VALUES (5);
            INSERT INTO p (name) VALUES ('x');
            DELETE FROM p WHERE name = 'x';
            SELECT * FROM ch ORDER BY id;
            DELETE FROM p;
            INSERT INTO p (name) VALUES ('z');
            SELECT * FROM p;
            ALTER TABLE ch ADD COLUMN w INTEGER DEFAULT 7;
            INSERT INTO ch (pid, v) VALUES (3, 'n');
            SELECT * FROM ch ORDER BY id;
            CREATE TABLE u (k TEXT PRIMARY KEY, n INTEGER CHECK (n >= 0));
            INSERT INTO u VALUES ('a', 1);
            INSERT INTO u VALUES ('a', 2);
            INSERT INTO u VALUES ('b', -1);
            INSERT INTO u VALUES ('c', NULL);
            UPDATE u SET k = 'c' WHERE k = 'a';
            SELECT * FROM u ORDER BY k
            """,
        )
    }

    @Test
    fun aggregatesAndInLists() {
        script(
            """
            CREATE TABLE t (id INTEGER PRIMARY KEY, a INTEGER, b TEXT, c BOOLEAN);
            SELECT COUNT(*), COUNT(a), SUM(a), MIN(a), MAX(b), COUNT(DISTINCT b), SUM(DISTINCT a) FROM t;
            SELECT a, COUNT(*) FROM t GROUP BY a;
            SELECT COUNT(*) FROM t HAVING COUNT(*) > 0;
            SELECT DISTINCT a FROM t;
            INSERT INTO t (a, b, c) VALUES (1, 'x', TRUE), (NULL, 'x', FALSE), (3, NULL, NULL), (1, 'y', TRUE), (NULL, NULL, FALSE), (3, 'x', TRUE), (-3, 'X', NULL);
            SELECT COUNT(*), COUNT(a), SUM(a), MIN(a), MAX(a), MIN(b), MAX(b), MIN(c), MAX(c) FROM t;
            SELECT COUNT(DISTINCT a), COUNT(DISTINCT b), SUM(DISTINCT a), MIN(DISTINCT a), COUNT(NULL) FROM t;
            SELECT COUNT(*) + 1, SUM(a) * 2, COALESCE(SUM(a), 0) - MIN(a), LENGTH(MAX(b)) FROM t;
            SELECT SUM(a), MIN(b) FROM t WHERE id > 100;
            SELECT SUM(a), COUNT(*) FROM t WHERE a IS NULL;
            SELECT a, COUNT(*), COUNT(b), SUM(id) FROM t GROUP BY a ORDER BY a;
            SELECT b, a, COUNT(*) FROM t GROUP BY a, b ORDER BY b, a;
            SELECT a + 1, COUNT(*) FROM t GROUP BY a + 1 ORDER BY 1;
            SELECT (a + 1) * 2, COUNT(*) FROM t GROUP BY a + 1 ORDER BY a + 1 DESC;
            SELECT UPPER(b) AS u, COUNT(*) FROM t GROUP BY u ORDER BY u;
            SELECT UPPER(b) AS b, COUNT(*) FROM t GROUP BY b ORDER BY MIN(id);
            SELECT UPPER(b), COUNT(*) FROM t GROUP BY 1 ORDER BY 2 DESC, 1;
            SELECT COUNT(*) FROM t GROUP BY a ORDER BY a;
            SELECT a FROM t GROUP BY a ORDER BY COUNT(*) DESC, a;
            SELECT a, COUNT(*) FROM t GROUP BY a HAVING COUNT(*) > 1 ORDER BY a;
            SELECT a FROM t GROUP BY a HAVING a > 0 AND MAX(b) = 'y' ORDER BY a;
            SELECT a FROM t GROUP BY a HAVING NULL;
            SELECT COUNT(*) FROM t HAVING COUNT(*) > 100;
            SELECT a, COUNT(*) FROM t WHERE c GROUP BY a ORDER BY a LIMIT 1 OFFSET 1;
            SELECT 1 FROM t ORDER BY COUNT(*);
            SELECT COUNT(*), MAX(3), SUM(2);
            SELECT DISTINCT a FROM t ORDER BY a;
            SELECT DISTINCT a, b FROM t ORDER BY b DESC, a LIMIT 3 OFFSET 1;
            SELECT ALL a FROM t ORDER BY id;
            SELECT DISTINCT COUNT(*) FROM t GROUP BY a ORDER BY 1;
            SELECT DISTINCT a + 0 AS k FROM t ORDER BY k DESC;
            SELECT id FROM t WHERE a IN (1, 3) ORDER BY id;
            SELECT id FROM t WHERE a NOT IN (1, 3) ORDER BY id;
            SELECT id FROM t WHERE a IN (1, NULL) ORDER BY id;
            SELECT id FROM t WHERE a NOT IN (1, NULL) ORDER BY id;
            SELECT a IN (1, NULL), a NOT IN (1, NULL), a IN (), a NOT IN (), NULL IN (), NULL IN (1) FROM t ORDER BY id;
            SELECT b IN ('x', 'z'), a + 2 IN (id, 3), NOT a IN (1) FROM t ORDER BY id;
            SELECT COUNT(*) FROM t GROUP BY a IN (1, 3) ORDER BY 1;
            SELECT COUNT(*) FROM t WHERE COUNT(*) > 1;
            SELECT SUM(COUNT(*)) FROM t;
            SELECT a FROM t GROUP BY COUNT(*);
            SELECT a FROM t GROUP BY 2;
            SELECT a FROM t HAVING a > 1;
            SELECT COUNT(DISTINCT *) FROM t;
            CREATE INDEX t_a ON t (a);
            CREATE INDEX t_b ON t (b DESC);
            SELECT MIN(a) FROM t;
            SELECT MAX(a) FROM t;
            SELECT MIN(b) FROM t;
            SELECT MAX(b) FROM t;
            SELECT MIN(a) FROM t WHERE b = 'x';
            SELECT MAX(a) FROM t WHERE a < 3;
            SELECT MIN(a) FROM t WHERE a IS NULL;
            SELECT MAX(id) FROM t;
            CREATE TABLE ck (v INTEGER CHECK (v IN (1, 2)));
            INSERT INTO ck VALUES (2), (NULL);
            INSERT INTO ck VALUES (3);
            INSERT INTO t (a) VALUES (9223372036854775807);
            SELECT SUM(a) FROM t WHERE a > 0;
            SELECT * FROM ck
            """,
        )
    }

    /** Text ordering is by code point (UTF-8 byte order), not by UTF-16 unit. */
    @Test
    fun textOrderingIsByCodePoint() {
        script(
            """
            CREATE TABLE s (id INTEGER PRIMARY KEY, v TEXT);
            INSERT INTO s (v) VALUES ('a'), ('B'), ('é'), ('ｱ'), ('😀'), ('日'), (''), ('a😀'), ('aｱ'), ('Z');
            CREATE INDEX s_v ON s (v);
            SELECT v FROM s ORDER BY v;
            SELECT v FROM s WHERE v > 'ｱ' ORDER BY v DESC;
            SELECT v FROM s WHERE v < 'b' ORDER BY v
            """,
        )
    }

    // --- random queries ---

    private val alphabet = listOf("a", "b", "A", "B", "é", "É", "%", "_", "日", "😀", "ｱ", " ", "!")

    private fun Random.text(max: Int = 5) = List(nextInt(0, max + 1)) { alphabet[nextInt(alphabet.size)] }.joinToString("")

    private fun lit(s: String) = "'" + s.replace("'", "''") + "'"

    private inner class Gen(val rnd: Random) {
        fun int(depth: Int): String = when (if (depth <= 0) rnd.nextInt(3) else rnd.nextInt(9)) {
            0 -> "a"
            1 -> "${rnd.nextInt(-6, 7)}"
            2 -> if (rnd.nextInt(4) == 0) "NULL" else "d"
            3 -> "(${int(depth - 1)} + ${int(depth - 1)})"
            4 -> "(${int(depth - 1)} - ${int(depth - 1)})"
            5 -> "(${int(depth - 1)} * ${int(depth - 1)})"
            6 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "/" else "%"} ${int(depth - 1)})"
            7 -> "LENGTH(${text(depth - 1)})"
            else -> "COALESCE(${int(depth - 1)}, ${int(depth - 1)})"
        }

        fun text(depth: Int): String = when (if (depth <= 0) rnd.nextInt(2) else rnd.nextInt(7)) {
            0 -> "b"
            1 -> lit(rnd.text(3))
            2 -> "LOWER(${text(depth - 1)})"
            3 -> "UPPER(${text(depth - 1)})"
            4 -> "SUBSTR(${text(depth - 1)}, ${rnd.nextInt(-4, 5)}${if (rnd.nextBoolean()) ", ${rnd.nextInt(-3, 4)}" else ""})"
            5 -> "(${text(depth - 1)} || ${text(depth - 1)})"
            else -> "COALESCE(${text(depth - 1)}, ${lit(rnd.text(2))})"
        }

        fun bool(depth: Int): String = when (if (depth <= 0) rnd.nextInt(4) else rnd.nextInt(16)) {
            0 -> "c"
            1 -> "(a ${cmp()} ${rnd.nextInt(-6, 7)})"
            2 -> "(b ${cmp()} ${lit(rnd.text(2))})"
            3 -> listOf("TRUE", "FALSE", "NULL")[rnd.nextInt(3)]
            4 -> "(${int(depth - 1)} ${cmp()} ${int(depth - 1)})"
            5 -> "(${text(depth - 1)} ${cmp()} ${text(depth - 1)})"
            6 -> "(NOT ${bool(depth - 1)})"
            7, 8 -> "(${bool(depth - 1)} ${if (rnd.nextBoolean()) "AND" else "OR"} ${bool(depth - 1)})"
            9 -> "(${listOf("a", "b", "c", "d").random(rnd)} IS ${if (rnd.nextBoolean()) "NOT " else ""}NULL)"
            10 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}BETWEEN ${int(depth - 1)} AND ${int(depth - 1)})"
            11 -> "(${text(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}LIKE ${lit(rnd.text(4))}${if (rnd.nextInt(3) == 0) " ESCAPE '!'" else ""})"
            12 -> "(${int(depth - 1)} IS ${if (rnd.nextBoolean()) "NOT " else ""}${int(depth - 1)})"
            13 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}IN (${List(rnd.nextInt(0, 4)) { int(depth - 1) }.joinToString(", ")}))"
            14 -> "(b ${if (rnd.nextBoolean()) "NOT " else ""}IN (${List(rnd.nextInt(1, 4)) { lit(rnd.text(1)) }.joinToString(", ")}))"
            else -> "(c ${if (rnd.nextBoolean()) "=" else "<>"} ${if (rnd.nextBoolean()) "TRUE" else "FALSE"})"
        }

        private fun aggregate(depth: Int): String {
            val distinct = if (rnd.nextInt(4) == 0) "DISTINCT " else ""
            return when (rnd.nextInt(7)) {
                0 -> "COUNT(*)"
                1 -> "COUNT($distinct${text(depth)})"
                2 -> "COUNT($distinct${int(depth)})"
                3 -> "SUM($distinct${int(depth)})"
                4 -> "MIN($distinct${if (rnd.nextBoolean()) int(depth) else "a"})"
                5 -> "MAX($distinct${int(depth)})"
                else -> "(COUNT(*) + COALESCE(MAX(d), 0))"
            }
        }

        /** Groups by up to two aliased keys (or none), ordered by all the keys, or by all the outputs under DISTINCT. */
        fun grouped(table: String, where: String): String {
            val keys = List(rnd.nextInt(0, 3)) { listOf("a", "b", "c", "d", int(2), text(1), bool(1)).random(rnd) }
            val results = List(rnd.nextInt(1, 4)) { aggregate(1) }
            val distinct = rnd.nextInt(4) == 0
            val outputs = keys.mapIndexed { i, k -> "$k AS k$i" } + results
            val group = if (keys.isEmpty()) "" else " GROUP BY " + keys.indices.joinToString(", ") { "k$it" }
            val having = when (rnd.nextInt(4)) {
                0 -> " HAVING COUNT(*) ${cmp()} ${rnd.nextInt(1, 6)}"
                1 -> " HAVING COALESCE(SUM(a), 0) ${cmp()} MIN(d)"
                else -> ""
            }
            val order = (if (distinct) outputs.indices.toList() else keys.indices.toList()).shuffled(rnd).joinToString(", ") { "${it + 1}${if (rnd.nextBoolean()) " DESC" else ""}" }
            val limit = if (order.isNotEmpty() && rnd.nextInt(3) == 0) " LIMIT ${rnd.nextInt(1, 5)} OFFSET ${rnd.nextInt(0, 3)}" else ""
            return "SELECT ${if (distinct) "DISTINCT " else ""}${outputs.joinToString(", ")} FROM $table$where$group$having${if (order.isEmpty()) "" else " ORDER BY $order"}$limit"
        }

        fun distinct(table: String, where: String): String {
            val outputs = List(rnd.nextInt(1, 4)) { listOf("a", "b", "c", "d", int(1), text(1)).random(rnd) }
            val limit = if (rnd.nextBoolean()) " LIMIT ${rnd.nextInt(1, 8)}" else ""
            return "SELECT DISTINCT ${outputs.joinToString(", ")} FROM $table$where ORDER BY ${outputs.indices.shuffled(rnd).joinToString(", ") { "${it + 1}" }}$limit"
        }

        fun cmp() = listOf("=", "<>", "<", "<=", ">", ">=")[rnd.nextInt(6)]
    }

    @Test
    fun randomQueriesMatchSqlite() {
        val rnd = Random(20261205)
        for (table in listOf("t", "ti")) {
            both("CREATE TABLE $table (id INTEGER PRIMARY KEY, a INTEGER, b TEXT, c BOOLEAN, d INTEGER NOT NULL DEFAULT 0)")
        }
        // The same data in a table with indexes (exercising the planner) and one without.
        both("CREATE INDEX ti_a ON ti (a)")
        both("CREATE INDEX ti_ba ON ti (b, a DESC)")
        both("CREATE INDEX ti_d ON ti (d DESC)")
        repeat(80) {
            val a = if (rnd.nextInt(6) == 0) "NULL" else "${rnd.nextInt(-5, 6)}"
            val b = if (rnd.nextInt(6) == 0) "NULL" else lit(rnd.text())
            val c = listOf("TRUE", "FALSE", "NULL")[rnd.nextInt(3)]
            val d = rnd.nextInt(0, 4)
            for (table in listOf("t", "ti")) both("INSERT INTO $table (a, b, c, d) VALUES ($a, $b, $c, $d)")
        }
        val gen = Gen(rnd)
        val cols = listOf("a", "b", "c", "d", "id")
        repeat(3000) { i ->
            val where = if (rnd.nextInt(5) == 0) "" else " WHERE ${gen.bool(2)}"
            val table = if (i % 2 == 0) "t" else "ti"
            val sql = when (rnd.nextInt(6)) {
                0 -> "SELECT COUNT(*) FROM $table$where"
                1 -> "SELECT id, ${gen.int(2)}, ${gen.text(2)}, ${gen.bool(2)} FROM $table$where ORDER BY id"
                else -> {
                    val order = List(rnd.nextInt(0, 3)) { "${cols.random(rnd)}${if (rnd.nextBoolean()) " DESC" else ""}" } + "id${if (rnd.nextBoolean()) " DESC" else ""}"
                    val limit = if (rnd.nextBoolean()) " LIMIT ${rnd.nextInt(-1, 6)}${if (rnd.nextBoolean()) " OFFSET ${rnd.nextInt(0, 4)}" else ""}" else ""
                    "SELECT id, a, b FROM $table$where ORDER BY ${order.joinToString(", ")}$limit"
                }
            }
            both(sql)
            both(gen.grouped(table, where))
            both(gen.distinct(table, where))
            both("SELECT ${if (rnd.nextBoolean()) "MIN" else "MAX"}(${cols.filter { it != "c" }.random(rnd)}) FROM $table$where")
            // Range and equality queries that the indexes can serve.
            val k = rnd.nextInt(-5, 6)
            val s = lit(rnd.text(2))
            both("SELECT id FROM $table WHERE a ${gen.cmp()} $k ORDER BY id")
            both("SELECT id FROM $table WHERE b = $s AND a ${gen.cmp()} $k ORDER BY b, a DESC, id")
            both("SELECT id, b FROM $table WHERE b ${gen.cmp()} $s ORDER BY b DESC, a, id LIMIT 5")
            both("SELECT id FROM $table WHERE d BETWEEN ${rnd.nextInt(0, 3)} AND ${rnd.nextInt(0, 4)} ORDER BY d DESC, id LIMIT 7")
        }
        // Random writes, then the tables must still agree.
        repeat(300) {
            val table = if (rnd.nextBoolean()) "t" else "ti"
            val sql = when (rnd.nextInt(3)) {
                0 -> "UPDATE $table SET a = ${gen.int(1)}, b = ${gen.text(1)} WHERE ${gen.bool(2)}"
                1 -> "DELETE FROM $table WHERE ${gen.bool(2)}"
                else -> "INSERT INTO $table (a, b, c, d) VALUES (${gen.int(1)}, ${gen.text(1)}, ${gen.bool(1)}, ${rnd.nextInt(0, 4)})"
            }
            both(sql)
            both("SELECT * FROM $table ORDER BY id")
        }
        assertEquals(listOf(listOf<SqlValue>(SqlValue.Text("ok"))), oc.queryList("PRAGMA integrity_check"))
        // Guard against a generator that only produces empty results or errors.
        assertTrue(comparedRows > 50_000, "compared only $comparedRows rows")
        assertTrue(comparedErrors < 100, "$comparedErrors statements failed on both sides")
    }

    /**
     * Intended differences (PLAN.md 2.3): SQLite accepts these, this DB rejects them. Static types,
     * no floating point, no silent conversion on overflow, no bare columns next to an aggregate, a limit on key sizes.
     */
    @Test
    fun intendedDifferences() {
        script("CREATE TABLE t (id INTEGER PRIMARY KEY, a INTEGER, b TEXT); CREATE TABLE k (v TEXT PRIMARY KEY)")
        for (sql in listOf(
            "SELECT a, COUNT(*) FROM t",
            "SELECT a, b FROM t GROUP BY a",
            "SELECT * FROM t GROUP BY id",
            "SELECT DISTINCT a FROM t ORDER BY b",
            "SELECT AVG(a) FROM t",
            "SELECT SUM(b) FROM t",
            "SELECT a FROM t WHERE a IN (1, 'x')",
            "SELECT a AS n FROM t GROUP BY a HAVING n > 1",
            "INSERT INTO t (a) VALUES ('text')",
            "SELECT * FROM t WHERE a = '1'",
            "SELECT * FROM t WHERE a",
            "SELECT 'n' || 1",
            "SELECT 1.5",
            "SELECT 9223372036854775807 + 1",
            "SELECT 99999999999999999999",
            "CREATE TABLE f (x VARCHAR(10))",
            "CREATE TABLE g (x TEXT PRIMARY KEY); INSERT INTO g VALUES (NULL)",
            "INSERT INTO k VALUES ('${"x".repeat(1000)}')",
        )) {
            assertTrue(runLite(sql.substringAfterLast("; ")).let { it.error == null } || sql.contains(";"), "SQLite rejects: $sql")
            val ours = runCatching { oc.executeScript(sql) }.exceptionOrNull()
            assertTrue(ours is DbException, "expected an error for: $sql")
        }
    }
}
