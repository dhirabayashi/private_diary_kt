package diary.lib.db.sql

import diary.lib.db.SqlValue

/**
 * Turns syntax trees back into SQL. The catalog stores each table's definition as SQL text written
 * by this (so ALTER TABLE can rewrite it), and EXPLAIN prints expressions with it. Every expression
 * below the top is parenthesised, so the output parses back to the same tree.
 */
object SqlFormatter {
    fun quoteIdentifier(name: String): String {
        val plain = name.isNotEmpty() && Lexer.isIdentStart(name[0]) && name.all { Lexer.isIdentPart(it) } &&
            name.lowercase() !in Parser.RESERVED
        return if (plain) name else "\"" + name.replace("\"", "\"\"") + "\""
    }

    fun literal(v: SqlValue): String = when (v) {
        is SqlValue.Text -> "'" + v.value.replace("'", "''") + "'"
        else -> v.toString()
    }

    fun expr(e: Expr): String = when (e) {
        is Literal -> literal(e.value)
        is Param -> if (e.name != null) ":${e.name}" else "?${e.index}"
        is ColumnRef -> (if (e.table != null) quoteIdentifier(e.table) + "." else "") + quoteIdentifier(e.column)
        is Unary -> if (e.op == UnaryOp.NOT) "NOT ${sub(e.operand)}" else "${e.op.sql}${sub(e.operand)}"
        is Binary -> "${sub(e.left)} ${e.op.sql} ${sub(e.right)}"
        is IsNull -> "${sub(e.operand)} IS ${if (e.negated) "NOT " else ""}NULL"
        is Between -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}BETWEEN ${sub(e.low)} AND ${sub(e.high)}"
        is Like -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}LIKE ${sub(e.pattern)}" +
            (e.escape?.let { " ESCAPE ${sub(it)}" } ?: "")
        is InList -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}IN (${e.items.joinToString(", ") { expr(it) }})"
        is FunctionCall -> e.name.uppercase() + "(" + (if (e.distinct) "DISTINCT " else "") + (if (e.star) "*" else e.args.joinToString(", ") { expr(it) }) + ")"
    }

    private fun sub(e: Expr): String = when (e) {
        is Literal, is Param, is ColumnRef, is FunctionCall -> {
            // A negative number after a binary minus would read as "--"; parenthesise it.
            if (e is Literal && e.value is SqlValue.Int && e.value.value < 0) "(${expr(e)})" else expr(e)
        }
        else -> "(${expr(e)})"
    }

    fun createTable(t: CreateTable): String {
        val parts = ArrayList<String>()
        for (c in t.columns) parts += columnDef(c)
        for (c in t.constraints) parts += when (c) {
            is TableConstraint.PrimaryKey -> "PRIMARY KEY (${c.columns.joinToString(", ") { quoteIdentifier(it) }})"
            is TableConstraint.Unique -> "UNIQUE (${c.columns.joinToString(", ") { quoteIdentifier(it) }})"
            is TableConstraint.Check -> "CHECK (${expr(c.expr)})"
            is TableConstraint.ForeignKey ->
                "FOREIGN KEY (${c.columns.joinToString(", ") { quoteIdentifier(it) }}) ${references(c.references)}"
        }
        return "CREATE TABLE ${quoteIdentifier(t.name)} (" + parts.joinToString(", ") + ")"
    }

    fun columnDef(c: ColumnDef): String {
        val sb = StringBuilder(quoteIdentifier(c.name)).append(' ').append(c.type.name)
        val k = c.constraints
        if (k.primaryKey) {
            sb.append(" PRIMARY KEY")
            if (k.primaryKeyDescending) sb.append(" DESC")
            if (k.autoincrement) sb.append(" AUTOINCREMENT")
        }
        if (k.notNull) sb.append(" NOT NULL")
        if (k.unique) sb.append(" UNIQUE")
        k.default?.let { sb.append(" DEFAULT (").append(expr(it)).append(')') }
        for (ch in k.checks) sb.append(" CHECK (").append(expr(ch)).append(')')
        k.references?.let { sb.append(' ').append(references(it)) }
        return sb.toString()
    }

    private fun references(f: ForeignKeyClause): String {
        val sb = StringBuilder("REFERENCES ").append(quoteIdentifier(f.table))
        f.columns?.let { cols -> sb.append(" (").append(cols.joinToString(", ") { quoteIdentifier(it) }).append(')') }
        if (f.onDelete != OnDelete.NO_ACTION) sb.append(" ON DELETE ").append(f.onDelete.sql)
        return sb.toString()
    }

    fun createIndex(i: CreateIndex): String =
        "CREATE ${if (i.unique) "UNIQUE " else ""}INDEX ${quoteIdentifier(i.name)} ON ${quoteIdentifier(i.table)} (" +
            i.columns.joinToString(", ") { quoteIdentifier(it.name) + if (it.descending) " DESC" else "" } + ")"
}
