package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.lib.db.Connection
import diary.lib.db.Database
import diary.lib.db.DbException
import diary.lib.db.DbLockedException
import diary.lib.db.SqlValue
import diary.lib.db.open
import diary.lib.db.sql.Lexer
import java.io.InputStream
import java.io.OutputStream

/**
 * `diary sql`: an interactive SQL shell on the DB file, for administration and investigation
 * (PLAN.md 2.3). It opens the file directly and takes the same lock as the server, so it cannot run
 * while the server does; that is intended. HTTP never accepts SQL.
 *
 * Statements end with `;`. Lines starting with `.` are shell commands (`.help`).
 */
class SqlShell(
    private val input: InputStream,
    private val out: OutputStream,
    private val err: OutputStream,
    private val interactive: Boolean,
) {
    private var failed = false

    private fun print(s: String) {
        out.write(s.encodeToByteArray())
        out.flush()
    }

    private fun println(s: String = "") = print(s + "\n")

    private fun error(s: String) {
        err.write(("エラー: $s\n").encodeToByteArray())
        err.flush()
        failed = true
    }

    /** Returns the process exit code. */
    fun run(args: List<String>, env: Map<String, String>): Int {
        val reader = ConfigReader(ConfigSource(env, args))
        val dbPath = reader.string("DIARY_DB_PATH", cli = "db", default = DataDir.DB)
        try {
            reader.finish()
        } catch (e: ConfigException) {
            error(e.message ?: "invalid arguments")
            return 2
        }
        DataDir.prepare(dbPath)
        val db = try {
            Database.open(dbPath)
        } catch (_: DbLockedException) {
            error("DB を開けません: サーバー（または別の SQL シェル）が使用中です。サーバーを止めてから実行してください（$dbPath）")
            return 1
        } catch (e: DbException) {
            error("DB を開けません: ${e.message}")
            return 1
        }
        db.use { d ->
            d.withConnection { c -> loop(c) }
        }
        return if (failed && !interactive) 1 else 0
    }

    private fun loop(c: Connection) {
        if (interactive) println("SQL シェル。文の終わりは ';'、終了は .quit、使い方は .help")
        val lines = LineReader(input)
        val buf = StringBuilder()
        while (true) {
            if (interactive) print(if (buf.isEmpty()) "sql> " else "...> ")
            val line = lines.readLine() ?: break
            if (buf.isEmpty() && line.trimStart().startsWith(".")) {
                if (!command(c, line.trim())) break
                continue
            }
            if (buf.isEmpty() && line.isBlank()) continue
            buf.append(line).append('\n')
            if (Lexer.endsStatement(buf.toString())) {
                execute(c, buf.toString())
                buf.setLength(0)
            }
        }
        if (buf.isNotBlank()) execute(c, buf.toString())
        if (c.inTransaction) {
            error("終了時にトランザクションが開いていたので、ロールバックしました")
        }
    }

    private fun command(c: Connection, line: String): Boolean {
        val parts = line.split(' ', '\t').filter { it.isNotEmpty() }
        when (parts[0]) {
            ".quit", ".exit" -> return false
            ".help" -> println(
                """
                .tables          テーブルの一覧
                .schema [名前]   CREATE 文（名前を省くとすべて）
                .quit            終了
                SQL は ';' で終える。EXPLAIN SELECT … で実行計画、PRAGMA integrity_check で整合性の検査
                """.trimIndent(),
            )
            ".tables" -> execute(c, "SELECT name FROM db_schema WHERE type = 'table' ORDER BY name;")
            ".schema" -> {
                val rows = try {
                    if (parts.size > 1) c.queryList("SELECT sql FROM db_schema WHERE sql IS NOT NULL AND (name = ? OR tbl_name = ?) ORDER BY tree", parts[1], parts[1])
                    else c.queryList("SELECT sql FROM db_schema WHERE sql IS NOT NULL ORDER BY tree")
                } catch (e: DbException) {
                    error(e.message ?: e.toString()); return true
                }
                for (r in rows) println((r[0] as SqlValue.Text).value + ";")
            }
            else -> error("不明なコマンド: ${parts[0]}（.help で一覧）")
        }
        return true
    }

    private fun execute(c: Connection, sql: String) {
        val statements = try {
            c.prepareScript(sql)
        } catch (e: DbException) {
            error(e.message ?: e.toString()); return
        }
        for (ps in statements) {
            try {
                if (ps.returnsRows) {
                    val rs = ps.query()
                    printTable(rs.columns, rs.toList())
                } else {
                    val r = ps.execute()
                    if (interactive) println("OK（${r.rowsAffected} 行）")
                }
            } catch (e: DbException) {
                error(e.message ?: e.toString())
                return
            }
        }
    }

    private fun show(v: SqlValue): String = when (v) {
        SqlValue.Null -> "NULL"
        else -> v.toString()
    }

    /** Display width in a terminal: East Asian wide and fullwidth characters (and most emoji) take two columns. */
    private fun width(s: String): Int {
        var w = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            w += if (isWide(cp)) 2 else 1
        }
        return w
    }

    private fun isWide(cp: Int): Boolean =
        cp in 0x1100..0x115F || cp in 0x2E80..0x303E || cp in 0x3041..0x33FF || cp in 0x3400..0x4DBF ||
            cp in 0x4E00..0x9FFF || cp in 0xA000..0xA4CF || cp in 0xAC00..0xD7A3 || cp in 0xF900..0xFAFF ||
            cp in 0xFE30..0xFE4F || cp in 0xFF00..0xFF60 || cp in 0xFFE0..0xFFE6 || cp in 0x1F300..0x1F64F ||
            cp in 0x1F900..0x1F9FF || cp in 0x20000..0x3FFFD

    private fun printTable(columns: List<String>, rows: List<List<SqlValue>>) {
        val cells = rows.map { r -> r.map { show(it).replace("\n", "\\n") } }
        val widths = columns.indices.map { i -> maxOf(width(columns[i]), cells.maxOfOrNull { width(it[i]) } ?: 0) }
        fun line(values: List<String>) = values.mapIndexed { i, v -> v + " ".repeat(widths[i] - width(v)) }.joinToString(" | ").trimEnd()
        println(line(columns))
        println(widths.joinToString("-+-") { "-".repeat(it) })
        for (r in cells) println(line(r))
        if (interactive) println("（${rows.size} 行）")
    }

    /** Reads UTF-8 lines from a byte stream (`\n` or `\r\n`), without java.io readers or charsets. */
    private class LineReader(private val input: InputStream) {
        private val buf = ByteArray(8192)
        private var pos = 0
        private var end = 0

        fun readLine(): String? {
            val line = ByteArrayBuilder()
            while (true) {
                if (pos == end) {
                    end = input.read(buf)
                    pos = 0
                    if (end <= 0) {
                        end = 0
                        return if (line.size == 0) null else line.decode()
                    }
                }
                val b = buf[pos++]
                if (b == '\n'.code.toByte()) return line.decode()
                line.add(b)
            }
        }

        private class ByteArrayBuilder {
            private var data = ByteArray(128)
            var size = 0

            fun add(b: Byte) {
                if (size == data.size) data = data.copyOf(size * 2)
                data[size++] = b
            }

            fun decode(): String {
                val n = if (size > 0 && data[size - 1] == '\r'.code.toByte()) size - 1 else size
                return data.decodeToString(0, n)
            }
        }
    }
}
