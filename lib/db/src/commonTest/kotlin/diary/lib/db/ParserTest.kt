package diary.lib.db

import diary.lib.db.sql.CreateTable
import diary.lib.db.sql.Lexer
import diary.lib.db.sql.Parser
import diary.lib.db.sql.Select
import diary.lib.db.sql.SqlFormatter
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParserTest {
    private fun roundTripExpr(sql: String): String {
        val once = SqlFormatter.expr(Parser.parseExpression(sql))
        assertEquals(once, SqlFormatter.expr(Parser.parseExpression(once)), "not stable: $sql")
        return once
    }

    @Test
    fun precedenceFollowsSqlite() {
        assertEquals("1 + (2 * 3)", roundTripExpr("1 + 2 * 3"))
        assertEquals("(1 + 2) * 3", roundTripExpr("(1 + 2) * 3"))
        assertEquals("(a = 1) OR ((b = 2) AND (c = 3))", roundTripExpr("a = 1 OR b = 2 AND c = 3"))
        assertEquals("NOT (a = 1)", roundTripExpr("NOT a = 1"))
        assertEquals("(a < 1) = (b < 2)", roundTripExpr("a < 1 = b < 2"))
        assertEquals("('a' || 'b') || 'c'", roundTripExpr("'a' || 'b' || 'c'"))
        assertEquals("(-1) * ('x' || 'y')", roundTripExpr("-1 * ('x' || 'y')"))
        assertEquals("a BETWEEN 1 AND (2 + 3)", roundTripExpr("a BETWEEN 1 AND 2 + 3"))
        assertEquals("a NOT LIKE 'x%' ESCAPE '!'", roundTripExpr("a NOT LIKE 'x%' ESCAPE '!'"))
        assertEquals("a IS NOT NULL", roundTripExpr("a IS NOT NULL"))
        assertEquals("a IS NOT NULL", roundTripExpr("a NOTNULL"))
        assertEquals("a IS NOT b", roundTripExpr("a IS NOT b"))
        assertEquals("1 - (-1)", roundTripExpr("1 - -1"))
        assertEquals("\"select\" + \"a b\"", roundTripExpr("\"select\" + \"a b\""))
        assertEquals("'it''s'", roundTripExpr("'it''s'"))
        assertEquals("X'00FF'", roundTripExpr("x'00ff'"))
        assertEquals("COALESCE(a, 1)", roundTripExpr("coalesce(a, 1)"))
        assertEquals("(a + 1) NOT IN (1, b || 'x')", roundTripExpr("a + 1 not in (1, b || 'x')"))
        assertEquals("a IN ()", roundTripExpr("a IN ()"))
        assertEquals("COUNT(DISTINCT a) + COUNT(*)", roundTripExpr("count(distinct a) + count(*)"))
    }

    @Test
    fun createTableRoundTrips() {
        val sql = """
            CREATE TABLE IF NOT EXISTS images (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
                name TEXT NOT NULL DEFAULT '' CHECK (length(name) < 100),
                n INTEGER DEFAULT -1,
                flag BOOLEAN DEFAULT TRUE,
                UNIQUE (entry_id, name),
                CONSTRAINT c1 CHECK (n <> 0),
                FOREIGN KEY (n) REFERENCES other (x)
            )
        """
        val def = Parser.parse(sql).statement as CreateTable
        val text = SqlFormatter.createTable(def)
        assertEquals(
            "CREATE TABLE images (id INTEGER PRIMARY KEY AUTOINCREMENT, entry_id INTEGER NOT NULL REFERENCES entries (id) ON DELETE CASCADE, " +
                "name TEXT NOT NULL DEFAULT ('') CHECK (LENGTH(name) < 100), n INTEGER DEFAULT (-1), flag BOOLEAN DEFAULT (TRUE), " +
                "UNIQUE (entry_id, name), CHECK (n <> 0), FOREIGN KEY (n) REFERENCES other (x))",
            text,
        )
        assertEquals(text, SqlFormatter.createTable(Parser.parse(text).statement as CreateTable))
    }

    @Test
    fun parametersAreNumbered() {
        val p = Parser.parse("SELECT * FROM t WHERE a = ? AND b = ? LIMIT ?")
        assertEquals(3, p.parameterCount)
        val n = Parser.parse("SELECT * FROM t WHERE a = :x OR b = :y OR c = :x")
        assertEquals(2, n.parameterCount)
        assertEquals(mapOf("x" to 1, "y" to 2), n.parameterNames)
        assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT ? + :a") }
    }

    @Test
    fun syntaxErrorsCarryPositions() {
        val e = assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT a FROM t WHERE") }
        assertEquals(21, e.position)
        assertEquals(7, assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT 'abc") }.position)
        assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT a FROM t; SELECT b FROM t") }
        assertFailsWith<SqlSyntaxException> { Parser.parse("CREATE TABLE t (a VARCHAR)") }
        assertFailsWith<SqlSyntaxException> { Parser.parse("CREATE TABLE t (select INTEGER)") }
        assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT a FROM t RIGHT JOIN u ON t.a = u.a") }
        assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT 99999999999999999999") }
        assertFailsWith<SqlSyntaxException> { Parser.parse("SELECT /* open") }
    }

    @Test
    fun scriptsSplitOnSemicolons() {
        val stmts = Parser.parseScript("CREATE TABLE t (a INTEGER); ; INSERT INTO t VALUES (1);\n-- done\n")
        assertEquals(2, stmts.size)
        assertTrue(Parser.parseScript("  ").isEmpty())
    }

    @Test
    fun statementEndDetection() {
        assertTrue(Lexer.endsStatement("SELECT 1;"))
        assertTrue(Lexer.endsStatement("SELECT 1; -- comment"))
        assertFalse(Lexer.endsStatement("SELECT 1"))
        assertFalse(Lexer.endsStatement("SELECT ';"))
        assertFalse(Lexer.endsStatement("SELECT 1 /* ; */"))
        assertTrue(Lexer.endsStatement("SELECT 'a;b';"))
    }

    @Test
    fun selectParts() {
        val s = Parser.parse("SELECT a AS x, t.* FROM t AS u WHERE a > 1 ORDER BY x DESC, 2 LIMIT 5 OFFSET 10").statement as Select
        assertEquals(2, s.items.size)
        assertEquals("u", s.from!!.alias)
        assertEquals(2, s.orderBy.size)
        assertTrue(s.orderBy[0].descending)
    }

    /** Random token soup must give a syntax error or a statement, never another exception. */
    @Test
    fun randomInputNeverCrashes() {
        val words = listOf("SELECT", "FROM", "WHERE", "(", ")", ",", "a", "t", "1", "'x'", "?", ":n", "AND", "OR", "NOT", "=", "<", "+", "*",
            "||", "LIKE", "BETWEEN", "IS", "NULL", "ORDER", "BY", "LIMIT", "INSERT", "INTO", "VALUES", "CREATE", "TABLE", "INTEGER", ";", "-", "\"q\"", "X'0'")
        val rnd = Random(7)
        repeat(3000) {
            val sql = List(rnd.nextInt(1, 15)) { words[rnd.nextInt(words.size)] }.joinToString(" ")
            try {
                Parser.parse(sql)
            } catch (_: SqlSyntaxException) {
            }
        }
    }

    @Test
    fun queriesInFromFormatBack() {
        val sql = "SELECT x.a FROM (SELECT 1 AS a) AS x LEFT JOIN (SELECT id FROM t) AS y ON x.a = y.id"
        val with = "WITH a (x) AS (SELECT 1), b AS (WITH c AS (SELECT 2 AS y) SELECT y FROM c) SELECT x FROM a CROSS JOIN b"
        val combined = "WITH a AS (SELECT 1 UNION SELECT 2) SELECT DISTINCT x FROM a WHERE x > 0 UNION ALL SELECT 3 INTERSECT SELECT id FROM t GROUP BY id HAVING COUNT(*) > 1 " +
            "EXCEPT SELECT 4 ORDER BY 1 DESC LIMIT 5 OFFSET 6"
        val recursive = "WITH RECURSIVE a (x) AS (SELECT 1 UNION ALL SELECT x + 1 FROM a), b AS (SELECT 2) SELECT x FROM a"
        val windows = "SELECT LAG(a, 1) OVER (PARTITION BY b, c ORDER BY d DESC, a), COUNT(*) OVER () AS over, SUM(over) OVER (ORDER BY over), 1 + RANK() OVER (PARTITION BY a) FROM t"
        for (q in listOf(sql, with, combined, recursive, windows)) assertEquals(q, SqlFormatter.select(Parser.parse(q).statement as Select))
    }
}
