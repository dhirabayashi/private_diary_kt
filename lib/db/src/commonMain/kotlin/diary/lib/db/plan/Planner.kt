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

class QueryPlan(
    val access: Access?,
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
)

/**
 * Rule-based planner (PLAN.md 2.3): uses an index (or the rowid) for equality and range conditions,
 * skips the sort when the access order matches ORDER BY, and leaves LIMIT to stop the iteration early.
 * The whole WHERE clause is still checked on every row, so the access path only has to narrow the
 * rows down, never to be exact.
 */
object Planner {
    private class Condition(val column: Int, val op: CompareOp, val value: BExpr)

    fun planSelect(s: BoundSelect): QueryPlan {
        fun plan(access: Access?, sorted: Boolean, firstValueOnly: Boolean = false) = QueryPlan(
            access, s.filter, if (sorted || s.orderBy.isEmpty()) null else s.orderBy, s.limit, s.offset, s.outputs, s.group, firstValueOnly, s.distinct,
        )
        val table = s.table ?: return plan(null, sorted = false)
        if (s.group == null) {
            val (access, sorted) = chooseAccess(table, s.filter, s.orderBy, hasLimit = s.limit != null)
            return plan(access, sorted)
        }
        // ORDER BY is about the groups, so the rows need no order, except for a lone MIN or MAX.
        val extreme = s.group.aggregates.singleOrNull()?.takeIf { s.group.keys.isEmpty() && it.arg is BColumn && (it.fn == AggregateFn.MIN || it.fn == AggregateFn.MAX) }
        if (extreme != null) {
            val (access, sorted) = chooseAccess(table, s.filter, listOf(SortKey(extreme.arg!!, extreme.fn == AggregateFn.MAX)), hasLimit = true)
            if (sorted) return plan(access, sorted = false, firstValueOnly = true)
        }
        return plan(chooseAccess(table, s.filter, emptyList(), hasLimit = false).first, sorted = false)
    }

    /** The rows an UPDATE or DELETE touches. */
    fun planWrite(table: Table, filter: BExpr?): Access = chooseAccess(table, filter, emptyList(), hasLimit = false).first

    private fun conjuncts(e: BExpr?, out: MutableList<BExpr> = ArrayList()): List<BExpr> {
        when (e) {
            null -> Unit
            is BAnd -> { conjuncts(e.left, out); conjuncts(e.right, out) }
            else -> out += e
        }
        return out
    }

    /** True if [e] does not depend on the row (so it can be evaluated once to find a key). */
    private fun isRowIndependent(e: BExpr): Boolean = when (e) {
        is BColumn, is BSlot, is BAggregate -> false
        else -> Binder.children(e).all { isRowIndependent(it) }
    }

    private fun conditions(filter: BExpr?): List<Condition> {
        val out = ArrayList<Condition>()
        for (c in conjuncts(filter)) {
            when (c) {
                is BCompare -> {
                    val l = c.left
                    val r = c.right
                    if (c.op == CompareOp.NE) continue
                    if (l is BColumn && isRowIndependent(r)) out += Condition(l.index, c.op, r)
                    else if (r is BColumn && isRowIndependent(l)) out += Condition(r.index, flip(c.op), l)
                }
                is BBetween -> {
                    val x = c.operand
                    if (!c.negated && x is BColumn && isRowIndependent(c.low) && isRowIndependent(c.high)) {
                        out += Condition(x.index, CompareOp.GE, c.low)
                        out += Condition(x.index, CompareOp.LE, c.high)
                    }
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

    private fun chooseAccess(table: Table, filter: BExpr?, orderBy: List<SortKey>, hasLimit: Boolean): Pair<Access, Boolean> {
        val conds = conditions(filter)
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

/** EXPLAIN output: the physical plan as indented lines, outermost first. */
object Explainer {
    fun expr(e: BExpr): String = when (e) {
        is BConst -> SqlFormatter.literal(e.value)
        is BColumn -> SqlFormatter.quoteIdentifier(e.name)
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
        is BSlot -> expr(e.source)
    }

    private fun sub(e: BExpr): String = when (e) {
        is BConst, is BColumn, is BParam, is BFunc, is BAggregate -> expr(e)
        is BSlot -> sub(e.source)
        else -> "(${expr(e)})"
    }

    fun access(a: Access): String {
        val sb = StringBuilder()
        sb.append(if (a.isFullScan) "SCAN " else "SEARCH ").append(SqlFormatter.quoteIdentifier(a.table.name))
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

    fun select(p: QueryPlan): List<String> {
        val lines = ArrayList<String>()
        lines += "PROJECT " + p.outputs.joinToString(", ") { expr(it.expr) }
        if (p.limit != null || p.offset != null) {
            lines += "LIMIT " + (p.limit?.let { expr(it) } ?: "ALL") + (p.offset?.let { " OFFSET " + expr(it) } ?: "")
        }
        if (p.distinct) lines += "DISTINCT"
        p.sort?.let { keys -> lines += "SORT " + keys.joinToString(", ") { expr(it.expr) + if (it.descending) " DESC" else "" } }
        p.group?.let { g ->
            g.having?.let { lines += "HAVING " + expr(it) }
            val aggregates = g.aggregates.joinToString(", ") { expr(it) }
            lines += when {
                g.keys.isEmpty() -> "AGGREGATE $aggregates" + if (p.firstValueOnly) " (FIRST VALUE)" else ""
                else -> "GROUP BY " + g.keys.joinToString(", ") { expr(it) } + if (aggregates.isEmpty()) "" else " AGGREGATE $aggregates"
            }
        }
        p.filter?.let { lines += "FILTER " + expr(it) }
        lines += p.access?.let { access(it) } ?: "ONE ROW"
        return lines.mapIndexed { i, s -> "  ".repeat(i) + s }
    }

    fun write(head: String, access: Access, filter: BExpr?): List<String> {
        val lines = arrayListOf(head)
        filter?.let { lines += "FILTER " + expr(it) }
        lines += access(access)
        return lines.mapIndexed { i, s -> "  ".repeat(i) + s }
    }
}
