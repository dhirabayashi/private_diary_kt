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
import diary.lib.db.sql.InList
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
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        val order = s.orderBy.map { item ->
            val e = item.expr
            SortKey(byAlias(e, s.items, outputs, scope) ?: byPosition(e, outputs, "ORDER BY") ?: bind(e, scope, null, Flags(aggregate = true)), item.descending)
        }
        val keys = s.groupBy.map { e ->
            // Unlike in ORDER BY, a column of the table comes before an alias of the same name (as in SQLite).
            val isColumn = e is ColumnRef && scope?.table?.column(e.column) != null
            val b = (if (isColumn) null else byAlias(e, s.items, outputs, scope)) ?: byPosition(e, outputs, "GROUP BY") ?: bind(e, scope, null, Flags())
            if (containsAggregate(b)) fail("aggregates are not allowed in GROUP BY")
            b
        }
        val having = s.having?.let { condition(it, scope, "HAVING", Flags(aggregate = true)) }
        val limit = s.limit?.let { integer(it, "LIMIT") }
        val offset = s.offset?.let { integer(it, "OFFSET") }
        val aggregated = keys.isNotEmpty() || (outputs.map { it.expr } + listOfNotNull(having)).any { containsAggregate(it) }
        if (!aggregated && order.any { containsAggregate(it.expr) }) fail("an aggregate in ORDER BY needs GROUP BY or a selected aggregate")
        if (having != null && !aggregated) fail("HAVING needs GROUP BY or an aggregate")
        val query = if (!aggregated) BoundSelect(table, filter, outputs, order, limit, offset, null, s.distinct) else {
            val aggregates = ArrayList<BAggregate>()
            fun ofGroup(b: BExpr) = groupValue(b, keys, aggregates)
            val out = outputs.map { OutputColumn(it.name, ofGroup(it.expr)) }
            val sort = order.map { SortKey(ofGroup(it.expr), it.descending) }
            val cond = having?.let { ofGroup(it) }
            BoundSelect(table, filter, out, sort, limit, offset, Grouping(keys, aggregates, cond), s.distinct)
        }
        if (s.distinct) for (k in query.orderBy) {
            if (query.outputs.none { same(it.expr, k.expr) }) fail("with SELECT DISTINCT, ORDER BY can only use the selected expressions")
        }
        return query
    }

    /** The output that [e] names by its alias, or null. */
    private fun byAlias(e: Expr, items: List<SelectItem>, outputs: List<OutputColumn>, scope: Scope?): BExpr? {
        val name = (e as? ColumnRef)?.takeIf { it.table == null }?.column ?: return null
        val at = items.indexOfFirst { it is SelectItem.Expression && it.alias != null && norm(it.alias) == norm(name) }
        return if (at < 0) null else outputs[outputIndex(items, at, scope)].expr
    }

    /** The output that [e] names by its number, or null. */
    private fun byPosition(e: Expr, outputs: List<OutputColumn>, what: String): BExpr? {
        val k = ((e as? Literal)?.value as? SqlValue.Int)?.value ?: return null
        if (k < 1 || k > outputs.size) fail("$what term out of range: $k (1..${outputs.size})")
        return outputs[(k - 1).toInt()].expr
    }

    /** [b] as computed from a group's row: keys and aggregates become slots, and no column may be left. */
    private fun groupValue(b: BExpr, keys: List<BExpr>, aggregates: MutableList<BAggregate>): BExpr {
        val key = keys.indexOfFirst { same(it, b) }
        return when {
            key >= 0 -> BSlot(key, b.type, b)
            b is BAggregate -> {
                val known = aggregates.indexOfFirst { same(it, b) }
                if (known < 0) aggregates += b
                BSlot(keys.size + (if (known < 0) aggregates.size - 1 else known), b.type, b)
            }
            b is BColumn -> fail("column ${b.name} must be in GROUP BY or inside an aggregate")
            else -> mapChildren(b) { groupValue(it, keys, aggregates) }
        }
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

    private fun condition(e: Expr, scope: Scope?, what: String, f: Flags = Flags()): BExpr {
        val b = bind(e, scope, SqlType.BOOLEAN, f)
        requireType(b, SqlType.BOOLEAN, what)
        return b
    }

    private fun requireType(b: BExpr, t: SqlType, what: String) {
        val actual = b.type ?: return
        if (actual != t) fail("$what must be $t, not $actual")
    }

    private fun containsAggregate(b: BExpr): Boolean = b is BAggregate || children(b).any { containsAggregate(it) }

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
            val b = sameType(listOf(e.operand, e.low, e.high), scope, null, f, "BETWEEN operands")
            BBetween(b[0], b[1], b[2], e.negated)
        }
        is InList -> {
            val b = sameType(listOf(e.operand) + e.items, scope, null, f, "IN operands")
            BIn(b[0], b.drop(1), e.negated)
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

    /**
     * Binds expressions that must have the same type; NULL goes with any. Each is bound once (twice
     * would double the work at every level of nesting), with the type known so far, which a
     * placeholder inside it may need. Bare placeholders without a type wait for the others.
     */
    private fun sameType(es: List<Expr>, scope: Scope?, expected: SqlType?, f: Flags, what: String): List<BExpr> {
        val bound = arrayOfNulls<BExpr>(es.size)
        var type: SqlType? = null
        for ((i, e) in es.withIndex()) {
            if (isUntyped(e)) continue
            val b = bind(e, scope, type ?: expected, f)
            bound[i] = b
            if (type == null) type = b.type
        }
        val all = es.mapIndexed { i, e -> bound[i] ?: bind(e, scope, type ?: expected, f) }
        val types = all.mapNotNull { it.type }.distinct()
        if (types.size > 1) fail("$what must have the same type, not ${types.joinToString(" and ")}")
        return all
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
        val aggregate = AggregateFn.entries.firstOrNull { it.name.lowercase() == name }
        if (e.distinct && aggregate == null) fail("DISTINCT is only for aggregates, not ${name.uppercase()}()")
        if (aggregate != null) {
            if (!f.aggregate) fail("${name.uppercase()}() is not allowed here")
            if (e.star) return BAggregate(aggregate, null, false, SqlType.INTEGER)
            arity(1..1)
            // The argument is about the rows of the group: no aggregate inside an aggregate.
            val inner = Flags(f.params, aggregate = false, f.columns)
            val arg = when (aggregate) {
                AggregateFn.SUM -> typed(e.args[0], scope, SqlType.INTEGER, inner, "argument of SUM")
                AggregateFn.COUNT -> bind(e.args[0], scope, null, inner)
                AggregateFn.MIN, AggregateFn.MAX -> bind(e.args[0], scope, expected, inner)
            }
            val type = if (aggregate == AggregateFn.COUNT || aggregate == AggregateFn.SUM) SqlType.INTEGER else arg.type
            return BAggregate(aggregate, arg, e.distinct, type)
        }
        return when (name) {
            "coalesce" -> {
                arity(2..Int.MAX_VALUE)
                val args = sameType(e.args, scope, expected, f, "arguments of COALESCE")
                BFunc(Fn.COALESCE, args, args.firstNotNullOfOrNull { it.type })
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
            "avg", "total" -> fail("${name.uppercase()}() is not supported: there are no floating point numbers; use SUM(x) / COUNT(x)")
            "group_concat" -> fail("GROUP_CONCAT() is not supported yet")
            else -> fail("no such function: ${e.name}")
        }
    }

    companion object {
        fun children(b: BExpr): List<BExpr> = when (b) {
            is BConst, is BColumn, is BParam, is BSlot -> emptyList()
            is BAggregate -> listOfNotNull(b.arg)
            is BIn -> listOf(b.operand) + b.items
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

        /** [b] with [f] applied to its operands. */
        private fun mapChildren(b: BExpr, f: (BExpr) -> BExpr): BExpr = when (b) {
            is BConst, is BColumn, is BParam, is BSlot -> b
            is BAggregate -> BAggregate(b.fn, b.arg?.let(f), b.distinct, b.type)
            is BNot -> BNot(f(b.operand))
            is BNeg -> BNeg(f(b.operand))
            is BAnd -> BAnd(f(b.left), f(b.right))
            is BOr -> BOr(f(b.left), f(b.right))
            is BCompare -> BCompare(b.op, f(b.left), f(b.right))
            is BIs -> BIs(f(b.left), f(b.right), b.negated)
            is BIsNull -> BIsNull(f(b.operand), b.negated)
            is BBetween -> BBetween(f(b.operand), f(b.low), f(b.high), b.negated)
            is BIn -> BIn(f(b.operand), b.items.map(f), b.negated)
            is BLike -> BLike(f(b.operand), f(b.pattern), b.escape?.let(f), b.negated)
            is BArith -> BArith(b.op, f(b.left), f(b.right))
            is BConcat -> BConcat(f(b.left), f(b.right))
            is BFunc -> BFunc(b.fn, b.args.map(f), b.type)
        }

        /** Whether [a] and [b] are the same expression, node for node. */
        fun same(a: BExpr, b: BExpr): Boolean {
            val alike = when (a) {
                is BConst -> b is BConst && a.value == b.value
                is BColumn -> b is BColumn && a.index == b.index
                is BParam -> b is BParam && a.index == b.index
                is BSlot -> b is BSlot && a.index == b.index
                is BAggregate -> b is BAggregate && a.fn == b.fn && a.distinct == b.distinct
                is BNot -> b is BNot
                is BNeg -> b is BNeg
                is BAnd -> b is BAnd
                is BOr -> b is BOr
                is BCompare -> b is BCompare && a.op == b.op
                is BIs -> b is BIs && a.negated == b.negated
                is BIsNull -> b is BIsNull && a.negated == b.negated
                is BBetween -> b is BBetween && a.negated == b.negated
                is BIn -> b is BIn && a.negated == b.negated
                is BLike -> b is BLike && a.negated == b.negated
                is BArith -> b is BArith && a.op == b.op
                is BConcat -> b is BConcat
                is BFunc -> b is BFunc && a.fn == b.fn
            }
            if (!alike) return false
            val x = children(a)
            val y = children(b)
            return x.size == y.size && x.indices.all { same(x[it], y[it]) }
        }
    }
}
