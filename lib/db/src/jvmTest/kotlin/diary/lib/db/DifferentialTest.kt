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
        Outcome(if (p.returnsRows) p.query().toList().map { r -> r.map { norm(it) } } else { p.execute(); emptyList() }, null)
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

    private inner class Gen(val rnd: Random, val col: (String) -> String = { it }) {
        fun int(depth: Int): String = when (if (depth <= 0) rnd.nextInt(3) else rnd.nextInt(9)) {
            0 -> col("a")
            1 -> "${rnd.nextInt(-6, 7)}"
            2 -> if (rnd.nextInt(4) == 0) "NULL" else col("d")
            3 -> "(${int(depth - 1)} + ${int(depth - 1)})"
            4 -> "(${int(depth - 1)} - ${int(depth - 1)})"
            5 -> "(${int(depth - 1)} * ${int(depth - 1)})"
            6 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "/" else "%"} ${int(depth - 1)})"
            7 -> "LENGTH(${text(depth - 1)})"
            else -> "COALESCE(${int(depth - 1)}, ${int(depth - 1)})"
        }

        fun text(depth: Int): String = when (if (depth <= 0) rnd.nextInt(2) else rnd.nextInt(7)) {
            0 -> col("b")
            1 -> lit(rnd.text(3))
            2 -> "LOWER(${text(depth - 1)})"
            3 -> "UPPER(${text(depth - 1)})"
            4 -> "SUBSTR(${text(depth - 1)}, ${rnd.nextInt(-4, 5)}${if (rnd.nextBoolean()) ", ${rnd.nextInt(-3, 4)}" else ""})"
            5 -> "(${text(depth - 1)} || ${text(depth - 1)})"
            else -> "COALESCE(${text(depth - 1)}, ${lit(rnd.text(2))})"
        }

        fun bool(depth: Int): String = when (if (depth <= 0) rnd.nextInt(4) else rnd.nextInt(16)) {
            0 -> col("c")
            1 -> "(${col("a")} ${cmp()} ${rnd.nextInt(-6, 7)})"
            2 -> "(${col("b")} ${cmp()} ${lit(rnd.text(2))})"
            3 -> listOf("TRUE", "FALSE", "NULL")[rnd.nextInt(3)]
            4 -> "(${int(depth - 1)} ${cmp()} ${int(depth - 1)})"
            5 -> "(${text(depth - 1)} ${cmp()} ${text(depth - 1)})"
            6 -> "(NOT ${bool(depth - 1)})"
            7, 8 -> "(${bool(depth - 1)} ${if (rnd.nextBoolean()) "AND" else "OR"} ${bool(depth - 1)})"
            9 -> "(${col(listOf("a", "b", "c", "d").random(rnd))} IS ${if (rnd.nextBoolean()) "NOT " else ""}NULL)"
            10 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}BETWEEN ${int(depth - 1)} AND ${int(depth - 1)})"
            11 -> "(${text(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}LIKE ${lit(rnd.text(4))}${if (rnd.nextInt(3) == 0) " ESCAPE '!'" else ""})"
            12 -> "(${int(depth - 1)} IS ${if (rnd.nextBoolean()) "NOT " else ""}${int(depth - 1)})"
            13 -> "(${int(depth - 1)} ${if (rnd.nextBoolean()) "NOT " else ""}IN (${List(rnd.nextInt(0, 4)) { int(depth - 1) }.joinToString(", ")}))"
            14 -> "(${col("b")} ${if (rnd.nextBoolean()) "NOT " else ""}IN (${List(rnd.nextInt(1, 4)) { lit(rnd.text(1)) }.joinToString(", ")}))"
            else -> "(${col("c")} ${if (rnd.nextBoolean()) "=" else "<>"} ${if (rnd.nextBoolean()) "TRUE" else "FALSE"})"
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

    @Test
    fun joins() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            SELECT * FROM e LEFT JOIN i ON e.id = i.eid;
            SELECT COUNT(*), MAX(i.id) FROM e, i;
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid ORDER BY e.id;
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            SELECT * FROM e JOIN i ON e.id = i.eid ORDER BY e.id, i.id;
            SELECT * FROM e INNER JOIN i ON i.eid = e.id AND i.n = e.n ORDER BY 1, 4;
            SELECT * FROM i JOIN e ON e.id = i.eid ORDER BY i.id;
            SELECT i.*, e.d FROM e LEFT OUTER JOIN i ON e.id = i.eid ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid AND e.n = 3 ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid WHERE e.n = 3 ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid AND i.n = 1 ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid WHERE i.n = 1 ORDER BY e.id, i.id;
            SELECT e.id FROM e LEFT JOIN i ON e.id = i.eid WHERE i.id IS NULL ORDER BY e.id;
            SELECT i.id FROM i LEFT JOIN e ON e.id = i.eid WHERE e.id IS NULL ORDER BY i.id;
            SELECT i.id, COALESCE(e.d, 'none') FROM i LEFT JOIN e ON e.id = i.eid ORDER BY i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON 1 = 0 ORDER BY e.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON NULL ORDER BY e.id;
            SELECT e.id, i.id FROM e, i WHERE e.n = i.n ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e CROSS JOIN i ORDER BY e.id DESC, i.id LIMIT 7 OFFSET 2;
            SELECT p.id, q.id FROM e AS p JOIN e q ON p.n = q.n AND p.id < q.id ORDER BY p.id, q.id;
            SELECT p.id, q.id, r.id FROM e p LEFT JOIN i q ON q.eid = p.id LEFT JOIN e r ON r.n = q.n ORDER BY 1, 2, 3;
            SELECT p.id, q.id, r.id FROM e p LEFT JOIN i q ON q.eid = p.id JOIN e r ON r.n = q.n ORDER BY 1, 2, 3;
            SELECT p.id, q.id, r.id FROM e p LEFT JOIN i q ON q.eid = p.id JOIN e r ON q.id IS NULL ORDER BY 1, 2, 3;
            SELECT p.id, r.id FROM e p, i q JOIN e r ON r.id = p.id AND q.n = r.n ORDER BY 1, 2, q.id;
            SELECT e.d, COUNT(i.id), COUNT(*), SUM(i.n) FROM e LEFT JOIN i ON e.id = i.eid GROUP BY e.id, e.d ORDER BY e.d;
            SELECT i.n, COUNT(*) FROM e JOIN i ON e.id = i.eid GROUP BY i.n HAVING COUNT(*) > 1;
            SELECT DISTINCT e.n FROM e JOIN i ON e.id >= i.n ORDER BY e.n;
            SELECT MIN(i.id), MAX(e.d) FROM e JOIN i ON e.id = i.eid;
            SELECT MAX(e.id) FROM e JOIN i ON e.id = i.eid;
            SELECT COUNT(*) FROM e, i;
            SELECT d, f FROM e JOIN i ON e.id = eid ORDER BY f;
            SELECT e.n AS n FROM e JOIN i ON e.id = i.eid ORDER BY n, i.id;
            SELECT e.n AS n FROM e JOIN i ON e.id = i.eid GROUP BY n;
            SELECT n FROM e JOIN i ON e.id = i.eid;
            SELECT id FROM e, i;
            SELECT e.id FROM e AS p JOIN i ON p.id = i.eid;
            SELECT z.* FROM e JOIN i ON e.id = i.eid;
            SELECT e.f FROM e JOIN i ON e.id = i.eid;
            SELECT COUNT(*) FROM e JOIN i ON COUNT(*) > 1;
            SELECT COUNT(*) FROM e LEFT JOIN i ON i.eid = p.id JOIN e p ON p.id = e.id;
            CREATE INDEX i_eid ON i (eid, n DESC);
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid AND i.n >= e.n ORDER BY e.id, i.id;
            SELECT e.id FROM e LEFT JOIN i ON e.id = i.eid WHERE i.eid IS NULL ORDER BY e.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON e.id = i.eid WHERE i.eid = 1 ORDER BY e.id, i.id;
            SELECT e.id, i.id FROM e JOIN i ON i.eid BETWEEN e.id AND e.id + 1 ORDER BY e.id, i.id
            """,
        )
    }

    private fun joinTables(rnd: Random) {
        for (t in listOf("t", "ti")) both("CREATE TABLE $t (id INTEGER PRIMARY KEY, a INTEGER, b TEXT, c BOOLEAN, d INTEGER NOT NULL DEFAULT 0)")
        both("CREATE INDEX ti_a ON ti (a)")
        both("CREATE INDEX ti_bd ON ti (b, d DESC)")
        both("CREATE INDEX ti_d ON ti (d DESC, a)")
        repeat(11) {
            val a = if (rnd.nextInt(5) == 0) "NULL" else "${rnd.nextInt(-3, 5)}"
            val b = if (rnd.nextInt(5) == 0) "NULL" else lit(rnd.text(1))
            val c = listOf("TRUE", "FALSE", "NULL")[rnd.nextInt(3)]
            for (t in listOf("t", "ti")) both("INSERT INTO $t (a, b, c, d) VALUES ($a, $b, $c, ${rnd.nextInt(0, 4)})")
        }
    }

    /**
     * What to read in FROM: the tables of [joinTables] or, with [queries], also queries with the same
     * columns, and with [combined] some of UNION and the like. Their `id` is unique too, so an order by
     * the ids of all tables stays total.
     */
    private inner class Sources(val rnd: Random, val queries: Boolean, val combined: Boolean = false) {
        private var with = emptyList<String>()

        /** Starts a statement: a WITH clause whose queries [next] then uses like tables, or nothing. */
        fun with(): String {
            with = emptyList()
            if (!queries || rnd.nextBoolean()) return ""
            val all = List(rnd.nextInt(1, 4)) { i ->
                val body = next().let { if (it.startsWith("(")) it else "(SELECT * FROM $it)" }
                // Sometimes the first hides a table; it must not read it itself, and no later one can come before it.
                val name = if (i == 0 && Regex("\\bti\\b") !in body && rnd.nextBoolean()) "ti" else "c$i"
                with += name
                "$name AS $body"
            }
            return "WITH ${all.joinToString(", ")} "
        }

        /** [outer] is a column of a query around the one with this FROM, if there is one. */
        fun next(outer: ((String) -> String)? = null, depth: Int = 2): String {
            val table = (if (with.isNotEmpty() && rnd.nextInt(3) != 0) with else listOf("t", "ti")).random(rnd)
            if (!queries || depth == 0 || rnd.nextInt(3) == 0) return table
            val from = next(outer, depth - 1) + " AS p"
            val g = Gen(rnd) { if (outer != null && rnd.nextInt(3) == 0) outer(it) else "p.$it" }
            val where = if (rnd.nextInt(3) == 0) "" else " WHERE ${g.bool(1)}"
            if (combined && rnd.nextInt(3) == 0) {
                val parts = List(rnd.nextInt(1, 3)) { "SELECT id, a, b, c, d FROM ${next(outer, depth - 1)} AS p" + if (rnd.nextBoolean()) " WHERE ${g.bool(1)}" else "" }
                val all = "SELECT id, a, b, c, d FROM $from$where" + parts.joinToString("") { " ${setOp(rnd)} $it" }
                return "(SELECT id, MAX(a) AS a, MIN(b) AS b, MAX(c) AS c, SUM(d) AS d FROM ($all) AS u GROUP BY id)"
            }
            return when (rnd.nextInt(6)) {
                0 -> "(SELECT * FROM $from$where)"
                1 -> "(SELECT id, a, b, c, d FROM $from$where ORDER BY id${if (rnd.nextBoolean()) " DESC" else ""} LIMIT ${rnd.nextInt(1, 9)} OFFSET ${rnd.nextInt(0, 3)})"
                2 -> "(SELECT d AS id, COUNT(*) AS a, MAX(b) AS b, MIN(c) AS c, SUM(a) AS d FROM $from$where GROUP BY d)"
                3 -> "(SELECT DISTINCT d, c, b, a, id FROM $from$where)"
                4 -> "(SELECT p.id, q.a, p.b, q.c, ${g.int(1)} AS d FROM $from LEFT JOIN ${next(outer, depth - 1)} AS q ON q.id = p.a$where)"
                else -> "(SELECT id, ${g.int(1)} AS a, ${g.text(1)} AS b, ${g.bool(1)} AS c, d FROM $from$where)"
            }
        }
    }

    /** Joins of two or three tables, with and without indexes, ordered by every table's id (so the order is total). */
    private fun randomJoins(seed: Int, queries: Boolean = false, combined: Boolean = false) {
        val rnd = Random(seed)
        val sources = Sources(rnd, queries, combined)
        joinTables(rnd)
        val names = listOf("x", "y", "z")
        repeat(3000) {
            val n = if (rnd.nextInt(3) == 0) 3 else 2
            fun gen(tables: Int) = Gen(rnd) { "${names[rnd.nextInt(tables)]}.$it" }
            val with = sources.with()
            val from = StringBuilder("${sources.next()} AS x")
            for (k in 1 until n) {
                val table = "${sources.next()} AS ${names[k]}"
                val before = names[rnd.nextInt(k)]
                val g = gen(k + 1)
                val keys = listOf("id", "a", "d")
                val match = when (rnd.nextInt(6)) {
                    0 -> "${names[k]}.b = $before.b"
                    1 -> "${names[k]}.${keys.random(rnd)} ${g.cmp()} $before.${keys.random(rnd)}"
                    2 -> g.bool(1)
                    else -> "$before.${keys.random(rnd)} = ${names[k]}.${keys.random(rnd)}"
                }
                val on = if (rnd.nextInt(3) == 0) "$match AND ${g.bool(1)}" else match
                from.append(
                    when (rnd.nextInt(8)) {
                        0 -> ", $table"
                        1 -> " CROSS JOIN $table"
                        2, 3, 4 -> " JOIN $table ON $on"
                        else -> " LEFT JOIN $table ON $on"
                    },
                )
            }
            val g = gen(n)
            val where = when (rnd.nextInt(4)) {
                0 -> ""
                1 -> " WHERE ${names[rnd.nextInt(n)]}.id IS NULL"
                2 -> " WHERE ${g.bool(1)} AND ${g.bool(1)}"
                else -> " WHERE ${g.bool(2)}"
            }
            val ids = names.take(n).map { "$it.id" }
            val lead = if (rnd.nextBoolean()) "" else "${names[rnd.nextInt(n)]}.${listOf("a", "b", "d").random(rnd)}${if (rnd.nextBoolean()) " DESC" else ""}, "
            val order = lead + ids.joinToString(", ") { it + if (rnd.nextInt(4) == 0) " DESC" else "" }
            val limit = if (rnd.nextInt(3) == 0) " LIMIT ${rnd.nextInt(1, 9)} OFFSET ${rnd.nextInt(0, 4)}" else ""
            when (rnd.nextInt(5)) {
                0 -> both("${with}SELECT ${ids[0]}, COUNT(*), COUNT(${ids.last()}), SUM(${names[n - 1]}.a) FROM $from$where GROUP BY ${ids[0]} ORDER BY 1")
                1 -> both("${with}SELECT * FROM $from$where ORDER BY $order$limit")
                else -> both("${with}SELECT ${ids.joinToString(", ")}, ${g.int(1)}, ${g.text(1)} FROM $from$where ORDER BY $order$limit")
            }
            // One key only: this is where the sort may be left out, and the order among equal keys is free.
            if (it % 3 == 0) {
                val key = "${listOf("a", "b", "d", "id").random(rnd)}${if (rnd.nextBoolean()) " DESC" else ""}"
                both("${with}SELECT x.${key.substringBefore(' ')} FROM $from$where ORDER BY x.$key LIMIT 20")
            }
        }
        assertTrue(comparedRows > (if (queries) 10_000 else 40_000), "compared only $comparedRows rows")
        assertTrue(comparedErrors < 30, "$comparedErrors statements failed on both sides")
        assertEquals(0, ours.openSnapshots())
    }

    @Test
    fun randomJoinsMatchSqlite1() = randomJoins(1)

    @Test
    fun randomJoinsMatchSqlite2() = randomJoins(2)

    @Test
    fun randomJoinsMatchSqlite3() = randomJoins(3)

    @Test
    fun randomJoinsOfQueriesMatchSqlite1() = randomJoins(4, queries = true)

    @Test
    fun randomJoinsOfQueriesMatchSqlite2() = randomJoins(5, queries = true)

    @Test
    fun queriesInFrom() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            SELECT * FROM (SELECT * FROM e) AS x;
            SELECT COUNT(*), MAX(x.id) FROM (SELECT * FROM e) AS x;
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            SELECT * FROM (SELECT * FROM e) AS x ORDER BY id;
            SELECT x.n, m FROM (SELECT n, COUNT(*) AS m FROM e GROUP BY n) AS x ORDER BY m DESC, x.n;
            SELECT COUNT(*) FROM (SELECT DISTINCT n FROM e) AS x;
            SELECT COUNT(*) FROM (SELECT id FROM e WHERE id > 2) AS x;
            SELECT MIN(id), COUNT(*) FROM (SELECT id FROM e ORDER BY id LIMIT 2 OFFSET 1) x;
            SELECT MAX(id) FROM (SELECT id FROM e WHERE id < 3) x;
            SELECT id FROM (SELECT id FROM e ORDER BY id DESC LIMIT 2) x ORDER BY id;
            SELECT id FROM (SELECT id FROM e) x WHERE id > 1 ORDER BY id LIMIT 2;
            SELECT e.id, m FROM e JOIN (SELECT eid, COUNT(*) AS m FROM i GROUP BY eid) AS x ON x.eid = e.id ORDER BY e.id;
            SELECT e.id, m, x.eid IS NULL FROM e LEFT JOIN (SELECT eid, COUNT(*) AS m FROM i GROUP BY eid) AS x ON x.eid = e.id ORDER BY e.id;
            SELECT e.id FROM e LEFT JOIN (SELECT eid FROM i) AS x ON x.eid = e.id WHERE x.eid IS NULL ORDER BY e.id;
            SELECT x.id, y.id FROM (SELECT id, n FROM e) x, (SELECT id, n FROM i) y WHERE x.n = y.n ORDER BY 1, 2;
            SELECT x.*, i.f FROM (SELECT id FROM e) x CROSS JOIN i ORDER BY 1, 2;
            SELECT i.f, x.* FROM (SELECT n, id FROM e) x JOIN i ON i.id = x.id ORDER BY x.id;
            SELECT * FROM (SELECT * FROM (SELECT id + 1 AS k FROM e) y WHERE k > 2) x ORDER BY k;
            SELECT id, (SELECT SUM(k) FROM (SELECT i.n AS k FROM i WHERE i.eid = e.id) AS x) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i JOIN (SELECT id AS k FROM i WHERE i.id > e.id) AS x ON x.k > i.id) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i JOIN (SELECT MIN(id) AS k FROM i) AS x ON i.id >= x.k AND i.id >= e.id) FROM e ORDER BY id;
            SELECT id FROM e WHERE EXISTS (SELECT 1 FROM (SELECT eid FROM i WHERE n = 1) x WHERE x.eid = e.id) ORDER BY id;
            SELECT id FROM e WHERE id IN (SELECT k FROM (SELECT eid AS k, COUNT(*) AS m FROM i GROUP BY eid) x WHERE m > 1);
            SELECT id, (SELECT k FROM (SELECT (SELECT e.n + 1) AS k) x) FROM e ORDER BY id;
            SELECT v, v IS NULL, COALESCE(v, 'none') FROM (SELECT NULL AS v) x;
            SELECT v + 1 FROM (SELECT NULL AS v) x;
            SELECT * FROM (SELECT 1 AS a, 2 AS a) x;
            SELECT x.a + x.b FROM (SELECT 1 AS a, 2 AS b) AS x;
            SELECT "with it" FROM (SELECT 3 AS "with it") AS "x y";
            SELECT * FROM e, (SELECT e.id) x;
            SELECT * FROM e JOIN (SELECT id FROM i WHERE i.eid = e.id) x ON TRUE;
            SELECT rowid FROM (SELECT id FROM e) x;
            SELECT id FROM (SELECT n FROM e) x;
            SELECT e.id FROM (SELECT id FROM e) x;
            INSERT INTO i (eid, f) SELECT id, d FROM (SELECT * FROM e WHERE n = 1) x ORDER BY id;
            SELECT * FROM i ORDER BY id;
            UPDATE e SET n = (SELECT SUM(k) FROM (SELECT id AS k FROM i WHERE i.eid = e.id) x);
            SELECT * FROM e ORDER BY id;
            DELETE FROM i WHERE id IN (SELECT k FROM (SELECT MAX(id) AS k FROM i GROUP BY eid) x);
            SELECT * FROM i ORDER BY id
            """,
        )
    }

    @Test
    fun subqueries() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            SELECT (SELECT 1), (SELECT d FROM e), EXISTS (SELECT * FROM e), 1 IN (SELECT id FROM e), NULL NOT IN (SELECT id FROM e);
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            SELECT (SELECT MAX(id) FROM e), (SELECT d FROM e WHERE id = 99), (SELECT d FROM e ORDER BY id DESC LIMIT 1);
            SELECT id, (SELECT COUNT(*) FROM i WHERE i.eid = e.id) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i WHERE eid = e.id AND n = e.n) AS k FROM e ORDER BY k DESC, id;
            SELECT id FROM e WHERE EXISTS (SELECT 1 FROM i WHERE i.eid = e.id) ORDER BY id;
            SELECT id FROM e WHERE NOT EXISTS (SELECT 1 FROM i WHERE i.eid = e.id) ORDER BY id;
            SELECT id FROM e WHERE id IN (SELECT eid FROM i) ORDER BY id;
            SELECT id FROM e WHERE id NOT IN (SELECT eid FROM i) ORDER BY id;
            SELECT id FROM e WHERE id NOT IN (SELECT eid FROM i WHERE eid IS NOT NULL) ORDER BY id;
            SELECT id, n IN (SELECT n FROM i), n NOT IN (SELECT n FROM i), n IN (SELECT n FROM i WHERE 1 = 0), n NOT IN (SELECT n FROM i WHERE 1 = 0) FROM e ORDER BY id;
            SELECT id, n IN (SELECT i.n FROM i WHERE i.eid = e.id) FROM e ORDER BY id;
            SELECT id FROM e WHERE id = (SELECT MIN(eid) FROM i) OR n > (SELECT MIN(n) FROM i) ORDER BY id;
            SELECT id FROM e WHERE id >= (SELECT MIN(eid) FROM i WHERE i.n = e.n) ORDER BY id;
            SELECT id FROM e WHERE EXISTS (SELECT 1 FROM i WHERE i.eid = e.id AND EXISTS (SELECT 1 FROM e AS q WHERE q.n = i.n AND q.id > e.id)) ORDER BY id;
            SELECT id, (SELECT (SELECT e.n + i.id) FROM i WHERE i.eid = e.id ORDER BY i.id LIMIT 1) FROM e ORDER BY id;
            SELECT id FROM e WHERE id IN (SELECT id FROM i WHERE n = 1) ORDER BY id;
            SELECT id FROM e WHERE (SELECT id) = 2;
            SELECT n, COUNT(*) FROM e GROUP BY n HAVING COUNT(*) >= (SELECT COUNT(*) FROM i WHERE i.n = e.n) ORDER BY n;
            SELECT n, SUM(id) + (SELECT COUNT(*) FROM i WHERE i.n = e.n) FROM e GROUP BY n ORDER BY n;
            SELECT SUM((SELECT COUNT(*) FROM i WHERE i.eid = e.id)), MAX(id IN (SELECT eid FROM i)) FROM e;
            SELECT (SELECT COUNT(*) FROM i WHERE i.eid = e.id) AS k, COUNT(*) FROM e GROUP BY k ORDER BY k;
            SELECT DISTINCT (SELECT COUNT(*) FROM i WHERE i.eid = e.id) FROM e ORDER BY 1;
            SELECT id, (SELECT SUM(e.id + i.id) FROM i) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i GROUP BY i.n HAVING i.n = e.n) FROM e ORDER BY id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON i.eid = e.id AND i.id = (SELECT MAX(q.id) FROM i q WHERE q.eid = e.id) ORDER BY e.id;
            SELECT e.id, i.id FROM e LEFT JOIN i ON i.eid = e.id WHERE COALESCE(i.n, 0) = (SELECT COUNT(*) FROM i q WHERE q.eid = e.id AND q.n = 1) ORDER BY e.id, i.id;
            SELECT id FROM e ORDER BY (SELECT COUNT(*) FROM i WHERE i.eid = e.id) DESC, id;
            SELECT id FROM e ORDER BY id LIMIT (SELECT COUNT(*) FROM i WHERE n = 1) OFFSET (SELECT 1);
            SELECT id FROM e WHERE id IN ((SELECT 1), (SELECT MAX(eid) FROM i WHERE eid < 5)) ORDER BY id;
            SELECT ((SELECT 1)) + 1, -(SELECT 2), NOT EXISTS (SELECT 1), COALESCE((SELECT f FROM i WHERE id = 99), 'none');
            SELECT (SELECT id, n FROM e);
            SELECT 1 IN (SELECT id, n FROM e);
            SELECT (SELECT * FROM e);
            SELECT id FROM e WHERE EXISTS (SELECT zz FROM i);
            SELECT id FROM e, i WHERE EXISTS (SELECT 1);
            SELECT 1 FROM e, i WHERE EXISTS (SELECT 1 WHERE f = 'a' AND n = 1);
            SELECT 1 FROM i WHERE EXISTS (SELECT 1 FROM e, e AS q WHERE d = 'd1');
            SELECT id FROM e LIMIT (SELECT e.id);
            SELECT id, (SELECT COUNT(*) FROM i JOIN i AS j ON j.id = i.id AND j.id >= e.id) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(j.id) FROM i LEFT JOIN i AS j ON j.eid = e.id AND j.id > i.id) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i JOIN e AS q ON q.id = i.eid AND f < d WHERE q.id = e.id) FROM e ORDER BY id;
            SELECT id FROM e WHERE EXISTS (SELECT DISTINCT n FROM i WHERE i.eid = e.id ORDER BY n DESC) ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM i JOIN i AS j ON j.f > d) FROM e ORDER BY id;
            CREATE TABLE z (x INTEGER CHECK (x IN (SELECT 1)));
            CREATE TABLE z (x INTEGER DEFAULT (SELECT 1));
            CREATE INDEX i_eid ON i (eid, n DESC);
            SELECT id, (SELECT MAX(n) FROM i WHERE i.eid = e.id) FROM e ORDER BY id;
            SELECT f FROM i WHERE eid = (SELECT MIN(id) FROM e) ORDER BY f
            """,
        )
    }

    @Test
    fun subqueriesInWrites() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER DEFAULT 7);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            INSERT INTO i (eid, n) VALUES ((SELECT MAX(id) FROM e), (SELECT COUNT(*) FROM i)), ((SELECT MIN(id) FROM e), (SELECT COUNT(*) FROM i));
            SELECT * FROM i ORDER BY id;
            UPDATE e SET n = (SELECT COUNT(*) FROM i WHERE i.eid = e.id) WHERE id IN (SELECT eid FROM i);
            SELECT * FROM e ORDER BY id;
            UPDATE e SET n = n + (SELECT MAX(n) FROM e);
            SELECT * FROM e ORDER BY id;
            UPDATE i SET f = COALESCE((SELECT d FROM e WHERE e.id = i.eid), f);
            SELECT * FROM i ORDER BY id;
            DELETE FROM e WHERE n < (SELECT MAX(n) FROM e) AND NOT EXISTS (SELECT 1 FROM i WHERE i.eid = e.id);
            SELECT * FROM e ORDER BY id;
            DELETE FROM i WHERE id = (SELECT MAX(id) FROM i);
            SELECT * FROM i ORDER BY id;
            INSERT INTO e (d) SELECT 'new' || f FROM i WHERE f IS NOT NULL AND eid IS NULL;
            SELECT * FROM e ORDER BY id;
            INSERT INTO i SELECT id + 100, eid, f, n FROM i ORDER BY id;
            SELECT * FROM i ORDER BY id;
            INSERT INTO i (f, n) SELECT d, COUNT(*) FROM e LEFT JOIN i ON i.eid = e.id GROUP BY d ORDER BY d;
            SELECT * FROM i ORDER BY id;
            INSERT INTO e (d) SELECT d FROM e;
            INSERT INTO e (d, n) SELECT d FROM e;
            INSERT INTO e SELECT * FROM e WHERE 1 = 0;
            SELECT COUNT(*), MAX(id) FROM e
            """,
        )
    }

    @Test
    fun withClauses() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            WITH c AS (SELECT * FROM e) SELECT * FROM c;
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            WITH c AS (SELECT eid, COUNT(*) AS m FROM i GROUP BY eid) SELECT e.id, c.m FROM e LEFT JOIN c ON c.eid = e.id ORDER BY e.id;
            WITH c (k, m) AS (SELECT eid, COUNT(*) FROM i GROUP BY eid) SELECT k, m FROM c ORDER BY k;
            WITH c (k) AS (SELECT eid, n FROM i) SELECT k FROM c;
            WITH c (k, k) AS (SELECT 1, 2) SELECT * FROM c;
            WITH a AS (SELECT id FROM e WHERE id > 1), b AS (SELECT id + 10 AS id FROM a) SELECT a.id, b.id FROM a, b ORDER BY 1, 2;
            WITH a AS (SELECT id FROM e WHERE id > 1) SELECT p.id, q.id FROM a AS p JOIN a q ON p.id < q.id ORDER BY 1, 2;
            WITH a AS (SELECT id FROM e ORDER BY id DESC LIMIT 2) SELECT COUNT(*), (SELECT MIN(id) FROM a) FROM a;
            WITH a AS (SELECT id FROM e) SELECT id FROM i WHERE id IN (SELECT id FROM a) AND EXISTS (SELECT 1 FROM a WHERE a.id > i.id) ORDER BY id;
            WITH e AS (SELECT 99 AS id) SELECT id FROM e;
            WITH e AS (SELECT 99 AS id), c AS (SELECT id + 1 AS id FROM e) SELECT * FROM e, c;
            WITH e AS (SELECT id FROM e) SELECT id FROM e;
            WITH a AS (SELECT 1 AS v), A AS (SELECT 2 AS v) SELECT v FROM a;
            WITH a AS (SELECT 1 AS v) SELECT (WITH a AS (SELECT 2 AS v) SELECT v FROM a), v FROM a;
            WITH a AS (SELECT 1 AS v) SELECT * FROM (WITH a AS (SELECT 2 AS v) SELECT v FROM a) x, a;
            WITH a AS (SELECT 1 AS v) SELECT (WITH b AS (SELECT v + 1 AS v FROM a) SELECT v FROM b) FROM a;
            SELECT (WITH a AS (SELECT 1 AS v) SELECT v FROM a), (SELECT v FROM a);
            SELECT id, (WITH c AS (SELECT eid FROM i) SELECT COUNT(*) FROM c WHERE c.eid = e.id) FROM e ORDER BY id;
            SELECT id FROM e WHERE id IN (WITH c AS (SELECT eid FROM i) SELECT eid FROM c) ORDER BY id;
            SELECT EXISTS (WITH c AS (SELECT 1) SELECT * FROM c WHERE 1 = 0);
            WITH a AS (SELECT 2 AS v) SELECT id FROM e ORDER BY id LIMIT (SELECT v FROM a) OFFSET (SELECT v - 1 FROM a);
            WITH a AS (SELECT 1 AS v) SELECT a.v, x.* FROM a LEFT JOIN a AS x ON x.v = 2;
            WITH a AS (SELECT 1 AS v) SELECT nosuch FROM a;
            WITH a AS (SELECT 7 AS v) INSERT INTO e (d, n) SELECT 'w', v FROM a;
            WITH a AS (SELECT 8 AS v) INSERT INTO e (d, n) VALUES ('w2', (SELECT v FROM a)), ('w3', (SELECT v + 1 FROM a));
            INSERT INTO e (d, n) WITH a AS (SELECT 9 AS v) SELECT 'w4', v FROM a;
            INSERT INTO e WITH a AS (SELECT 50 AS v) SELECT v, 'w5', v FROM a;
            WITH a AS (SELECT 'o' AS v) INSERT INTO e (d) WITH a AS (SELECT 'inner' AS v) SELECT v FROM a;
            SELECT * FROM e ORDER BY id;
            WITH m AS (SELECT MAX(n) AS v FROM e) UPDATE e SET n = (SELECT v FROM m) WHERE n IS NULL OR id IN (SELECT eid FROM i);
            SELECT * FROM e ORDER BY id;
            WITH big AS (SELECT id FROM e WHERE id > 5) DELETE FROM e WHERE id IN (SELECT id FROM big);
            SELECT * FROM e ORDER BY id;
            WITH e AS (SELECT 1 AS id) DELETE FROM e WHERE id IN (SELECT id FROM e);
            SELECT * FROM e ORDER BY id;
            WITH e AS (SELECT 'z' AS v) INSERT INTO e (d) SELECT v FROM e;
            SELECT * FROM e ORDER BY id;
            WITH a AS (SELECT 1 AS v) UPDATE a SET v = 2;
            WITH a AS (SELECT 1 AS v) CREATE TABLE b (x INTEGER)
            """,
        )
    }

    private fun randomSubqueries(seed: Int, queries: Boolean = false, combined: Boolean = false) {
        val rnd = Random(seed)
        val sources = Sources(rnd, queries, combined)
        joinTables(rnd)
        val keys = listOf("id", "a", "d")
        fun table() = sources.next()
        fun not() = if (rnd.nextInt(3) == 0) "NOT " else ""
        /** A condition with a subquery on the next of [names]; the ones before may be used in it. */
        fun condition(names: List<String>): String {
            val x = names.random(rnd)
            val y = "xyzw"[names.size].toString()
            val all = names + y
            val g = Gen(rnd) { "${all.random(rnd)}.$it" }
            val inner = Gen(rnd) { "$y.$it" }
            val parts = ArrayList<String>()
            if (rnd.nextInt(4) != 0) parts += "$y.${keys.random(rnd)} ${if (rnd.nextInt(3) == 0) g.cmp() else "="} $x.${keys.random(rnd)}"
            if (rnd.nextInt(3) == 0) parts += (if (rnd.nextBoolean()) g else inner).bool(1)
            if (names.size < 3 && rnd.nextInt(4) == 0) parts += condition(all)
            fun inside() = sources.next({ "${names.random(rnd)}.$it" })
            val from = StringBuilder("FROM ${inside()} AS $y")
            if (rnd.nextInt(3) == 0) {
                // A join in the subquery; its ON may use the tables outside too.
                val j = "j$y"
                val on = Gen(rnd) { "${(all + j).random(rnd)}.$it" }
                from.append(if (rnd.nextBoolean()) " JOIN" else " LEFT JOIN").append(" ${inside()} AS $j ON $j.${keys.random(rnd)} = $y.${keys.random(rnd)}")
                if (rnd.nextInt(3) != 0) from.append(" AND $j.${keys.random(rnd)} ${on.cmp()} $x.${keys.random(rnd)}")
                if (rnd.nextInt(3) == 0) from.append(" AND ${on.bool(1)}")
                if (rnd.nextInt(3) == 0) parts += "$j.${keys.random(rnd)} ${on.cmp()} ${(names + y).random(rnd)}.${keys.random(rnd)}"
            }
            if (parts.isNotEmpty()) from.append(" WHERE " + parts.shuffled(rnd).joinToString(" AND "))
            fun having() = if (rnd.nextBoolean()) "" else " HAVING COUNT(*) ${g.cmp()} ${if (rnd.nextBoolean()) "$x.${keys.random(rnd)}" else "2"}"
            return when (rnd.nextInt(9)) {
                // Not both: in EXISTS, SQLite leaves out DISTINCT even where OFFSET makes it matter.
                6 -> "${not()}EXISTS (SELECT ${if (rnd.nextBoolean()) "DISTINCT $y.a $from ORDER BY 1" else "$y.a $from ORDER BY 1 LIMIT 1 OFFSET ${rnd.nextInt(3)}"})"
                7 -> keys.random(rnd).let { k -> "$x.${keys.random(rnd)} ${not()}IN (SELECT $y.$k $from GROUP BY $y.$k${having()})" }
                8 -> "$x.${keys.random(rnd)} ${g.cmp()} (SELECT COUNT(*) $from GROUP BY $y.d${having()} ORDER BY $y.d LIMIT 1)"
                0 -> "${not()}EXISTS (SELECT * $from)"
                1, 2 -> "$x.${keys.random(rnd)} ${not()}IN (SELECT $y.${keys.random(rnd)} $from)"
                3 -> "$x.b ${not()}IN (SELECT $y.b $from)"
                4 -> "$x.${keys.random(rnd)} ${g.cmp()} (SELECT ${listOf("MIN", "MAX", "SUM", "COUNT").random(rnd)}($y.${keys.random(rnd)}) $from)"
                else -> "$x.${keys.random(rnd)} ${g.cmp()} (SELECT $y.${keys.random(rnd)} $from ORDER BY $y.${keys.random(rnd)}, $y.id LIMIT 1)"
            }
        }
        repeat(3000) {
            val g = Gen(rnd) { "x.$it" }
            val with = sources.with()
            val c = condition(listOf("x"))
            both(
                with + when (rnd.nextInt(7)) {
                    0 -> "SELECT x.id, $c FROM ${table()} AS x ORDER BY x.id"
                    1 -> "SELECT x.id FROM ${table()} AS x WHERE ($c) ${if (rnd.nextBoolean()) "AND" else "OR"} ${g.bool(1)} ORDER BY x.id"
                    2 -> "SELECT x.id, y.id FROM ${table()} AS x LEFT JOIN ${table()} AS y ON x.a = y.d AND ${condition(listOf("x", "y"))} ORDER BY x.id, y.id"
                    3 -> "SELECT x.id, x.a, x.d, x.b, x.c, COUNT(*) FROM ${table()} AS x GROUP BY x.id, x.a, x.d, x.b, x.c HAVING $c ORDER BY x.id"
                    4 -> "SELECT x.id FROM ${table()} AS x ORDER BY $c, x.id LIMIT 5"
                    else -> "SELECT x.id FROM ${table()} AS x WHERE $c ORDER BY x.id"
                },
            )
        }
        assertTrue(comparedRows > (if (queries) 7_000 else 10_000), "compared only $comparedRows rows")
        assertTrue(comparedErrors < 30, "$comparedErrors statements failed on both sides")
        assertEquals(0, ours.openSnapshots())
    }

    @Test
    fun randomSubqueriesMatchSqlite1() = randomSubqueries(1)

    @Test
    fun randomSubqueriesMatchSqlite2() = randomSubqueries(2)

    @Test
    fun randomSubqueriesMatchSqlite3() = randomSubqueries(3)

    @Test
    fun randomSubqueriesOverQueriesMatchSqlite() = randomSubqueries(6, queries = true)

    @Test
    fun randomJoinsOfCombinedQueriesMatchSqlite() = randomJoins(7, queries = true, combined = true)

    @Test
    fun randomSubqueriesOverCombinedQueriesMatchSqlite() = randomSubqueries(8, queries = true, combined = true)

    private fun setOp(rnd: Random) = listOf("UNION", "UNION ALL", "INTERSECT", "EXCEPT").random(rnd)

    @Test
    fun combinedQueries() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, d TEXT UNIQUE, n INTEGER);
            CREATE TABLE i (id INTEGER PRIMARY KEY, eid INTEGER, f TEXT, n INTEGER);
            SELECT id FROM e UNION SELECT id FROM i;
            SELECT COUNT(*) FROM (SELECT id FROM e EXCEPT SELECT id FROM i) x;
            INSERT INTO e (d, n) VALUES ('d1', 1), ('d2', NULL), ('d3', 3), ('d4', 1);
            INSERT INTO i (eid, f, n) VALUES (1, 'a', 1), (1, 'b', NULL), (3, 'c', 1), (NULL, 'x', 3), (9, 'y', 2);
            SELECT n FROM e UNION SELECT n FROM i ORDER BY n;
            SELECT n FROM e UNION ALL SELECT n FROM i ORDER BY 1 DESC;
            SELECT n FROM e INTERSECT SELECT n FROM i ORDER BY n;
            SELECT n FROM i EXCEPT SELECT n FROM e ORDER BY n;
            SELECT n FROM e EXCEPT SELECT NULL ORDER BY n;
            SELECT id FROM e UNION SELECT eid FROM i INTERSECT SELECT n FROM i ORDER BY id;
            SELECT id FROM e EXCEPT SELECT eid FROM i UNION ALL SELECT n FROM i ORDER BY id;
            SELECT n, d FROM e UNION ALL SELECT n, f FROM i ORDER BY d DESC, n LIMIT 4 OFFSET 2;
            SELECT n, COUNT(*) FROM e GROUP BY n UNION SELECT eid, COUNT(*) FROM i GROUP BY eid HAVING COUNT(*) > 1 ORDER BY 1, 2;
            SELECT DISTINCT n FROM e UNION ALL SELECT DISTINCT n FROM i ORDER BY n;
            SELECT e.id, i.id FROM e JOIN i ON i.eid = e.id UNION SELECT e.id, NULL FROM e LEFT JOIN i ON i.eid = e.id WHERE i.id IS NULL ORDER BY 1, 2;
            SELECT id FROM e WHERE id IN (SELECT eid FROM i UNION SELECT 4) ORDER BY id;
            SELECT id FROM e WHERE id NOT IN (SELECT eid FROM i UNION SELECT 4) ORDER BY id;
            SELECT id, (SELECT e.n UNION ALL SELECT i.n FROM i WHERE i.eid = e.id ORDER BY 1 DESC LIMIT 1) FROM e ORDER BY id;
            SELECT id, (SELECT COUNT(*) FROM (SELECT f FROM i WHERE i.eid = e.id UNION SELECT e.d) x) FROM e ORDER BY id;
            SELECT id FROM e WHERE EXISTS (SELECT n FROM i WHERE i.eid = e.id INTERSECT SELECT e.n) ORDER BY id;
            WITH c AS (SELECT n FROM e UNION SELECT n FROM i) SELECT p.n, q.n FROM c p JOIN c q ON p.n < q.n ORDER BY 1, 2;
            WITH c (k) AS (SELECT id FROM e EXCEPT SELECT 1) SELECT k FROM c UNION ALL SELECT k + 10 FROM c ORDER BY k;
            SELECT id FROM e UNION SELECT id FROM e ORDER BY id LIMIT (SELECT 1 UNION SELECT 2 ORDER BY 1 DESC LIMIT 1);
            SELECT 1 EXCEPT SELECT 1;
            SELECT id FROM e UNION SELECT id, n FROM e;
            SELECT id FROM e ORDER BY id UNION SELECT 1;
            SELECT id FROM e UNION SELECT 1 ORDER BY 3;
            SELECT id FROM e UNION SELECT 1 ORDER BY nosuch;
            SELECT 1 INTERSECT ALL SELECT 1;
            INSERT INTO i (eid, f) SELECT id, d FROM e WHERE id < 3 UNION ALL SELECT eid, f FROM i WHERE n = 1 ORDER BY 2;
            SELECT * FROM i ORDER BY id;
            UPDATE e SET n = (SELECT MAX(v) FROM (SELECT e.id AS v UNION SELECT i.id FROM i WHERE i.eid = e.id) x);
            SELECT * FROM e ORDER BY id;
            DELETE FROM i WHERE id IN (SELECT id FROM i EXCEPT SELECT n FROM e);
            SELECT * FROM i ORDER BY id
            """,
        )
    }

    private fun randomCombined(seed: Int) {
        val rnd = Random(seed)
        val sources = Sources(rnd, queries = true, combined = true)
        joinTables(rnd)
        /** Queries of [types] combined; [outer] is a column of a query around them. */
        fun query(types: String, outer: ((String) -> String)?): String = List(rnd.nextInt(2, 5)) {
            val g = Gen(rnd) { if (outer != null && rnd.nextInt(4) == 0) outer(it) else "p.$it" }
            val outputs = types.map { t -> when (t) { 'i' -> if (rnd.nextInt(3) == 0) g.int(1) else "p.${listOf("a", "d", "id").random(rnd)}"; 't' -> if (rnd.nextInt(3) == 0) g.text(1) else "p.b"; else -> "p.c" } }
            val from = "FROM ${sources.next(outer, 1)} AS p"
            val where = if (rnd.nextInt(3) == 0) "" else " WHERE ${g.bool(1)}"
            when (rnd.nextInt(5)) {
                0 -> "SELECT DISTINCT ${outputs.joinToString(", ")} $from$where"
                1 -> "SELECT ${types.map { if (it == 'i') "COUNT(p.a)" else if (it == 't') "MAX(p.b)" else "MIN(p.c)" }.joinToString(", ")} $from$where" + if (rnd.nextBoolean()) " GROUP BY p.d" else ""
                else -> "SELECT ${outputs.joinToString(", ")} $from$where"
            }
        }.reduce { a, b -> "$a ${setOp(rnd)} $b" }
        repeat(3000) {
            val with = sources.with()
            val types = List(rnd.nextInt(1, 4)) { "itb".random(rnd) }.joinToString("")
            // Ordered by every column, equal rows are the same row; without an order only what is there counts.
            val order = " ORDER BY " + types.indices.shuffled(rnd).joinToString(", ") { "${it + 1}${if (rnd.nextBoolean()) " DESC" else ""}" }
            val outer = { col: String -> "x.$col" }
            when (rnd.nextInt(7)) {
                0 -> both("$with${query(types, null)}", ordered = false)
                1 -> both("${with}SELECT x.id, x.a ${if (rnd.nextBoolean()) "NOT " else ""}IN (${query("i", outer)}) FROM ti AS x ORDER BY x.id")
                2 -> both("${with}SELECT x.id FROM t AS x WHERE ${if (rnd.nextBoolean()) "NOT " else ""}EXISTS (${query(types, outer)}) ORDER BY x.id")
                3 -> both("${with}SELECT x.id, (${query("i", outer)} ORDER BY 1${if (rnd.nextBoolean()) " DESC" else ""} LIMIT 1 OFFSET ${rnd.nextInt(3)}) FROM t AS x ORDER BY x.id")
                else -> both("$with${query(types, null)}$order" + if (rnd.nextBoolean()) " LIMIT ${rnd.nextInt(1, 9)} OFFSET ${rnd.nextInt(0, 4)}" else "")
            }
        }
        assertTrue(comparedRows > 10_000, "compared only $comparedRows rows")
        assertTrue(comparedErrors < 30, "$comparedErrors statements failed on both sides")
        assertEquals(0, ours.openSnapshots())
    }

    @Test
    fun randomCombinedQueriesMatchSqlite1() = randomCombined(1)

    @Test
    fun randomCombinedQueriesMatchSqlite2() = randomCombined(2)

    @Test
    fun recursiveQueries() {
        script(
            """
            CREATE TABLE e (id INTEGER PRIMARY KEY, p INTEGER, d TEXT);
            CREATE TABLE g (a INTEGER, b INTEGER);
            WITH RECURSIVE r (id) AS (SELECT id FROM e UNION ALL SELECT e.id FROM r JOIN e ON e.p = r.id) SELECT * FROM r;
            INSERT INTO e VALUES (1, NULL, 'a'), (2, 1, 'b'), (3, 1, 'c'), (4, 2, 'd'), (5, 4, 'e'), (6, NULL, 'f'), (7, 6, 'g');
            INSERT INTO g VALUES (1, 2), (2, 3), (3, 1), (3, 4), (4, 4), (5, 6), (NULL, 1), (6, NULL);
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 5) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r WHERE n < 5) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r) SELECT n FROM r LIMIT 4;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r LIMIT 4) SELECT COUNT(*), SUM(n) FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 9 LIMIT 3 OFFSET 2) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 9 LIMIT 0) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r LIMIT -1 OFFSET 1) SELECT * FROM r LIMIT 2;
            WITH RECURSIVE r (id, k) AS (SELECT id, 0 FROM e WHERE p IS NULL UNION ALL SELECT e.id, k + 1 FROM r JOIN e ON e.p = r.id) SELECT * FROM r ORDER BY id;
            WITH RECURSIVE r (id, k) AS (SELECT id, 0 FROM e WHERE p IS NULL UNION ALL SELECT e.id, k + 1 FROM e JOIN r ON e.p = r.id) SELECT * FROM r ORDER BY id;
            WITH RECURSIVE r (id, path) AS (SELECT id, d FROM e WHERE p IS NULL UNION ALL SELECT e.id, path || '/' || d FROM r, e WHERE e.p = r.id) SELECT path FROM r ORDER BY path;
            WITH RECURSIVE r (id) AS (SELECT 5 UNION ALL SELECT p FROM e JOIN r ON e.id = r.id) SELECT * FROM r ORDER BY id;
            WITH RECURSIVE r (id) AS (SELECT 5 UNION ALL SELECT e.p FROM r LEFT JOIN e ON e.id = r.id WHERE r.id IS NOT NULL) SELECT * FROM r ORDER BY id;
            WITH RECURSIVE r (v) AS (SELECT 1 UNION SELECT b FROM r JOIN g ON g.a = v) SELECT * FROM r ORDER BY v;
            WITH RECURSIVE r (v) AS (SELECT 5 UNION SELECT b FROM r JOIN g ON g.a IS v) SELECT * FROM r ORDER BY v;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT 1 UNION SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT id FROM e EXCEPT SELECT 1 UNION ALL SELECT n + 10 FROM r WHERE n < 20) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT COUNT(*) FROM e UNION ALL SELECT n - 1 FROM r WHERE n > 0) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE b (n) AS (SELECT 2), r (n) AS (SELECT n FROM b UNION ALL SELECT r.n + b.n FROM r JOIN b ON TRUE WHERE r.n < 9) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT r.n + q.n FROM (SELECT MAX(id) AS n FROM e) q, r WHERE r.n < 30) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3), s (n) AS (SELECT 10 UNION ALL SELECT s.n + 1 FROM s JOIN r ON s.n = r.n + 9) SELECT * FROM s ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + (SELECT MAX(id) FROM e WHERE id <= r.n) FROM r WHERE n < 30) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE EXISTS (SELECT 1 FROM e WHERE p = r.n)) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n IN (SELECT p FROM e) LIMIT 9) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT (WITH r (n) AS (SELECT 7) SELECT n FROM r) FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 4) SELECT p.n, q.n FROM r p JOIN r q ON p.n < q.n ORDER BY 1, 2;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 9) SELECT n FROM r LEFT JOIN e ON e.id = n WHERE e.id IS NULL ORDER BY n;
            WITH RECURSIVE e (id) AS (SELECT 1 UNION ALL SELECT id + 1 FROM e WHERE id < 3) SELECT id FROM e ORDER BY id;
            WITH RECURSIVE r (n, z) AS (SELECT 1, NULL UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            WITH RECURSIVE r (n, z) AS (SELECT 1, 'a' UNION ALL SELECT n + 1, NULL FROM r WHERE n < 3) SELECT * FROM r ORDER BY n;
            SELECT id, (WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 5) SELECT SUM(n) FROM r WHERE n <= e.id) FROM e ORDER BY id;
            SELECT id FROM e WHERE id IN (WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n * 2 FROM r WHERE n < 99) SELECT n FROM r) ORDER BY id;
            SELECT * FROM (WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT n FROM r) x ORDER BY n;
            WITH RECURSIVE r (n) AS (SELECT n FROM r) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT MAX(n) FROM r) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n FROM (SELECT n FROM r) x) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT x.n FROM r x, r y) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n FROM s), s (n) AS (SELECT n FROM r) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n, 2 FROM r) SELECT * FROM r;
            WITH RECURSIVE r (n) AS (SELECT 20 UNION ALL SELECT n + 1 FROM r WHERE n < 23) INSERT INTO e (id, p) SELECT n, n - 1 FROM r;
            SELECT * FROM e ORDER BY id;
            WITH RECURSIVE r (id) AS (SELECT 21 UNION ALL SELECT e.id FROM r JOIN e ON e.p = r.id) UPDATE e SET d = 'under' WHERE id IN (SELECT id FROM r);
            SELECT * FROM e ORDER BY id;
            WITH RECURSIVE r (id) AS (SELECT 1 UNION ALL SELECT e.id FROM r JOIN e ON e.p = r.id) DELETE FROM e WHERE id IN (SELECT id FROM r);
            SELECT * FROM e ORDER BY id
            """,
        )
    }

    /** Recursions that end: with UNION over the values of the tables, or with a number that counts up. */
    private fun randomRecursive(seed: Int) {
        val rnd = Random(seed)
        val sources = Sources(rnd, queries = true, combined = true)
        joinTables(rnd)
        val keys = listOf("id", "a", "d")
        repeat(3000) {
            val with = sources.with()
            val g = Gen(rnd) { if (rnd.nextInt(3) == 0 && it in keys) "r.v" else "p.$it" }
            val counted = rnd.nextBoolean()
            val op = if (counted && rnd.nextBoolean()) "UNION ALL" else "UNION"
            val k = if (counted) ", 0" else ""
            // Adding 0 gives it a type also where the column is always NULL, which is an intended difference.
            val start = List(rnd.nextInt(1, 3)) { "SELECT q.${keys.random(rnd)} + 0$k FROM ${sources.next(null, 1)} AS q" + if (rnd.nextBoolean()) " WHERE ${Gen(rnd) { c -> "q.$c" }.bool(1)}" else "" }
                .reduce { a, b -> "$a ${setOp(rnd)} $b" }
            val table = "${sources.next(null, 1)} AS p"
            val on = "p.${keys.random(rnd)} ${if (rnd.nextInt(4) == 0) "IS" else "="} r.v" + if (rnd.nextInt(3) == 0) " AND ${g.bool(1)}" else ""
            val from = when (rnd.nextInt(4)) { 0 -> "$table JOIN r ON $on"; 1 -> "r LEFT JOIN $table ON $on"; 2 -> "r, $table"; else -> "r JOIN $table ON $on" }
            val where = listOfNotNull(
                if (counted) "r.k < 2" else null,
                if (", " in from) on else null,
                if (rnd.nextInt(3) == 0) g.bool(1) else null,
                if (rnd.nextInt(4) == 0) "${if (rnd.nextBoolean()) "NOT " else ""}EXISTS (SELECT 1 FROM t AS s WHERE s.a = r.v)" else null,
            )
            val next = "SELECT p.${keys.random(rnd)}${if (counted) ", r.k + 1" else ""} FROM $from" + if (where.isEmpty()) "" else " WHERE ${where.joinToString(" AND ") { "($it)" }}"
            val r = "r (v${if (counted) ", k" else ""}) AS ($start $op $next)"
            val sql = if (with.isEmpty()) "WITH RECURSIVE $r " else with.replaceFirst("WITH ", "WITH RECURSIVE ").trimEnd() + ", $r "
            // With UNION ALL there can be thousands of rows: rather count the equal ones.
            when (rnd.nextInt(4)) {
                0 -> both("${sql}SELECT x.id, (SELECT COUNT(*) FROM r WHERE r.v = x.a) FROM t AS x ORDER BY x.id")
                1 -> both("${sql}SELECT DISTINCT m.v, n.v FROM r AS m JOIN (SELECT DISTINCT v FROM r) AS n ON m.v < n.v ORDER BY 1, 2 LIMIT 20")
                else -> both("${sql}SELECT v${if (counted) ", k" else ""}, COUNT(*) FROM r GROUP BY v${if (counted) ", k" else ""} ORDER BY 1${if (counted) ", 2" else ""}")
            }
        }
        assertTrue(comparedRows > 10_000, "compared only $comparedRows rows")
        assertTrue(comparedErrors < 30, "$comparedErrors statements failed on both sides")
        assertEquals(0, ours.openSnapshots())
    }

    @Test
    fun randomRecursiveQueriesMatchSqlite1() = randomRecursive(1)

    @Test
    fun randomRecursiveQueriesMatchSqlite2() = randomRecursive(2)

    @Test
    fun windowFunctions() {
        script("CREATE TABLE t (id INTEGER PRIMARY KEY, g TEXT, v INTEGER); CREATE TABLE none (id INTEGER PRIMARY KEY, over INTEGER, partition INTEGER)")
        both("INSERT INTO t (g, v) VALUES ('a', 10), ('a', 10), ('b', NULL), ('b', 5), (NULL, 7), (NULL, NULL), ('a', 3), ('b', 5)")
        for (sql in listOf(
            "SELECT id, ROW_NUMBER() OVER (ORDER BY id DESC), RANK() OVER (ORDER BY v), DENSE_RANK() OVER (ORDER BY v DESC) FROM t ORDER BY id",
            "SELECT id, RANK() OVER (PARTITION BY g ORDER BY v), DENSE_RANK() OVER (PARTITION BY g ORDER BY v), RANK() OVER (), DENSE_RANK() OVER (PARTITION BY g) FROM t ORDER BY id",
            "SELECT id, SUM(v) OVER (ORDER BY v), SUM(v) OVER (PARTITION BY g ORDER BY id), COUNT(*) OVER (), COUNT(v) OVER (PARTITION BY g) FROM t ORDER BY id",
            "SELECT id, MIN(v) OVER (ORDER BY id), MAX(v) OVER (PARTITION BY g ORDER BY id DESC), MAX(g) OVER (ORDER BY v), COUNT(v) OVER (ORDER BY g, v DESC) FROM t ORDER BY id",
            "SELECT id, LAG(v) OVER (ORDER BY id), LEAD(v) OVER (ORDER BY id), LAG(v, 2, -1) OVER (ORDER BY id), LAG(id, 1, v) OVER (PARTITION BY g ORDER BY id) FROM t ORDER BY id",
            "SELECT id, LAG(v, 0) OVER (ORDER BY id), LAG(v, -1, 0) OVER (ORDER BY id), LEAD(v, -2) OVER (ORDER BY id), LAG(v, NULL, 9) OVER (ORDER BY id), LEAD(id, v, 0) OVER (ORDER BY id) FROM t ORDER BY id",
            "SELECT LAG(id, 9223372036854775807, 1) OVER (ORDER BY id), LAG(id, -9223372036854775808, 2) OVER (ORDER BY id), LEAD(id, -9223372036854775808, 3) OVER (ORDER BY id), " +
                "LEAD(id, 9223372036854775807) OVER (ORDER BY id), LAG(id, 8, 0) OVER (ORDER BY id), LAG(id, 7, 0) OVER (ORDER BY id), LEAD(id, 7, 0) OVER (ORDER BY id) FROM t ORDER BY id",
            "SELECT id, COUNT(*) OVER (PARTITION BY v), COUNT(v) OVER () FROM t ORDER BY id",
            "SELECT id, RANK() OVER (ORDER BY g), RANK() OVER (ORDER BY g DESC), RANK() OVER (PARTITION BY g), LAG(1, (id - 1) * 10) OVER (), LAG(1, (id - 1) * 10, id) OVER (PARTITION BY v) FROM t ORDER BY id",
            "SELECT id, ROW_NUMBER() OVER (PARTITION BY g ORDER BY id) * 10 + COUNT(*) OVER () AS n FROM t WHERE id > 2 ORDER BY n DESC, id LIMIT 3 OFFSET 1",
            "SELECT id FROM t ORDER BY ROW_NUMBER() OVER (ORDER BY v DESC, id) DESC LIMIT 4",
            "SELECT id, RANK() OVER (ORDER BY v) FROM t ORDER BY 2, 1",
            "SELECT id, RANK() OVER (ORDER BY v) FROM t ORDER BY RANK() OVER (ORDER BY v) DESC, id",
            "SELECT DISTINCT COUNT(*) OVER (PARTITION BY g) AS n FROM t ORDER BY n",
            "SELECT DISTINCT g, SUM(v) OVER (PARTITION BY g) FROM t ORDER BY SUM(v) OVER (PARTITION BY g), g LIMIT 2",
            "SELECT COUNT(*) OVER (), ROW_NUMBER() OVER () FROM none",
            "SELECT ROW_NUMBER() OVER (), SUM(1) OVER (), LAG(1) OVER ()",
            "SELECT ROW_NUMBER() OVER () WHERE FALSE",
            // On groups.
            "SELECT g, COUNT(*), SUM(COUNT(*)) OVER (ORDER BY g), RANK() OVER (ORDER BY MAX(v) DESC), LAG(SUM(v)) OVER (ORDER BY g) FROM t GROUP BY g ORDER BY g",
            "SELECT g || 'x', RANK() OVER (PARTITION BY COUNT(*) ORDER BY g || 'x') FROM t GROUP BY g || 'x' HAVING COUNT(*) > 1 ORDER BY 1",
            "SELECT COUNT(*), COUNT(*) OVER (), SUM(COUNT(*)) OVER () FROM t",
            "SELECT MAX(v), ROW_NUMBER() OVER () FROM t",
            "SELECT g FROM t GROUP BY g ORDER BY ROW_NUMBER() OVER (ORDER BY COUNT(*) DESC, g DESC)",
            "SELECT v, COUNT(*) OVER (PARTITION BY v) FROM t GROUP BY v ORDER BY v",
            // In and around other queries.
            "SELECT id, g FROM (SELECT id, g, ROW_NUMBER() OVER (PARTITION BY g ORDER BY id) AS n FROM t) AS x WHERE n = 1 ORDER BY id",
            "WITH x AS (SELECT id, LAG(id) OVER (ORDER BY id) AS p FROM t WHERE v IS NOT NULL) SELECT id, id - p FROM x WHERE id - p > 1 ORDER BY id",
            "SELECT MIN(id), COUNT(*) AS n FROM (SELECT id, id - ROW_NUMBER() OVER (ORDER BY id) AS run FROM t WHERE v IS NOT NULL) AS x GROUP BY run ORDER BY n DESC, 1",
            "SELECT id, (SELECT SUM(u.v) OVER (ORDER BY u.id DESC) FROM t AS u WHERE u.id <= t.id ORDER BY u.id LIMIT 1) FROM t ORDER BY id",
            "SELECT id, (SELECT MAX(n) FROM (SELECT ROW_NUMBER() OVER (ORDER BY u.id) + t.id AS n FROM t AS u WHERE u.g = t.g) AS x) FROM t ORDER BY id",
            "SELECT id, ROW_NUMBER() OVER (ORDER BY (SELECT COUNT(*) FROM t AS u WHERE u.v < t.v), id), SUM((SELECT COUNT(*) FROM t AS u WHERE u.id < t.id)) OVER (ORDER BY id) FROM t ORDER BY id",
            "SELECT id, (SELECT u.id FROM t AS u WHERE u.id = COUNT(*)) FROM t GROUP BY id ORDER BY id",
            "SELECT id FROM t WHERE id IN (SELECT ROW_NUMBER() OVER (ORDER BY v) FROM t WHERE v > 5) ORDER BY id",
            "SELECT EXISTS (SELECT ROW_NUMBER() OVER () FROM t), EXISTS (SELECT 1 FROM t ORDER BY RANK() OVER ()), EXISTS (SELECT RANK() OVER () FROM none), EXISTS (SELECT SUM(id) OVER () FROM t LIMIT 1 OFFSET 7), " +
                "EXISTS (SELECT SUM(id) OVER () FROM t LIMIT 1 OFFSET 8), EXISTS (SELECT COUNT(*) OVER () FROM t GROUP BY g HAVING COUNT(*) > 2)",
            "SELECT EXISTS (SELECT DISTINCT ROW_NUMBER() OVER () FROM t LIMIT 1 OFFSET 7)",
            "SELECT 9 AS n UNION SELECT ROW_NUMBER() OVER (ORDER BY id) FROM t EXCEPT SELECT RANK() OVER (ORDER BY v) FROM t ORDER BY n",
            "WITH RECURSIVE r (n) AS (SELECT ROW_NUMBER() OVER (ORDER BY id) FROM t UNION ALL SELECT n + 10 FROM r WHERE n < 9) SELECT COUNT(*), SUM(n) FROM r",
            "SELECT t.id, u.id, COUNT(*) OVER (PARTITION BY t.id), LEAD(u.id) OVER (PARTITION BY t.g ORDER BY t.id, u.id) FROM t LEFT JOIN t AS u ON u.v = t.v AND u.id <> t.id ORDER BY t.id, u.id",
            // OVER and PARTITION are names elsewhere.
            "SELECT COUNT(*) over FROM t",
            "SELECT COUNT(*) over UNION SELECT 2 ORDER BY over",
            "SELECT SUM(over) OVER (PARTITION BY partition ORDER BY over) AS over FROM none",
            // Errors on both sides.
            "SELECT id FROM t WHERE ROW_NUMBER() OVER () = 1",
            "SELECT g FROM t GROUP BY g HAVING RANK() OVER () = 1",
            "SELECT COUNT(*) FROM t GROUP BY RANK() OVER ()",
            "SELECT RANK() OVER () AS r FROM t GROUP BY r",
            "SELECT RANK() OVER () FROM t GROUP BY 1",
            "SELECT t.id FROM t JOIN t AS u ON ROW_NUMBER() OVER () = 1",
            "SELECT id FROM t LIMIT ROW_NUMBER() OVER ()",
            "SELECT SUM(RANK() OVER ()) FROM t",
            "SELECT SUM(RANK() OVER ()) OVER () FROM t",
            "SELECT RANK() OVER (ORDER BY RANK() OVER ()) FROM t",
            "SELECT COUNT(DISTINCT v) OVER () FROM t",
            "SELECT v AS w, RANK() OVER (ORDER BY w) FROM t",
            "SELECT ROW_NUMBER() FROM t",
            "SELECT RANK(1) OVER () FROM t",
            "SELECT LAG() OVER () FROM t",
            "SELECT LAG(v, 1, 1, 1) OVER () FROM t",
            "SELECT LENGTH(g) OVER () FROM t",
            "SELECT COUNT(*) OVER w FROM t",
            "UPDATE t SET v = ROW_NUMBER() OVER ()",
            "INSERT INTO t (v) VALUES (ROW_NUMBER() OVER ())",
            "DELETE FROM t WHERE id = 99 RETURNING ROW_NUMBER() OVER ()",
            "WITH RECURSIVE r (n) AS (SELECT 1 UNION ALL SELECT n + ROW_NUMBER() OVER () FROM r WHERE n < 9) SELECT n FROM r",
            "SELECT SUM(id + 9223372036854775800) OVER (ORDER BY id) FROM t",
        )) both(sql)
        both("INSERT INTO t (g, v) SELECT 'n', ROW_NUMBER() OVER (ORDER BY id DESC) FROM t ORDER BY id")
        both("UPDATE t SET v = (SELECT n FROM (SELECT id AS i, RANK() OVER (ORDER BY v DESC) AS n FROM t) AS x WHERE i = t.id)")
        both("SELECT * FROM t ORDER BY id")
        assertEquals(0, ours.openSnapshots())
    }

    /** Window functions over joins, groups and queries. Where ties would make the result a matter of chance, the window's order ends with the ids. */
    private fun randomWindows(seed: Int) {
        val rnd = Random(seed)
        // Half of them on the tables themselves, as few rows are left of the queries.
        val queries = Sources(rnd, queries = true)
        val tables = Sources(rnd, queries = false)
        joinTables(rnd)
        fun desc() = if (rnd.nextBoolean()) " DESC" else ""
        /** A window function of values [value], in a window of [part]; [total] is an order without ties. */
        fun window(value: () -> String, part: () -> String, total: List<String>): String {
            // Not a number alone, which is an error here.
            fun key() = part().let { if (it.toLongOrNull() != null) "COALESCE($it, 0)" else it }
            val fn = rnd.nextInt(10)
            val by = if (rnd.nextInt(3) == 0) "" else "PARTITION BY " + List(rnd.nextInt(1, 3)) { key() }.joinToString(", ")
            val some = List(rnd.nextInt(0, 3)) { key() + desc() }
            val order = if (fn < 4) some + total.shuffled(rnd).map { it + desc() } else some
            val call = when (fn) {
                0 -> "ROW_NUMBER()"
                1 -> "LAG(${value()})"
                // With a negative number, SQLite's LAG only finds the next row, not those after it (SqlTest has the results here).
                2 -> "LAG(${value()}, ${if (rnd.nextBoolean()) "${rnd.nextInt(-1, 4)}" else value().let { "$it * $it" }}${if (rnd.nextBoolean()) ", ${value()}" else ""})"
                3 -> "LEAD(${value()}, ${if (rnd.nextBoolean()) "${rnd.nextInt(-2, 4)}" else value()}${if (rnd.nextBoolean()) ", ${value()}" else ""})"
                4 -> "RANK()"
                5 -> "DENSE_RANK()"
                6 -> if (rnd.nextBoolean()) "COUNT(*)" else "COUNT(${value()})"
                7 -> "SUM(${value()})"
                8 -> "MIN(${value()})"
                else -> "MAX(${value()})"
            }
            return "$call OVER ($by${if (by.isNotEmpty() && order.isNotEmpty()) " " else ""}${if (order.isEmpty()) "" else "ORDER BY " + order.joinToString(", ")})"
        }
        repeat(3000) {
            val sources = if (it % 2 == 0) queries else tables
            val with = sources.with()
            val two = rnd.nextBoolean()
            val names = if (two) listOf("x", "y") else listOf("x")
            val g = Gen(rnd) { "${names.random(rnd)}.$it" }
            val from = "${sources.next()} AS x" + if (two) " ${if (rnd.nextBoolean()) "LEFT " else ""}JOIN ${sources.next()} AS y ON x.${listOf("a", "d", "id").random(rnd)} = y.${listOf("a", "d", "id").random(rnd)}" else ""
            val where = if (rnd.nextInt(3) != 0) "" else " WHERE ${g.bool(1)}"
            val limit = if (rnd.nextInt(3) == 0) " LIMIT ${rnd.nextInt(1, 7)} OFFSET ${rnd.nextInt(0, 3)}" else ""
            fun column() = "${names.random(rnd)}.${listOf("a", "b", "c", "d").random(rnd)}"
            val ids = names.map { "$it.id" }
            fun plain() = window({ g.int(1) }, { if (rnd.nextInt(3) == 0) g.bool(1) else column() }, ids)
            when (rnd.nextInt(6)) {
                0, 1 -> {
                    val keys = List(rnd.nextInt(1, 3)) { column() }.distinct()
                    fun result() = listOf("COUNT(*)", "SUM(x.a)", "MAX(x.d)", "COUNT(x.a)").random(rnd)
                    val all = List(rnd.nextInt(1, 4)) { window(::result, { if (rnd.nextBoolean()) keys.random(rnd) else result() }, keys) }
                    val having = if (rnd.nextInt(3) == 0) " HAVING COUNT(*) > 1" else ""
                    both("${with}SELECT ${(keys + all).joinToString(", ")} FROM $from$where GROUP BY ${keys.joinToString(", ")}$having ORDER BY ${keys.indices.joinToString(", ") { "${it + 1}${desc()}" }}$limit")
                }
                2 -> both("${with}SELECT DISTINCT ${plain()} AS n FROM $from$where ORDER BY n$limit")
                3 -> both("${with}SELECT ${ids.joinToString(", ")} FROM $from$where ORDER BY ${plain()}${desc()}, ${ids.joinToString(", ")}$limit")
                4 -> both("${with}SELECT i, n FROM (SELECT ${ids[0]} AS i, ${plain()} AS n FROM $from$where) AS q WHERE n ${g.cmp()} ${rnd.nextInt(0, 5)} ORDER BY i, n$limit")
                else -> both("${with}SELECT ${(ids + List(rnd.nextInt(1, 4)) { plain() }).joinToString(", ")}, ${plain()} + x.id FROM $from$where ORDER BY ${ids.joinToString(", ") { it + desc() }}$limit")
            }
        }
        assertTrue(comparedRows > 8_000, "compared only $comparedRows rows")
        assertTrue(comparedErrors < 30, "$comparedErrors statements failed on both sides")
        assertEquals(0, ours.openSnapshots())
    }

    @Test
    fun randomWindowFunctionsMatchSqlite1() = randomWindows(1)

    @Test
    fun randomWindowFunctionsMatchSqlite2() = randomWindows(2)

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
            "SELECT COUNT(*) FROM t JOIN k",
            "SELECT COUNT(*) FROM t LEFT JOIN k",
            "SELECT COUNT(*) FROM t CROSS JOIN k ON t.b = k.v",
            "SELECT COUNT(*) FROM t, k ON t.b = k.v",
            "SELECT COUNT(*) FROM t CROSS JOIN t",
            "INSERT INTO t (a, b) VALUES (1, 'x'), (2, 'y'); SELECT (SELECT a FROM t)",
            "SELECT (SELECT SUM(t.a) FROM k) FROM t",
            "SELECT a AS n FROM t WHERE EXISTS (SELECT 1 FROM k WHERE n = 1)",
            "SELECT (SELECT k.v AS b FROM k WHERE b = 'x') FROM t",
            "SELECT COUNT(*) FROM t JOIN k ON k.v = u.b JOIN t AS u ON u.id = t.id",
            "SELECT * FROM (SELECT a FROM t)",
            "SELECT a FROM (SELECT 1 AS a, 2 AS a) AS x",
            "WITH c AS (SELECT v FROM d), d AS (SELECT 1 AS v) SELECT v FROM c",
            "WITH k AS (SELECT * FROM t), t AS (SELECT 1 AS v) SELECT 1",
            "SELECT (WITH c AS (SELECT k.v FROM k WHERE k.v = t.b) SELECT COUNT(*) FROM c) FROM t",
            "WITH c AS (SELECT nosuch FROM t) SELECT 1",
            "WITH c (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 3) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 3 UNION ALL SELECT n + 5 FROM c WHERE n < 3) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT DISTINCT n + 1 FROM c WHERE n < 3) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT t.id FROM t LEFT JOIN c ON c.n = t.id WHERE t.id > 99) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM c WHERE n < 3 ORDER BY 1) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT 1 UNION ALL SELECT 'x' FROM c WHERE n = 1) SELECT n FROM c",
            "WITH RECURSIVE c (n) AS (SELECT NULL UNION ALL SELECT 1 FROM c WHERE n IS NULL) SELECT n FROM c",
            "WITH c AS MATERIALIZED (SELECT 1 AS v) SELECT v FROM c",
            "SELECT 1 UNION SELECT 'a'",
            "SELECT 1 AS v, 2 AS v UNION SELECT 1, 2 ORDER BY v",
            "SELECT a FROM t UNION SELECT id AS z FROM t ORDER BY z",
            "SELECT a + 1 FROM t UNION SELECT 9 ORDER BY a + 1",
            "SELECT t.a FROM t UNION SELECT 9 ORDER BY t.a",
            "SELECT a AS x FROM t UNION SELECT 9 ORDER BY a",
            "SELECT RANK() OVER (ORDER BY 1) FROM t",
            "SELECT RANK() OVER (PARTITION BY 1) FROM t",
            "SELECT ROW_NUMBER(*) OVER () FROM t",
            "SELECT LAG(a, 1, 'x') OVER () FROM t",
            "SELECT SUM(a) OVER (ORDER BY id ROWS 1 PRECEDING) FROM t",
            "SELECT SUM(a) OVER w FROM t WINDOW w AS (ORDER BY id)",
            "SELECT SUM(a) FILTER (WHERE a > 1) FROM t",
            "SELECT FIRST_VALUE(a) OVER (ORDER BY id) FROM t",
            "SELECT a, COUNT(*) OVER () FROM t GROUP BY b",
        )) {
            // Only the last statement is the difference; the ones before it prepare the data on both sides.
            val statements = sql.split("; ")
            for (before in statements.dropLast(1)) assertEquals(null, runOurs(before).error ?: runLite(before).error, before)
            assertEquals(null, runLite(statements.last()).error, "SQLite rejects: $sql")
            assertTrue(runOurs(statements.last()).error != null, "expected an error for: $sql")
        }
    }
}
