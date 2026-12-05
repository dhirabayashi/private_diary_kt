package diary.server

import diary.lib.db.Database
import diary.lib.db.open
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class SqlShellTest {
    private val dir = createTempDirectory("shell")
    private val db = dir.resolve("diary.db").toString()

    @AfterTest
    fun cleanup() = dir.deleteRecursively()

    private class Result(val code: Int, val out: String, val err: String)

    private fun shell(input: String, vararg args: String): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = SqlShell(ByteArrayInputStream(input.encodeToByteArray()), out, err, interactive = false)
            .run(args.toList(), mapOf("DIARY_DB_PATH" to db))
        return Result(code, out.toByteArray().decodeToString(), err.toByteArray().decodeToString())
    }

    @Test
    fun runsStatementsFromStandardInput() {
        val r = shell(
            """
            CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT);
            INSERT INTO t (name) VALUES ('日本語'), (NULL); SELECT * FROM t
            ORDER BY id;
            .tables
            .schema t
            """.trimIndent(),
        )
        assertEquals(0, r.code, r.err)
        assertEquals(
            """
            id | name
            ---+-------
            1  | 日本語
            2  | NULL
            name
            ----
            t
            CREATE TABLE t (id INTEGER PRIMARY KEY, name TEXT);

            """.trimIndent(),
            r.out,
        )
        // The data was committed to the file.
        assertTrue(shell("SELECT COUNT(*) FROM t;").out.contains("2"))
    }

    @Test
    fun errorsAreReportedAndTheExitCodeIsSet() {
        val r = shell("SELECT * FROM nope;\nSELECT 1;\n")
        assertEquals(1, r.code)
        assertTrue(r.err.contains("no such table: nope"), r.err)
        assertTrue(r.out.contains("1"))
    }

    @Test
    fun refusesToOpenWhileTheServerHoldsTheDatabase() {
        Database.open(db).use {
            val r = shell("SELECT 1;")
            assertEquals(1, r.code)
            assertTrue(r.err.contains("サーバー"), r.err)
        }
    }

    @Test
    fun takesTheDatabasePathFromTheCommandLine() {
        val other = dir.resolve("other.db").toString()
        assertEquals(0, shell("CREATE TABLE x (v INTEGER);", "--db", other).code)
        Database.open(other).use { d -> d.withConnection { assertEquals(1, it.queryList("SELECT * FROM db_schema").size) } }
    }
}
