package diary.lib.db.exec

import diary.lib.db.SqlExecutionException
import diary.lib.db.SqlValue
import diary.lib.db.codePointCount
import diary.lib.db.offsetOfCodePoint
import diary.lib.db.plan.ArithOp
import diary.lib.db.plan.BAggregate
import diary.lib.db.plan.BAnd
import diary.lib.db.plan.BArith
import diary.lib.db.plan.BBetween
import diary.lib.db.plan.BCapture
import diary.lib.db.plan.BColumn
import diary.lib.db.plan.BCompare
import diary.lib.db.plan.BConcat
import diary.lib.db.plan.BConst
import diary.lib.db.plan.BExpr
import diary.lib.db.plan.BFunc
import diary.lib.db.plan.BIn
import diary.lib.db.plan.BIs
import diary.lib.db.plan.BIsNull
import diary.lib.db.plan.BLike
import diary.lib.db.plan.BNeg
import diary.lib.db.plan.BNot
import diary.lib.db.plan.BOr
import diary.lib.db.plan.BParam
import diary.lib.db.plan.BSlot
import diary.lib.db.plan.BSubquery
import diary.lib.db.plan.BWindow
import diary.lib.db.plan.BoundSelect
import diary.lib.db.plan.CompareOp
import diary.lib.db.plan.Fn
import diary.lib.db.plan.QueryPlan
import diary.lib.db.plan.SubqueryKind
import diary.lib.db.plan.QueryResult
import diary.lib.db.storage.Row

/**
 * Evaluates bound expressions with SQL's three-valued logic: a comparison with NULL is NULL, and
 * AND / OR follow the truth tables (FALSE AND NULL is FALSE, TRUE OR NULL is TRUE). Results
 * match SQLite where the types allow it; see PLAN.md 2.3 for where they differ.
 */
class Eval(
    private val params: List<SqlValue>,
    /** The values of [BSubquery.captures] while a subquery runs. */
    private val captures: List<SqlValue> = emptyList(),
    private val subqueries: Subqueries? = null,
    /** In the SELECT of a query of WITH RECURSIVE that reads itself: the row it runs for. */
    val previous: Row? = null,
) {
    /** This one, for a run of a SELECT that reads [row] as its [previous]. */
    fun withPrevious(row: Row) = Eval(params, captures, subqueries, row)

    /** Runs subqueries, and keeps the results of those that are the same for the whole statement. */
    class Subqueries(val run: (QueryPlan, Eval) -> Sequence<Row>) {
        val once = HashMap<BoundSelect, Any>()
    }

    /** What `IN (SELECT …)` looks in. */
    private class Members(rows: Iterator<Row>) {
        val values = HashSet<SqlValue>()
        init { while (rows.hasNext()) values += rows.next()[0] }
    }

    /**
     * The rows of a query in FROM, for one run of the query around it (with [again], they are read more
     * than once in it). They are computed when first needed, and kept unless they are read only once.
     */
    fun rowsOf(r: QueryResult, again: Boolean): () -> Sequence<Row> {
        val runner = subqueries ?: throw IllegalStateException("a subquery where none is allowed")
        fun run() = runner.run(r.query.plan, Eval(params, r.captures.map { eval(it, null) }, runner))
        if (r.captures.isNotEmpty()) {
            if (!again) return ::run
            val rows by lazy(LazyThreadSafetyMode.NONE) { run().toList() }
            return { rows.asSequence() }
        }
        // The same for the whole statement, in which a query with captures or a previous row runs many times.
        if (!again && captures.isEmpty() && previous == null) return ::run
        return {
            @Suppress("UNCHECKED_CAST")
            (runner.once[r.query] as List<Row>? ?: run().toList().also { runner.once[r.query] = it }).asSequence()
        }
    }

    private fun subquery(e: BSubquery, row: Row?): SqlValue {
        val runner = subqueries ?: throw IllegalStateException("a subquery where none is allowed")
        fun rows() = runner.run(e.query.plan, Eval(params, e.captures.map { eval(it, row) }, runner)).iterator()
        fun <T : Any> result(compute: () -> T): T {
            if (e.captures.isNotEmpty()) return compute()
            @Suppress("UNCHECKED_CAST")
            return runner.once[e.query] as T? ?: compute().also { runner.once[e.query] = it }
        }
        return when (e.kind) {
            SubqueryKind.VALUE -> result {
                val r = rows()
                if (!r.hasNext()) SqlValue.Null
                else r.next()[0].also { if (r.hasNext()) throw SqlExecutionException("a subquery used as a value returned more than one row") }
            }
            SubqueryKind.EXISTS -> result { SqlValue.of(rows().hasNext()) }
            SubqueryKind.IN -> {
                val v = eval(e.operand!!, row)
                val all = result { Members(rows()) }.values
                when {
                    all.isEmpty() -> SqlValue.of(e.negated)
                    v.isNull -> SqlValue.Null
                    v in all -> SqlValue.of(!e.negated)
                    SqlValue.Null in all -> SqlValue.Null
                    else -> SqlValue.of(e.negated)
                }
            }
        }
    }

    fun eval(e: BExpr, row: Row?): SqlValue = when (e) {
        is BConst -> e.value
        is BColumn -> row!![e.index]
        is BParam -> params[e.index - 1]
        is BSlot -> row!![e.index]
        is BCapture -> captures[e.index]
        is BSubquery -> subquery(e, row)
        is BAggregate -> throw IllegalStateException("an aggregate outside a group")
        is BWindow -> throw IllegalStateException("a window function outside its place")
        is BNot -> when (val v = eval(e.operand, row)) {
            SqlValue.Null -> SqlValue.Null
            else -> SqlValue.of(!(v as SqlValue.Bool).value)
        }
        is BNeg -> when (val v = eval(e.operand, row)) {
            SqlValue.Null -> SqlValue.Null
            else -> {
                val x = (v as SqlValue.Int).value
                if (x == Long.MIN_VALUE) overflow()
                SqlValue.Int(-x)
            }
        }
        is BAnd -> {
            val l = eval(e.left, row)
            if (l == SqlValue.FALSE) SqlValue.FALSE
            else {
                val r = eval(e.right, row)
                when {
                    r == SqlValue.FALSE -> SqlValue.FALSE
                    l.isNull || r.isNull -> SqlValue.Null
                    else -> SqlValue.TRUE
                }
            }
        }
        is BOr -> {
            val l = eval(e.left, row)
            if (l == SqlValue.TRUE) SqlValue.TRUE
            else {
                val r = eval(e.right, row)
                when {
                    r == SqlValue.TRUE -> SqlValue.TRUE
                    l.isNull || r.isNull -> SqlValue.Null
                    else -> SqlValue.FALSE
                }
            }
        }
        is BCompare -> {
            val l = eval(e.left, row)
            val r = eval(e.right, row)
            if (l.isNull || r.isNull) SqlValue.Null else SqlValue.of(test(e.op, l.compareTo(r)))
        }
        is BIs -> {
            val l = eval(e.left, row)
            val r = eval(e.right, row)
            val same = if (l.isNull || r.isNull) l.isNull && r.isNull else l.compareTo(r) == 0
            SqlValue.of(same != e.negated)
        }
        is BIsNull -> SqlValue.of(eval(e.operand, row).isNull != e.negated)
        is BBetween -> {
            val x = eval(e.operand, row)
            val lo = eval(e.low, row)
            val hi = eval(e.high, row)
            val ge = if (x.isNull || lo.isNull) null else x >= lo
            val le = if (x.isNull || hi.isNull) null else x <= hi
            val r = when {
                ge == false || le == false -> SqlValue.FALSE
                ge == null || le == null -> SqlValue.Null
                else -> SqlValue.TRUE
            }
            if (e.negated && !r.isNull) SqlValue.of(r == SqlValue.FALSE) else r
        }
        is BIn -> {
            val x = eval(e.operand, row)
            // Nothing is in an empty list, not even NULL. Otherwise a NULL on either side leaves "not found" unknown.
            var found = false
            var unknown = x.isNull && e.items.isNotEmpty()
            if (!x.isNull) for (item in e.items) {
                val v = eval(item, row)
                if (v.isNull) unknown = true
                else if (v == x) { found = true; break }
            }
            if (!found && unknown) SqlValue.Null else SqlValue.of(found != e.negated)
        }
        is BLike -> {
            val x = eval(e.operand, row)
            val p = eval(e.pattern, row)
            val esc = e.escape?.let { eval(it, row) }
            if (x.isNull || p.isNull || esc?.isNull == true) SqlValue.Null
            else {
                val escChar = (esc as SqlValue.Text?)?.value?.let { s ->
                    if (codePointCount(s) != 1) throw SqlExecutionException("ESCAPE expression must be a single character")
                    codePointAt(s, 0)
                }
                SqlValue.of(Like.matches((p as SqlValue.Text).value, (x as SqlValue.Text).value, escChar) != e.negated)
            }
        }
        is BArith -> {
            val l = eval(e.left, row)
            val r = eval(e.right, row)
            if (l.isNull || r.isNull) SqlValue.Null else arith(e.op, (l as SqlValue.Int).value, (r as SqlValue.Int).value)
        }
        is BConcat -> {
            val l = eval(e.left, row)
            val r = eval(e.right, row)
            if (l.isNull || r.isNull) SqlValue.Null else SqlValue.Text((l as SqlValue.Text).value + (r as SqlValue.Text).value)
        }
        is BFunc -> function(e, row)
    }

    /** True only for TRUE (WHERE and CHECK treat NULL as "not true"; CHECK then passes it). */
    fun isTrue(e: BExpr, row: Row?): Boolean = eval(e, row) == SqlValue.TRUE

    private fun test(op: CompareOp, c: Int) = when (op) {
        CompareOp.EQ -> c == 0
        CompareOp.NE -> c != 0
        CompareOp.LT -> c < 0
        CompareOp.LE -> c <= 0
        CompareOp.GT -> c > 0
        CompareOp.GE -> c >= 0
    }

    private fun overflow(): Nothing = throw SqlExecutionException("integer overflow")

    /** [a] + [b], or an error when it does not fit. */
    fun add(a: Long, b: Long): Long = (arith(ArithOp.ADD, a, b) as SqlValue.Int).value

    private fun arith(op: ArithOp, a: Long, b: Long): SqlValue = when (op) {
        ArithOp.ADD -> {
            val r = a + b
            if (((a xor r) and (b xor r)) < 0) overflow()
            SqlValue.Int(r)
        }
        ArithOp.SUB -> {
            val r = a - b
            if (((a xor b) and (a xor r)) < 0) overflow()
            SqlValue.Int(r)
        }
        ArithOp.MUL -> {
            val r = a * b
            if (a != 0L && (r / a != b || (a == -1L && b == Long.MIN_VALUE))) overflow()
            SqlValue.Int(r)
        }
        // Division by zero is NULL, as in SQLite.
        ArithOp.DIV -> when {
            b == 0L -> SqlValue.Null
            a == Long.MIN_VALUE && b == -1L -> overflow()
            else -> SqlValue.Int(a / b)
        }
        ArithOp.MOD -> if (b == 0L) SqlValue.Null else SqlValue.Int(a % b)
    }

    private fun function(e: BFunc, row: Row?): SqlValue {
        when (e.fn) {
            Fn.COALESCE -> {
                for (a in e.args) {
                    val v = eval(a, row)
                    if (!v.isNull) return v
                }
                return SqlValue.Null
            }
            Fn.LENGTH -> return when (val v = eval(e.args[0], row)) {
                SqlValue.Null -> SqlValue.Null
                is SqlValue.Text -> SqlValue.Int(codePointCount(v.value).toLong())
                is SqlValue.Blob -> SqlValue.Int(v.size.toLong())
                else -> error("LENGTH of ${v.type}")
            }
            // ASCII only, like SQLite without ICU.
            Fn.LOWER, Fn.UPPER -> return when (val v = eval(e.args[0], row)) {
                SqlValue.Null -> SqlValue.Null
                else -> {
                    val s = (v as SqlValue.Text).value
                    val lower = e.fn == Fn.LOWER
                    SqlValue.Text(buildString(s.length) {
                        for (c in s) append(if (lower && c in 'A'..'Z') c + 32 else if (!lower && c in 'a'..'z') c - 32 else c)
                    })
                }
            }
            Fn.SUBSTR -> {
                val args = e.args.map { eval(it, row) }
                if (args.any { it.isNull }) return SqlValue.Null
                val start = (args[1] as SqlValue.Int).value
                val count = (args.getOrNull(2) as SqlValue.Int?)?.value
                return when (val s = args[0]) {
                    is SqlValue.Text -> {
                        val (from, n) = substrRange(codePointCount(s.value).toLong(), start, count)
                        val a = offsetOfCodePoint(s.value, from)
                        val b = offsetOfCodePoint(s.value, from + n)
                        SqlValue.Text(s.value.substring(a, b))
                    }
                    is SqlValue.Blob -> {
                        val (from, n) = substrRange(s.size.toLong(), start, count)
                        s.slice(from.toInt(), (from + n).toInt())
                    }
                    else -> error("SUBSTR of ${s.type}")
                }
            }
        }
    }

    companion object {
        /**
         * SQLite's substr() arithmetic: 1-based start, a negative start counts from the end, start 0
         * shortens the count by one, and a negative count takes characters before the start.
         * Returns (0-based offset, length), clamped to [len].
         */
        fun substrRange(len: Long, startArg: Long, countArg: Long?): Pair<Long, Long> {
            var p1 = startArg
            var p2 = countArg ?: Long.MAX_VALUE / 4
            var negP2 = false
            if (p2 < 0) {
                p2 = if (p2 == Long.MIN_VALUE) Long.MAX_VALUE / 4 else -p2
                negP2 = true
            }
            if (p1 < 0) {
                p1 += len
                if (p1 < 0) {
                    p2 += p1
                    if (p2 < 0) p2 = 0
                    p1 = 0
                }
            } else if (p1 > 0) {
                p1--
            } else if (p2 > 0) {
                p2--
            }
            if (negP2) {
                p1 -= p2
                if (p1 < 0) {
                    p2 += p1
                    p1 = 0
                }
            }
            if (p1 > len) p1 = len
            if (p2 > len - p1) p2 = len - p1
            return p1 to p2
        }

        fun codePointAt(s: String, i: Int): Int {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) {
                return ((c.code - 0xD800) shl 10) + (s[i + 1].code - 0xDC00) + 0x10000
            }
            return c.code
        }
    }
}

/**
 * LIKE with SQLite's meaning (PLAN.md 2.3): `%` matches any sequence, `_` one character, the
 * optional escape character makes the next character literal, and letters match regardless of case
 * only in the ASCII range.
 */
object Like {
    private const val ANY_SEQ = -1
    private const val ANY_ONE = -2

    private fun codePoints(s: String): IntArray {
        val out = IntArray(codePointCount(s))
        var i = 0
        var k = 0
        while (i < s.length) {
            val cp = Eval.codePointAt(s, i)
            out[k++] = cp
            i += if (cp >= 0x10000) 2 else 1
        }
        return out
    }

    private fun fold(c: Int) = if (c in 'A'.code..'Z'.code) c + 32 else c

    /** Returns null when the pattern ends with a lone escape character (it then matches nothing, as in SQLite). */
    private fun compile(pattern: String, escape: Int?): IntArray? {
        val cps = codePoints(pattern)
        val out = ArrayList<Int>(cps.size)
        var i = 0
        while (i < cps.size) {
            val c = cps[i]
            when {
                escape != null && c == escape -> {
                    if (i + 1 >= cps.size) return null
                    out += fold(cps[i + 1]); i += 2; continue
                }
                c == '%'.code -> if (out.lastOrNull() != ANY_SEQ) out += ANY_SEQ
                c == '_'.code -> out += ANY_ONE
                else -> out += fold(c)
            }
            i++
        }
        return out.toIntArray()
    }

    fun matches(pattern: String, text: String, escape: Int?): Boolean {
        val p = compile(pattern, escape) ?: return false
        val t = codePoints(text)
        // Classic wildcard matching with one backtrack point for the last `%` seen: O(len(p) * len(t)).
        var pi = 0
        var ti = 0
        var starP = -1
        var starT = 0
        while (ti < t.size) {
            if (pi < p.size && p[pi] != ANY_SEQ && (p[pi] == ANY_ONE || p[pi] == fold(t[ti]))) {
                pi++; ti++
            } else if (pi < p.size && p[pi] == ANY_SEQ) {
                starP = pi++
                starT = ti
            } else if (starP >= 0) {
                pi = starP + 1
                ti = ++starT
            } else {
                return false
            }
        }
        while (pi < p.size && p[pi] == ANY_SEQ) pi++
        return pi == p.size
    }
}
