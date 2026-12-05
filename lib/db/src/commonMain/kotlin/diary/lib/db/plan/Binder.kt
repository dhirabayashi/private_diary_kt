package diary.lib.db.plan

import diary.lib.db.SqlSemanticException
import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.catalog.Catalog
import diary.lib.db.catalog.Table
import diary.lib.db.catalog.norm
import diary.lib.db.sql.Between
import diary.lib.db.sql.Binary
import diary.lib.db.sql.BinaryOp
import diary.lib.db.sql.ColumnRef
import diary.lib.db.sql.Delete
import diary.lib.db.sql.Expr
import diary.lib.db.sql.FunctionCall
import diary.lib.db.sql.Insert
import diary.lib.db.sql.IsNull
import diary.lib.db.sql.Like
import diary.lib.db.sql.Literal
import diary.lib.db.sql.Param
import diary.lib.db.sql.Select
import diary.lib.db.sql.SelectItem
import diary.lib.db.sql.SqlFormatter
import diary.lib.db.sql.TableRef
import diary.lib.db.sql.Unary
import diary.lib.db.sql.UnaryOp
import diary.lib.db.sql.Update

/**
 * Semantic analysis (PLAN.md 2.3): resolves names against the catalog and checks types statically.
 * Placeholders take the type of what they are compared with or assigned to; one whose type cannot be
 * inferred (`? = ?`) is an error, as in PostgreSQL.
 */
class Binder(private val catalog: Catalog, parameterCount: Int, private val parameterNames: Map<String, Int> = emptyMap()) {
    private val paramTypes = arrayOfNulls<SqlType>(parameterCount + 1)

    /** The inferred type of each placeholder, indexed from 1 (index 0 is unused). */
    fun parameterTypes(): List<SqlType?> = paramTypes.toList()

    private class Scope(val table: Table, val alias: String?)

    private class Flags(val params: Boolean = true, val aggregate: Boolean = false, val columns: Boolean = true)

    private fun fail(msg: String): Nothing = throw SqlSemanticException(msg)

    fun table(ref: TableRef): Table = catalog.table(ref.name) ?: fail("no such table: ${ref.name}")

    private fun writableTable(ref: TableRef): Table {
        val t = table(ref)
        if (t.system) fail("table ${t.name} may not be modified")
        return t
    }

    // --- statements ---

    fun bindSelect(s: Select): BoundSelect {
        val table = s.from?.let { table(it) }
        val scope = table?.let { Scope(it, s.from.alias) }
        val outputs = outputs(s.items, scope, allowAggregate = true)
        val aggregate = outputs.any { containsCountStar(it.expr) }
        if (aggregate) {
            for (o in outputs) if (usesColumns(o.expr)) fail("a query with COUNT(*) can only return aggregates (GROUP BY is not supported yet)")
            if (s.orderBy.isNotEmpty()) fail("ORDER BY is not supported in a query with COUNT(*)")
        }
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        val order = s.orderBy.map { item ->
            val e = item.expr
            val byAlias = (e as? ColumnRef)?.takeIf { it.table == null }?.let { ref ->
                s.items.filterIsInstance<SelectItem.Expression>().firstOrNull { it.alias != null && norm(it.alias) == norm(ref.column) }
            }
            val bound = when {
                byAlias != null -> outputs[s.items.indexOf(byAlias).let { idx -> outputIndex(s.items, idx, scope) }].expr
                e is Literal && e.value is SqlValue.Int -> {
                    val k = (e.value as SqlValue.Int).value
                    if (k < 1 || k > outputs.size) fail("ORDER BY term out of range: $k (1..${outputs.size})")
                    outputs[(k - 1).toInt()].expr
                }
                else -> bind(e, scope, null, Flags())
            }
            SortKey(bound, item.descending)
        }
        val limit = s.limit?.let { integer(it, "LIMIT") }
        val offset = s.offset?.let { integer(it, "OFFSET") }
        return BoundSelect(table, filter, outputs, order, limit, offset, aggregate)
    }

    /** Position in the expanded output list of the select item at [itemIndex] (a `*` expands to all columns). */
    private fun outputIndex(items: List<SelectItem>, itemIndex: Int, scope: Scope?): Int {
        var n = 0
        for (i in 0 until itemIndex) n += if (items[i] is SelectItem.Star) scope?.table?.columns?.size ?: 0 else 1
        return n
    }

    private fun integer(e: Expr, what: String): BExpr {
        val b = bind(e, null, SqlType.INTEGER, Flags(columns = false))
        requireType(b, SqlType.INTEGER, what)
        return b
    }

    fun bindInsert(s: Insert): BoundInsert {
        val table = writableTable(s.table)
        val targets: List<Int> = s.columns?.map { name ->
            table.column(name)?.position ?: fail("table ${table.name} has no column named $name")
        } ?: table.columns.indices.toList()
        if (targets.toSet().size != targets.size) fail("a column is listed more than once")
        val rows = s.rows.map { values ->
            if (values.size != targets.size) fail("${values.size} values for ${targets.size} columns")
            val row = arrayOfNulls<BExpr>(table.columns.size)
            for ((k, colIndex) in targets.withIndex()) {
                val col = table.columns[colIndex]
                val b = bind(values[k], null, col.type, Flags(columns = false))
                requireType(b, col.type, "column ${col.name}")
                row[colIndex] = b
            }
            row.toList()
        }
        val scope = Scope(table, s.table.alias)
        return BoundInsert(table, rows.ifEmpty { listOf(List(table.columns.size) { null }) }, s.returning?.let { outputs(it, scope, false) })
    }

    fun bindUpdate(s: Update): BoundUpdate {
        val table = writableTable(s.table)
        val scope = Scope(table, s.table.alias)
        val assignments = LinkedHashMap<Int, BExpr>()
        for (a in s.assignments) {
            val col = table.column(a.column) ?: fail("no such column: ${a.column}")
            if (col.position in assignments) fail("column ${col.name} is assigned more than once")
            val b = bind(a.value, scope, col.type, Flags())
            requireType(b, col.type, "column ${col.name}")
            assignments[col.position] = b
        }
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        return BoundUpdate(table, assignments, filter, s.returning?.let { outputs(it, scope, false) })
    }

    fun bindDelete(s: Delete): BoundDelete {
        val table = writableTable(s.table)
        val scope = Scope(table, s.table.alias)
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        return BoundDelete(table, filter, s.returning?.let { outputs(it, scope, false) })
    }

    /** A CHECK constraint: a BOOLEAN expression over [table]'s columns, without placeholders. */
    fun bindCheck(e: Expr, table: Table): BExpr {
        val b = bind(e, Scope(table, null), SqlType.BOOLEAN, Flags(params = false))
        requireType(b, SqlType.BOOLEAN, "CHECK constraint")
        return b
    }

    /** A DEFAULT value: a constant expression of the column's type. */
    fun bindDefault(e: Expr, type: SqlType, column: String): BExpr {
        val b = bind(e, null, type, Flags(params = false, columns = false))
        requireType(b, type, "DEFAULT of column $column")
        return b
    }

    /** All placeholders must have a type by the end. */
    fun checkParameters() {
        for (i in 1 until paramTypes.size) {
            if (paramTypes[i] == null) fail("could not determine the type of parameter ${paramLabel(i)}")
        }
    }

    private fun paramLabel(i: Int): String = parameterNames.entries.firstOrNull { it.value == i }?.let { ":${it.key}" } ?: "?$i"

    private fun outputs(items: List<SelectItem>, scope: Scope?, allowAggregate: Boolean): List<OutputColumn> {
        val out = ArrayList<OutputColumn>()
        for (item in items) {
            when (item) {
                SelectItem.Star -> {
                    val t = scope?.table ?: fail("no tables specified")
                    for (c in t.columns) out += OutputColumn(c.name, BColumn(c.position, c.type, c.name))
                }
                is SelectItem.Expression -> {
                    val b = bind(item.expr, scope, null, Flags(aggregate = allowAggregate))
                    val name = item.alias ?: (item.expr as? ColumnRef)?.let { ref ->
                        scope?.table?.column(ref.column)?.name ?: ref.column
                    } ?: SqlFormatter.expr(item.expr)
                    out += OutputColumn(name, b)
                }
            }
        }
        return out
    }

    private fun condition(e: Expr, scope: Scope?, what: String): BExpr {
        val b = bind(e, scope, SqlType.BOOLEAN, Flags())
        requireType(b, SqlType.BOOLEAN, what)
        return b
    }

    private fun requireType(b: BExpr, t: SqlType, what: String) {
        val actual = b.type ?: return
        if (actual != t) fail("$what must be $t, not $actual")
    }

    private fun containsCountStar(b: BExpr): Boolean = when (b) {
        is BCountStar -> true
        else -> children(b).any { containsCountStar(it) }
    }

    private fun usesColumns(b: BExpr): Boolean = when (b) {
        is BColumn -> true
        else -> children(b).any { usesColumns(it) }
    }

    // --- expressions ---

    private fun isUntyped(e: Expr): Boolean = e is Param && paramTypes[e.index] == null

    private fun bind(e: Expr, scope: Scope?, expected: SqlType?, f: Flags): BExpr = when (e) {
        is Literal -> BConst(e.value)
        is Param -> {
            if (!f.params) fail("placeholders are not allowed here")
            val known = paramTypes[e.index]
            val label = paramLabel(e.index)
            when {
                known != null && expected != null && known != expected -> fail("parameter $label is used as both $known and $expected")
                known != null -> BParam(e.index, known, e.name)
                expected != null -> { paramTypes[e.index] = expected; BParam(e.index, expected, e.name) }
                else -> fail("could not determine the type of parameter $label")
            }
        }
        is ColumnRef -> {
            if (!f.columns || scope == null) {
                fail(if (scope == null && f.columns) "no such column: ${e.column}" else "column references are not allowed here: ${e.column}")
            }
            if (e.table != null && norm(e.table) != norm(scope.alias ?: scope.table.name)) fail("no such column: ${e.table}.${e.column}")
            val c = scope.table.column(e.column) ?: fail("no such column: ${e.column}")
            BColumn(c.position, c.type, c.name)
        }
        is Unary -> when (e.op) {
            UnaryOp.NOT -> BNot(typed(e.operand, scope, SqlType.BOOLEAN, f, "operand of NOT"))
            UnaryOp.NEG -> BNeg(typed(e.operand, scope, SqlType.INTEGER, f, "operand of -"))
            UnaryOp.PLUS -> typed(e.operand, scope, SqlType.INTEGER, f, "operand of +")
        }
        is Binary -> binary(e, scope, f)
        is IsNull -> {
            val b = if (e.operand is Param && paramTypes[e.operand.index] == null) fail("could not determine the type of parameter ${paramLabel(e.operand.index)}") else bind(e.operand, scope, null, f)
            BIsNull(b, e.negated)
        }
        is Between -> {
            val all = listOf(e.operand, e.low, e.high)
            val first = all.firstOrNull { !isUntyped(it) } ?: fail("could not determine the types in BETWEEN")
            val t = bind(first, scope, null, f).type
            val b = all.map { bind(it, scope, t, f) }
            val common = b.firstNotNullOfOrNull { it.type }
            for (x in b) if (x.type != null && x.type != common) fail("BETWEEN operands must have the same type, not ${b.mapNotNull { it.type }.distinct().joinToString(" and ")}")
            BBetween(b[0], b[1], b[2], e.negated)
        }
        is Like -> BLike(
            typed(e.operand, scope, SqlType.TEXT, f, "left operand of LIKE"),
            typed(e.pattern, scope, SqlType.TEXT, f, "pattern of LIKE"),
            e.escape?.let { typed(it, scope, SqlType.TEXT, f, "ESCAPE of LIKE") },
            e.negated,
        )
        is FunctionCall -> function(e, scope, expected, f)
    }

    private fun typed(e: Expr, scope: Scope?, t: SqlType, f: Flags, what: String): BExpr {
        val b = bind(e, scope, t, f)
        requireType(b, t, what)
        return b
    }

    /** Binds two operands that must have the same type, inferring a placeholder's type from the other side. */
    private fun pair(a: Expr, b: Expr, scope: Scope?, f: Flags, what: String): Pair<BExpr, BExpr> {
        val ba = if (isUntyped(a)) null else bind(a, scope, null, f)
        val bb = if (isUntyped(b)) null else bind(b, scope, ba?.type, f)
        val ra = ba ?: bind(a, scope, bb?.type, f)
        val rb = bb ?: bind(b, scope, ra.type, f)
        if (ra.type != null && rb.type != null && ra.type != rb.type) fail("cannot compare ${ra.type} with ${rb.type} in $what")
        return ra to rb
    }

    private fun binary(e: Binary, scope: Scope?, f: Flags): BExpr {
        val opText = e.op.sql
        return when (e.op) {
            BinaryOp.AND -> BAnd(typed(e.left, scope, SqlType.BOOLEAN, f, "operand of AND"), typed(e.right, scope, SqlType.BOOLEAN, f, "operand of AND"))
            BinaryOp.OR -> BOr(typed(e.left, scope, SqlType.BOOLEAN, f, "operand of OR"), typed(e.right, scope, SqlType.BOOLEAN, f, "operand of OR"))
            BinaryOp.EQ, BinaryOp.NE, BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE -> {
                val (l, r) = pair(e.left, e.right, scope, f, "'$opText'")
                val op = when (e.op) {
                    BinaryOp.EQ -> CompareOp.EQ
                    BinaryOp.NE -> CompareOp.NE
                    BinaryOp.LT -> CompareOp.LT
                    BinaryOp.LE -> CompareOp.LE
                    BinaryOp.GT -> CompareOp.GT
                    else -> CompareOp.GE
                }
                BCompare(op, l, r)
            }
            BinaryOp.IS, BinaryOp.IS_NOT -> {
                val (l, r) = pair(e.left, e.right, scope, f, "'$opText'")
                BIs(l, r, e.op == BinaryOp.IS_NOT)
            }
            BinaryOp.ADD, BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD -> {
                val op = ArithOp.entries.first { it.sql == opText }
                BArith(op, typed(e.left, scope, SqlType.INTEGER, f, "operand of $opText"), typed(e.right, scope, SqlType.INTEGER, f, "operand of $opText"))
            }
            BinaryOp.CONCAT -> BConcat(typed(e.left, scope, SqlType.TEXT, f, "operand of ||"), typed(e.right, scope, SqlType.TEXT, f, "operand of ||"))
        }
    }

    private fun function(e: FunctionCall, scope: Scope?, expected: SqlType?, f: Flags): BExpr {
        val name = e.name.lowercase()
        fun arity(range: IntRange) {
            if (e.args.size !in range) {
                val want = if (range.first == range.last) "${range.first}" else if (range.last == Int.MAX_VALUE) "at least ${range.first}" else "${range.first} or ${range.last}"
                fail("wrong number of arguments to function ${name.uppercase()}(): expected $want, got ${e.args.size}")
            }
        }
        if (e.star && name != "count") fail("${name.uppercase()}(*) is not a function")
        return when (name) {
            "count" -> {
                if (!e.star) fail("COUNT(expression) is not supported yet; use COUNT(*)")
                if (!f.aggregate) fail("COUNT(*) is not allowed here")
                BCountStar()
            }
            "coalesce" -> {
                arity(2..Int.MAX_VALUE)
                val first = e.args.firstOrNull { !isUntyped(it) }
                val t = first?.let { bind(it, scope, expected, f).type } ?: expected
                val args = e.args.map { bind(it, scope, t, f) }
                val common = args.firstNotNullOfOrNull { it.type }
                for (a in args) if (a.type != null && a.type != common) fail("arguments of COALESCE must have the same type")
                BFunc(Fn.COALESCE, args, common)
            }
            "length" -> {
                arity(1..1)
                if (isUntyped(e.args[0])) fail("could not determine the type of the argument of LENGTH")
                val a = bind(e.args[0], scope, null, f)
                if (a.type != null && a.type != SqlType.TEXT && a.type != SqlType.BLOB) fail("LENGTH() takes TEXT or BLOB, not ${a.type}")
                BFunc(Fn.LENGTH, listOf(a), SqlType.INTEGER)
            }
            "lower", "upper" -> {
                arity(1..1)
                val a = typed(e.args[0], scope, SqlType.TEXT, f, "argument of ${name.uppercase()}")
                BFunc(if (name == "lower") Fn.LOWER else Fn.UPPER, listOf(a), SqlType.TEXT)
            }
            "substr", "substring" -> {
                arity(2..3)
                if (isUntyped(e.args[0])) fail("could not determine the type of the first argument of SUBSTR")
                val s = bind(e.args[0], scope, null, f)
                if (s.type != null && s.type != SqlType.TEXT && s.type != SqlType.BLOB) fail("SUBSTR() takes TEXT or BLOB, not ${s.type}")
                val rest = e.args.drop(1).mapIndexed { i, a -> typed(a, scope, SqlType.INTEGER, f, "argument ${i + 2} of SUBSTR") }
                BFunc(Fn.SUBSTR, listOf(s) + rest, s.type)
            }
            "min", "max", "sum", "avg", "total", "group_concat" -> fail("${name.uppercase()}() is not supported yet")
            else -> fail("no such function: ${e.name}")
        }
    }

    companion object {
        fun children(b: BExpr): List<BExpr> = when (b) {
            is BConst, is BColumn, is BParam, is BCountStar -> emptyList()
            is BNot -> listOf(b.operand)
            is BNeg -> listOf(b.operand)
            is BAnd -> listOf(b.left, b.right)
            is BOr -> listOf(b.left, b.right)
            is BCompare -> listOf(b.left, b.right)
            is BIs -> listOf(b.left, b.right)
            is BIsNull -> listOf(b.operand)
            is BBetween -> listOf(b.operand, b.low, b.high)
            is BLike -> listOfNotNull(b.operand, b.pattern, b.escape)
            is BArith -> listOf(b.left, b.right)
            is BConcat -> listOf(b.left, b.right)
            is BFunc -> b.args
        }
    }
}
