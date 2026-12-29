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
        is Subquery -> "(${select(e.select)})"
        is Exists -> "EXISTS (${select(e.select)})"
        is InSelect -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}IN (${select(e.select)})"
        is FunctionCall -> e.name.uppercase() + "(" + (if (e.distinct) "DISTINCT " else "") + (if (e.star) "*" else e.args.joinToString(", ") { expr(it) }) + ")" +
            (e.over?.let { w -> " OVER " + window(w.partitionBy.map { expr(it) }, w.orderBy.map { expr(it.expr) to it.descending }) } ?: "")
    }

    /** The parentheses after OVER; [orderBy] says for each expression whether it is descending. */
    fun window(partitionBy: List<String>, orderBy: List<Pair<String, Boolean>>): String = "(" + listOfNotNull(
        if (partitionBy.isEmpty()) null else "PARTITION BY " + partitionBy.joinToString(", "),
        if (orderBy.isEmpty()) null else "ORDER BY " + orderBy.joinToString(", ") { (e, descending) -> if (descending) "$e DESC" else e },
    ).joinToString(" ") + ")"

    private fun sub(e: Expr): String = when (e) {
        is Literal, is Param, is ColumnRef, is FunctionCall, is Subquery, is Exists -> {
            // A negative number after a binary minus would read as "--"; parenthesise it.
            if (e is Literal && e.value is SqlValue.Int && e.value.value < 0) "(${expr(e)})" else expr(e)
        }
        else -> "(${expr(e)})"
    }

    fun select(s: Select): String {
        val sb = StringBuilder()
        if (s.with.isNotEmpty()) s.with.joinTo(sb, ", ", if (s.with[0].recursive) "WITH RECURSIVE " else "WITH ", " ") { w ->
            quoteIdentifier(w.name) + (w.columns?.joinToString(", ", " (", ")") { quoteIdentifier(it) } ?: "") + " AS (${select(w.select)})"
        }
        core(s, sb)
        for (t in s.terms) core(t.select, sb.append(" ${t.op.sql} "))
        if (s.orderBy.isNotEmpty()) s.orderBy.joinTo(sb, ", ", " ORDER BY ") { expr(it.expr) + if (it.descending) " DESC" else "" }
        s.limit?.let { sb.append(" LIMIT ").append(expr(it)) }
        s.offset?.let { sb.append(" OFFSET ").append(expr(it)) }
        return sb.toString()
    }

    private fun core(s: Select, sb: StringBuilder) {
        sb.append("SELECT ")
        if (s.distinct) sb.append("DISTINCT ")
        s.items.joinTo(sb, ", ") { item ->
            when (item) {
                SelectItem.Star -> "*"
                is SelectItem.TableStar -> quoteIdentifier(item.table) + ".*"
                is SelectItem.Expression -> expr(item.expr) + (item.alias?.let { " AS " + quoteIdentifier(it) } ?: "")
            }
        }
        fun table(t: FromItem) = when (t) {
            is TableRef -> quoteIdentifier(t.name)
            is DerivedTable -> "(${select(t.select)})"
        } + (t.alias?.let { " AS " + quoteIdentifier(it) } ?: "")
        s.from?.let { sb.append(" FROM ").append(table(it)) }
        for (j in s.joins) {
            sb.append(if (j.kind == JoinKind.INNER) " JOIN " else " ${j.kind.name} JOIN ").append(table(j.table))
            j.on?.let { sb.append(" ON ").append(expr(it)) }
        }
        s.where?.let { sb.append(" WHERE ").append(expr(it)) }
        if (s.groupBy.isNotEmpty()) s.groupBy.joinTo(sb, ", ", " GROUP BY ") { expr(it) }
        s.having?.let { sb.append(" HAVING ").append(expr(it)) }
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
