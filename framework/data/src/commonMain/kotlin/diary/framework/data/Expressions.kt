package diary.framework.data

import diary.lib.db.SqlValue
import diary.lib.db.sql.Between
import diary.lib.db.sql.Binary
import diary.lib.db.sql.BinaryOp
import diary.lib.db.sql.Expr
import diary.lib.db.sql.FunctionCall
import diary.lib.db.sql.IsNull
import diary.lib.db.sql.Like
import diary.lib.db.sql.Param
import diary.lib.db.sql.Unary
import diary.lib.db.sql.UnaryOp

/**
 * Collects the values of a statement being built. Every value becomes a placeholder (PLAN.md 2.5:
 * the DSL builds the syntax tree directly and never puts a value into SQL text).
 */
class Params internal constructor() {
    private val values = ArrayList<SqlValue>()

    internal fun add(v: SqlValue): Expr {
        values += v
        return Param(values.size, null)
    }

    internal fun list(): List<SqlValue> = values
}

/** A typed SQL expression. [T] is the Kotlin type of its value (nullable when it can be NULL). */
abstract class Expression<T> {
    abstract val type: ColumnType<T>

    internal abstract fun toAst(p: Params): Expr
}

/** A boolean expression for WHERE. */
typealias Condition = Expression<Boolean>

private class Node<T>(override val type: ColumnType<T>, private val build: (Params) -> Expr) : Expression<T>() {
    override fun toAst(p: Params): Expr = build(p)
}

private fun condition(build: (Params) -> Expr): Condition = Node(ColumnType.BOOLEAN, build)

/** A value, sent as a placeholder. */
fun <T> Expression<T>.valueOf(v: T): Expression<T> = Node(type) { p -> p.add(type.toSql(v)) }

private fun <T> Expression<T>.compare(op: BinaryOp, v: T): Condition {
    val value = valueOf(v)
    return condition { p -> Binary(op, toAst(p), value.toAst(p)) }
}

private fun <T> Expression<T>.compare(op: BinaryOp, other: Expression<T>): Condition =
    condition { p -> Binary(op, toAst(p), other.toAst(p)) }

infix fun <T> Expression<T>.eq(v: T): Condition = compare(BinaryOp.EQ, v)
infix fun <T> Expression<T>.eq(other: Expression<T>): Condition = compare(BinaryOp.EQ, other)
infix fun <T> Expression<T>.neq(v: T): Condition = compare(BinaryOp.NE, v)
infix fun <T> Expression<T>.less(v: T): Condition = compare(BinaryOp.LT, v)
infix fun <T> Expression<T>.lessEq(v: T): Condition = compare(BinaryOp.LE, v)
infix fun <T> Expression<T>.greater(v: T): Condition = compare(BinaryOp.GT, v)
infix fun <T> Expression<T>.greaterEq(v: T): Condition = compare(BinaryOp.GE, v)

fun <T> Expression<T>.between(low: T, high: T): Condition {
    val l = valueOf(low)
    val h = valueOf(high)
    return condition { p -> Between(toAst(p), l.toAst(p), h.toAst(p), negated = false) }
}

fun <T> Expression<T>.isNull(): Condition = condition { p -> IsNull(toAst(p), negated = false) }
fun <T> Expression<T>.isNotNull(): Condition = condition { p -> IsNull(toAst(p), negated = true) }

/**
 * `LIKE` with SQLite's meaning (PLAN.md 2.3): `%` and `_` in [pattern] are wildcards, and ASCII
 * letters match either case. [escape], if given, makes the next character literal.
 */
fun Expression<String>.like(pattern: String, escape: Char? = null): Condition {
    val pat = valueOf(pattern)
    val esc = escape?.let { valueOf(it.toString()) }
    return condition { p -> Like(toAst(p), pat.toAst(p), esc?.toAst(p), negated = false) }
}

/** Escapes `%`, `_` and [escape] so that [text] matches itself in [like] with that escape character. */
fun likeLiteral(text: String, escape: Char = '\\'): String = buildString {
    for (c in text) {
        if (c == '%' || c == '_' || c == escape) append(escape)
        append(c)
    }
}

infix fun Condition.and(other: Condition): Condition = condition { p -> Binary(BinaryOp.AND, toAst(p), other.toAst(p)) }
infix fun Condition.or(other: Condition): Condition = condition { p -> Binary(BinaryOp.OR, toAst(p), other.toAst(p)) }
fun not(c: Condition): Condition = condition { p -> Unary(UnaryOp.NOT, c.toAst(p)) }

/** All of [conditions] (null for none, which means every row). */
fun allOf(conditions: List<Condition>): Condition? = conditions.reduceOrNull { a, b -> a and b }

operator fun Expression<Long>.plus(n: Long): Expression<Long> {
    val v = valueOf(n)
    return Node(type) { p -> Binary(BinaryOp.ADD, toAst(p), v.toAst(p)) }
}

/** `COUNT(*)`. */
fun countAll(): Expression<Long> = Node(ColumnType.LONG) { FunctionCall("count", emptyList(), star = true) }

/** Sort order for [Query.orderBy]. */
class OrderBy internal constructor(val expression: Expression<*>, val descending: Boolean)

fun Expression<*>.asc() = OrderBy(this, false)
fun Expression<*>.desc() = OrderBy(this, true)
