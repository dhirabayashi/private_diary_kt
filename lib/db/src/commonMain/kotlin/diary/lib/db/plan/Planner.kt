package diary.lib.db.plan

import diary.lib.db.catalog.Index
import diary.lib.db.catalog.Table
import diary.lib.db.sql.SqlFormatter
import diary.lib.db.sql.UnaryOp

/** One end of a range on a key column, in value order. */
class RangeBound(val expr: BExpr, val inclusive: Boolean)

/**
 * How rows are read: a contiguous range of one tree. [index] null means the table's own tree, keyed
 * by rowid. [eq] fixes the leading key columns; [lower]/[upper] bound the next one. With no
 * conditions it is a full scan. [reverse] walks the tree backwards.
 */
class Access(
    val table: Table,
    val index: Index?,
    val eq: List<BExpr>,
    val lower: RangeBound?,
    val upper: RangeBound?,
    val reverse: Boolean,
) {
    /** Column positions of the tree's key (an index's columns, then the rowid when the table has an alias for it). */
    val keyColumns: List<Int> = keyColumnsOf(table, index)

    /** Direction of each key column. */
    val descending: List<Boolean> = index?.descending ?: listOf(false)

    val isFullScan get() = eq.isEmpty() && lower == null && upper == null

    companion object {
        fun keyColumnsOf(table: Table, index: Index?): List<Int> = when {
            index != null -> index.columns + listOfNotNull(table.rowidColumn)
            else -> listOfNotNull(table.rowidColumn)
        }
    }
}

/**
 * One level of the nested loops: for each row so far, the rows of [access], whose conditions may use
 * the columns of the tables before it. A [leftJoin] looks for partners with [on] and, if there are
 * none, goes on with NULLs in their place; [filters] are checked after that. All of [on] and of
 * [filters] must be true. [access] is null for the result of a query, which is always read whole.
 */
class Step(val table: BoundTable, val access: Access?, val on: List<BExpr>, val filters: List<BExpr>) {
    val leftJoin get() = table.leftJoin
}

/** The rows an UPDATE or DELETE touches: those of [access] for which all of [filters] are true. */
class WritePlan(val access: Access, val filters: List<BExpr>)

class QueryPlan(
    /** Outermost first; empty for a query without FROM. */
    val steps: List<Step>,
    /** The WHERE clause of a query without FROM; otherwise it is in [steps]. */
    val filter: BExpr?,
    /** Null when the access order already satisfies ORDER BY. */
    val sort: List<SortKey>?,
    val limit: BExpr?,
    val offset: BExpr?,
    val outputs: List<OutputColumn>,
    val group: Grouping?,
    /** The only aggregate is a MIN or MAX and the rows come in its order: the first value that is not NULL is the result. */
    val firstValueOnly: Boolean,
    val distinct: Boolean,
    val windows: List<WindowPass>,
)

/** The window functions that share a window, and with it a sort of the rows; each with its position in [BoundSelect.windows]. */
class WindowPass(val partitionBy: List<BExpr>, val orderBy: List<SortKey>, val functions: List<IndexedValue<BWindow>>)

/**
 * Rule-based planner (PLAN.md 2.3): uses an index (or the rowid) for equality and range conditions,
 * skips the sort when the access order matches ORDER BY, and leaves LIMIT to stop the iteration early.
 * The whole WHERE clause is still checked on every row, so the access path only has to narrow the
 * rows down, never to be exact.
 *
 * Joins are nested loops in the order they are written. WHERE and the ON of inner joins are split at
 * their ANDs, and each part is checked as soon as its tables are there. For a LEFT JOIN that is after
 * the NULLs are filled in, and only its own ON chooses the access to its table. (A comparison in
 * WHERE would be safe too, as it also drops the NULLs; other conditions, like IS NULL, are not.)
 */
object Planner {
    /** `column op value`, with the column's position in its table. */
    private class Condition(val column: Int, val op: CompareOp, val value: BExpr)

    fun planSelect(s: BoundSelect): QueryPlan {
        fun plan(steps: List<Step>, sorted: Boolean, firstValueOnly: Boolean = false) = QueryPlan(
            steps, if (steps.isEmpty()) s.filter else null, if (sorted || s.orderBy.isEmpty()) null else s.orderBy,
            s.limit, s.offset, s.outputs, s.group, firstValueOnly, s.distinct, windowPasses(s.windows),
        )
        if (s.tables.isEmpty()) return plan(emptyList(), sorted = false)
        if (s.group == null) {
            // Window functions keep the order of the rows, but need all of them, whatever the LIMIT.
            val (steps, sorted) = steps(s, s.orderBy, hasLimit = s.limit != null && s.windows.isEmpty())
            return plan(steps, sorted)
        }
        // ORDER BY is about the groups, so the rows need no order, except for a lone MIN or MAX.
        val extreme = s.group.aggregates.singleOrNull()?.takeIf {
            s.tables.size == 1 && s.group.keys.isEmpty() && it.arg is BColumn && (it.fn == AggregateFn.MIN || it.fn == AggregateFn.MAX)
        }
        if (extreme != null) {
            val (steps, sorted) = steps(s, listOf(SortKey(extreme.arg!!, extreme.fn == AggregateFn.MAX)), hasLimit = true)
            if (sorted) return plan(steps, sorted = false, firstValueOnly = true)
        }
        return plan(steps(s, emptyList(), hasLimit = false).first, sorted = false)
    }

    private fun windowPasses(windows: List<BWindow>): List<WindowPass> {
        val shared = ArrayList<MutableList<IndexedValue<BWindow>>>()
        for (w in windows.withIndex()) (shared.firstOrNull { sameWindow(it[0].value, w.value) } ?: ArrayList<IndexedValue<BWindow>>().also { shared += it }) += w
        return shared.map { WindowPass(it[0].value.partitionBy, it[0].value.orderBy, it) }
    }

    private fun sameWindow(a: BWindow, b: BWindow): Boolean =
        a.partitionBy.size == b.partitionBy.size && a.orderBy.size == b.orderBy.size &&
            a.partitionBy.indices.all { Binder.same(a.partitionBy[it], b.partitionBy[it]) } &&
            a.orderBy.indices.all { a.orderBy[it].descending == b.orderBy[it].descending && Binder.same(a.orderBy[it].expr, b.orderBy[it].expr) }

    /** The nested loops of [s], and whether their rows come in the order of [orderBy]: they do if the first table's do. */
    private fun steps(s: BoundSelect, orderBy: List<SortKey>, hasLimit: Boolean): Pair<List<Step>, Boolean> {
        val parts = s.tables.filter { !it.leftJoin }.flatMap { conjuncts(it.on) } + conjuncts(s.filter)
        // The table that completes each part; one without columns is checked at the first.
        val byTable = parts.groupBy { part -> Binder.lastColumn(part).let { last -> s.tables.indexOfFirst { last < it.end } } }
        var sorted = false
        val steps = s.tables.mapIndexed { i, t ->
            val filters = subqueriesLast(byTable[i].orEmpty())
            val on = if (t.leftJoin) subqueriesLast(conjuncts(t.on)) else emptyList()
            val order = if (i == 0) orderBy else emptyList()
            val (access, inOrder) = when (val source = t.source) {
                is StoredTable -> chooseAccess(source.table, conditions(if (t.leftJoin) on else filters, t.offset, t.end), order, hasLimit && i == 0)
                is QueryResult, is Combined, is Recursive, is PreviousRow -> null to order.isEmpty()
            }
            if (i == 0) sorted = inOrder
            Step(t, access, on, filters)
        }
        return steps to sorted
    }

    fun planWrite(table: Table, filter: BExpr?): WritePlan {
        val filters = subqueriesLast(conjuncts(filter))
        return WritePlan(chooseAccess(table, conditions(filters, 0, table.columns.size), emptyList(), hasLimit = false).first, filters)
    }

    /** Subqueries are the most work: only for the rows that pass the rest. */
    private fun subqueriesLast(parts: List<BExpr>) = parts.sortedBy { Binder.containsSubquery(it) }

    private fun conjuncts(e: BExpr?, out: MutableList<BExpr> = ArrayList()): List<BExpr> {
        when (e) {
            null -> Unit
            is BAnd -> { conjuncts(e.left, out); conjuncts(e.right, out) }
            else -> out += e
        }
        return out
    }

    /** Conditions among [parts] on the table at [start] until [end] whose value is known from the tables before it. */
    private fun conditions(parts: List<BExpr>, start: Int, end: Int): List<Condition> {
        val out = ArrayList<Condition>()
        fun own(e: BExpr) = e is BColumn && e.index in start until end
        fun known(e: BExpr) = Binder.lastColumn(e) < start
        fun add(column: BExpr, op: CompareOp, value: BExpr) { out += Condition((column as BColumn).index - start, op, value) }
        for (c in parts) {
            when (c) {
                is BCompare -> when {
                    c.op == CompareOp.NE -> Unit
                    own(c.left) && known(c.right) -> add(c.left, c.op, c.right)
                    own(c.right) && known(c.left) -> add(c.right, flip(c.op), c.left)
                }
                is BBetween -> if (!c.negated && own(c.operand) && known(c.low) && known(c.high)) {
                    add(c.operand, CompareOp.GE, c.low)
                    add(c.operand, CompareOp.LE, c.high)
                }
                else -> Unit
            }
        }
        return out
    }

    private fun flip(op: CompareOp) = when (op) {
        CompareOp.LT -> CompareOp.GT
        CompareOp.LE -> CompareOp.GE
        CompareOp.GT -> CompareOp.LT
        CompareOp.GE -> CompareOp.LE
        else -> op
    }

    private class Candidate(val access: Access, val score: Int, val sorted: Boolean)

    private fun chooseAccess(table: Table, conds: List<Condition>, orderBy: List<SortKey>, hasLimit: Boolean): Pair<Access, Boolean> {
        val candidates = ArrayList<Candidate>()
        for (index in listOf<Index?>(null) + table.indexes) {
            val keyCols = Access.keyColumnsOf(table, index)
            if (keyCols.isEmpty()) {
                // A table without an INTEGER PRIMARY KEY: its tree is keyed by a hidden rowid.
                candidates += Candidate(Access(table, null, emptyList(), null, null, false), 0, orderBy.isEmpty())
                continue
            }
            val dirs = index?.descending ?: listOf(false)
            val eq = ArrayList<BExpr>()
            for (col in keyCols) {
                val c = conds.firstOrNull { it.column == col && it.op == CompareOp.EQ } ?: break
                eq += c.value
            }
            var lower: RangeBound? = null
            var upper: RangeBound? = null
            if (eq.size < keyCols.size) {
                val col = keyCols[eq.size]
                for (c in conds) {
                    if (c.column != col) continue
                    when (c.op) {
                        CompareOp.GT -> if (lower == null) lower = RangeBound(c.value, false)
                        CompareOp.GE -> if (lower == null) lower = RangeBound(c.value, true)
                        CompareOp.LT -> if (upper == null) upper = RangeBound(c.value, false)
                        CompareOp.LE -> if (upper == null) upper = RangeBound(c.value, true)
                        else -> Unit
                    }
                }
            }
            val uniqueHit = eq.size == keyCols.size || (index != null && index.unique && eq.size >= index.columns.size)
            val score = (if (uniqueHit) 1000 else 0) + eq.size * 4 + (if (lower != null) 1 else 0) + (if (upper != null) 1 else 0)
            val order = sortDirection(keyCols, dirs, eq.size, orderBy)
            val sorted = order != null
            candidates += Candidate(Access(table, index, eq, lower, upper, order == true), score, sorted)
        }
        val best = candidates.maxWith(
            compareBy<Candidate> { it.score }
                .thenBy { if (it.sorted && (hasLimit || it.score > 0 || it.access.index == null)) 1 else 0 }
                .thenBy { if (it.sorted) 1 else 0 }
                .thenBy { if (it.access.index == null) 1 else 0 },
        )
        // With no usable condition, an index is worth it only to avoid sorting before a LIMIT.
        if (best.score == 0 && best.access.index != null && !(best.sorted && orderBy.isNotEmpty() && hasLimit)) {
            val plain = candidates.first { it.access.index == null }
            return plain.access to plain.sorted
        }
        return best.access to best.sorted
    }

    /**
     * Whether walking the tree yields ORDER BY's order: null if not, false for forwards, true for
     * backwards. Sort keys on columns fixed by equality are skipped; the rest must follow the key
     * columns after the equality prefix, all in the tree's direction or all against it.
     */
    private fun sortDirection(keyCols: List<Int>, dirs: List<Boolean>, eqCount: Int, orderBy: List<SortKey>): Boolean? {
        if (orderBy.isEmpty()) return false
        val fixed = keyCols.take(eqCount).toSet()
        var k = eqCount
        var reverse: Boolean? = null
        for (key in orderBy) {
            val col = (key.expr as? BColumn)?.index ?: return null
            if (col in fixed) continue
            if (k >= keyCols.size || keyCols[k] != col) return null
            val treeDesc = dirs.getOrElse(k) { false }
            val r = key.descending != treeDesc
            if (reverse == null) reverse = r else if (reverse != r) return null
            k++
        }
        return reverse ?: false
    }
}

/**
 * EXPLAIN output: the physical plan as indented lines, outermost first. Expressions call subqueries
 * by number, and so does FROM; their plans follow.
 */
class Explainer private constructor() {
    companion object {
        fun explain(s: BoundStatement): List<String> = Explainer().run { statement(s) + subqueries() }
    }

    private class Part(val query: BoundSelect, val once: Boolean, val name: String)

    private val subqueries = ArrayList<Part>()

    private fun number(query: BoundSelect, captures: List<BExpr>, cte: String? = null): String {
        val known = subqueries.firstOrNull { it.query === query }
        if (known != null) return "(${known.name})"
        // Different WITH clauses can use a name again.
        val name = if (cte == null) "SUBQUERY ${subqueries.count { it.name.startsWith("SUBQUERY ") } + 1}" else {
            val plain = "CTE ${SqlFormatter.quoteIdentifier(cte)}"
            generateSequence(1) { it + 1 }.map { if (it == 1) plain else "$plain #$it" }.first { n -> subqueries.none { it.name == n } }
        }
        subqueries += Part(query, captures.isEmpty(), name)
        return "($name)"
    }

    private fun number(e: BSubquery) = number(e.query, e.captures)

    /** The plans of the subqueries met so far, and of those in them. */
    private fun subqueries(): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < subqueries.size) {
            val s = subqueries[i++]
            out += "${s.name} (${if (s.once) "ONCE" else "PER ROW"})"
            out += select(s.query.plan).map { "  $it" }
        }
        return out
    }

    private fun statement(s: BoundStatement): List<String> = when (s) {
        is BoundSelect -> select(s.plan)
        is BoundInsert -> {
            for (row in s.rows) for (e in row) if (e != null) expr(e)
            if (s.query != null) listOf("INSERT INTO ${s.table.name}") + select(s.query.plan).map { "  $it" }
            else listOf("INSERT INTO ${s.table.name} (${s.rows.size} row${if (s.rows.size == 1) "" else "s"})")
        }
        is BoundUpdate -> write("UPDATE ${s.table.name}", Planner.planWrite(s.table, s.filter)).also { for (e in s.assignments.values) expr(e) }
        is BoundDelete -> write("DELETE FROM ${s.table.name}", Planner.planWrite(s.table, s.filter))
    }

    private fun expr(e: BExpr): String = when (e) {
        is BConst -> SqlFormatter.literal(e.value)
        is BColumn -> (if (e.table != null) SqlFormatter.quoteIdentifier(e.table) + "." else "") + SqlFormatter.quoteIdentifier(e.name)
        is BParam -> if (e.name != null) ":${e.name}" else "?${e.index}"
        is BNot -> "NOT ${sub(e.operand)}"
        is BNeg -> "${UnaryOp.NEG.sql}${sub(e.operand)}"
        is BAnd -> "${sub(e.left)} AND ${sub(e.right)}"
        is BOr -> "${sub(e.left)} OR ${sub(e.right)}"
        is BCompare -> "${sub(e.left)} ${e.op.sql} ${sub(e.right)}"
        is BIs -> "${sub(e.left)} IS ${if (e.negated) "NOT " else ""}${sub(e.right)}"
        is BIsNull -> "${sub(e.operand)} IS ${if (e.negated) "NOT " else ""}NULL"
        is BBetween -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}BETWEEN ${sub(e.low)} AND ${sub(e.high)}"
        is BLike -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}LIKE ${sub(e.pattern)}" + (e.escape?.let { " ESCAPE ${sub(it)}" } ?: "")
        is BArith -> "${sub(e.left)} ${e.op.sql} ${sub(e.right)}"
        is BConcat -> "${sub(e.left)} || ${sub(e.right)}"
        is BFunc -> "${e.fn.name}(${e.args.joinToString(", ") { expr(it) }})"
        is BIn -> "${sub(e.operand)} ${if (e.negated) "NOT " else ""}IN (${e.items.joinToString(", ") { expr(it) }})"
        is BAggregate -> "${e.fn.name}(${if (e.distinct) "DISTINCT " else ""}${e.arg?.let { expr(it) } ?: "*"})"
        is BWindow -> "${call(e)} OVER ${window(e.partitionBy, e.orderBy)}"
        is BSlot -> expr(e.source)
        is BCapture -> SqlFormatter.quoteIdentifier(e.table) + "." + SqlFormatter.quoteIdentifier(e.name)
        is BSubquery -> when (e.kind) {
            SubqueryKind.VALUE -> number(e)
            SubqueryKind.EXISTS -> "EXISTS ${number(e)}"
            SubqueryKind.IN -> "${sub(e.operand!!)} ${if (e.negated) "NOT " else ""}IN ${number(e)}"
        }
    }

    private fun call(e: BWindow) = "${e.fn.name}(${if (e.fn == WindowFn.COUNT && e.args.isEmpty()) "*" else e.args.joinToString(", ") { expr(it) }})"

    private fun window(partitionBy: List<BExpr>, orderBy: List<SortKey>) =
        SqlFormatter.window(partitionBy.map { expr(it) }, orderBy.map { expr(it.expr) to it.descending })

    private fun sub(e: BExpr): String = when (e) {
        is BConst, is BColumn, is BParam, is BFunc, is BAggregate, is BWindow -> expr(e)
        is BSlot -> sub(e.source)
        is BCapture -> expr(e)
        is BSubquery -> if (e.kind == SubqueryKind.IN) "(${expr(e)})" else expr(e)
        else -> "(${expr(e)})"
    }

    private fun access(a: Access, label: String = a.table.name): String {
        val sb = StringBuilder()
        sb.append(if (a.isFullScan) "SCAN " else "SEARCH ").append(SqlFormatter.quoteIdentifier(a.table.name))
        if (label != a.table.name) sb.append(" AS ").append(SqlFormatter.quoteIdentifier(label))
        if (a.index != null) sb.append(" USING INDEX ").append(SqlFormatter.quoteIdentifier(a.index.name))
        else if (!a.isFullScan) sb.append(" USING ROWID")
        if (!a.isFullScan) {
            val names = a.keyColumns.map { a.table.columns[it].name }
            val parts = ArrayList<String>()
            for ((i, v) in a.eq.withIndex()) parts += "${SqlFormatter.quoteIdentifier(names[i])} = ${sub(v)}"
            val rangeCol = names.getOrNull(a.eq.size)?.let { SqlFormatter.quoteIdentifier(it) }
            a.lower?.let { parts += "$rangeCol ${if (it.inclusive) ">=" else ">"} ${sub(it.expr)}" }
            a.upper?.let { parts += "$rangeCol ${if (it.inclusive) "<=" else "<"} ${sub(it.expr)}" }
            sb.append(" (").append(parts.joinToString(" AND ")).append(')')
        }
        if (a.reverse) sb.append(" REVERSE")
        return sb.toString()
    }

    private fun read(s: Step): String = when (val source = s.table.source) {
        is StoredTable -> access(s.access!!, s.table.label)
        is QueryResult -> "SCAN ${number(source.query, source.captures, source.cte)}" +
            if (s.table.label == source.cte) "" else " AS ${SqlFormatter.quoteIdentifier(s.table.label)}"
        is Combined -> "COMBINE"
        is Recursive -> "RECURSIVE ${source.op.sql}"
        is PreviousRow -> "SCAN (PREVIOUS ROW)" + if (s.table.label == source.name) "" else " AS ${SqlFormatter.quoteIdentifier(s.table.label)}"
    }

    private fun select(p: QueryPlan): List<String> {
        val lines = ArrayList<String>()
        lines += "PROJECT " + p.outputs.joinToString(", ") { expr(it.expr) }
        if (p.limit != null || p.offset != null) {
            lines += "LIMIT " + (p.limit?.let { expr(it) } ?: "ALL") + (p.offset?.let { " OFFSET " + expr(it) } ?: "")
        }
        if (p.distinct) lines += "DISTINCT"
        p.sort?.let { keys -> lines += "SORT " + keys.joinToString(", ") { expr(it.expr) + if (it.descending) " DESC" else "" } }
        // The first to run is the lowest.
        for (w in p.windows.asReversed()) lines += "WINDOW ${window(w.partitionBy, w.orderBy)} " + w.functions.joinToString(", ") { call(it.value) }
        p.group?.let { g ->
            g.having?.let { lines += "HAVING " + expr(it) }
            val aggregates = g.aggregates.joinToString(", ") { expr(it) }
            lines += when {
                g.keys.isEmpty() -> "AGGREGATE $aggregates" + if (p.firstValueOnly) " (FIRST VALUE)" else ""
                else -> "GROUP BY " + g.keys.joinToString(", ") { expr(it) } + if (aggregates.isEmpty()) "" else " AGGREGATE $aggregates"
            }
        }
        val filters = p.steps.singleOrNull()?.filters ?: listOfNotNull(p.filter)
        if (filters.isNotEmpty()) lines += "FILTER " + all(filters)
        lines += when (p.steps.size) {
            0 -> "ONE ROW"
            1 -> read(p.steps[0])
            else -> "NESTED LOOP"
        }
        val out = lines.mapIndexed { i, s -> "  ".repeat(i) + s }
        val below = "  ".repeat(lines.size)
        (p.steps.singleOrNull()?.table?.source as? Combined)?.let { c ->
            return out + (select(c.first.plan) + c.terms.flatMap { listOf(it.op.sql) + select(it.query.plan) }).map { below + it }
        }
        (p.steps.singleOrNull()?.table?.source as? Recursive)?.let { r ->
            return out + (select(r.first.plan) + select(r.next.plan)).map { below + it }
        }
        return if (p.steps.size < 2) out else out + p.steps.map { below + step(it) }
    }

    /** A table of a join, on one line: the tables are side by side, outermost first. */
    private fun step(s: Step): String = (if (s.leftJoin) "LEFT " else "") + read(s) +
        (if (s.on.isEmpty()) "" else " ON " + all(s.on)) + (if (s.filters.isEmpty()) "" else " FILTER " + all(s.filters))

    private fun all(parts: List<BExpr>): String = parts.singleOrNull()?.let { expr(it) } ?: parts.joinToString(" AND ") { sub(it) }

    private fun write(head: String, p: WritePlan): List<String> {
        val lines = arrayListOf(head)
        if (p.filters.isNotEmpty()) lines += "FILTER " + all(p.filters)
        lines += access(p.access)
        return lines.mapIndexed { i, s -> "  ".repeat(i) + s }
    }
}
