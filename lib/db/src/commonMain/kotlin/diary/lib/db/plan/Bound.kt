package diary.lib.db.plan

import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.catalog.Table

/**
 * Expressions after semantic analysis: names are resolved to column positions and every node has a
 * static type. [type] is null only for expressions that are always NULL (the NULL literal).
 */
sealed class BExpr {
    abstract val type: SqlType?
}

class BConst(val value: SqlValue) : BExpr() {
    override val type: SqlType? get() = value.type
}

/** A column of the current row. */
class BColumn(val index: Int, override val type: SqlType, val name: String) : BExpr()

/** A placeholder; [index] is 1-based. Its type is inferred from where it is used. */
class BParam(val index: Int, override val type: SqlType, val name: String?) : BExpr()

class BNot(val operand: BExpr) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

class BNeg(val operand: BExpr) : BExpr() {
    override val type get() = SqlType.INTEGER
}

class BAnd(val left: BExpr, val right: BExpr) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

class BOr(val left: BExpr, val right: BExpr) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

enum class CompareOp(val sql: String) { EQ("="), NE("<>"), LT("<"), LE("<="), GT(">"), GE(">=") }

class BCompare(val op: CompareOp, val left: BExpr, val right: BExpr) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

/** `a IS b` / `a IS NOT b`: equality where NULL equals NULL; never NULL itself. */
class BIs(val left: BExpr, val right: BExpr, val negated: Boolean) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

class BIsNull(val operand: BExpr, val negated: Boolean) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

class BBetween(val operand: BExpr, val low: BExpr, val high: BExpr, val negated: Boolean) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

class BLike(val operand: BExpr, val pattern: BExpr, val escape: BExpr?, val negated: Boolean) : BExpr() {
    override val type get() = SqlType.BOOLEAN
}

enum class ArithOp(val sql: String) { ADD("+"), SUB("-"), MUL("*"), DIV("/"), MOD("%") }

class BArith(val op: ArithOp, val left: BExpr, val right: BExpr) : BExpr() {
    override val type get() = SqlType.INTEGER
}

class BConcat(val left: BExpr, val right: BExpr) : BExpr() {
    override val type get() = SqlType.TEXT
}

enum class Fn { COALESCE, LENGTH, LOWER, UPPER, SUBSTR }

class BFunc(val fn: Fn, val args: List<BExpr>, override val type: SqlType?) : BExpr()

/** COUNT(*): only in an aggregate query, where it reads the row count. */
class BCountStar : BExpr() {
    override val type get() = SqlType.INTEGER
}

class OutputColumn(val name: String, val expr: BExpr)

class SortKey(val expr: BExpr, val descending: Boolean)

/** Statements after semantic analysis. */
sealed class BoundStatement

class BoundSelect(
    val table: Table?,
    val filter: BExpr?,
    val outputs: List<OutputColumn>,
    val orderBy: List<SortKey>,
    val limit: BExpr?,
    val offset: BExpr?,
    /** True when the outputs use COUNT(*): the query yields exactly one row. */
    val aggregate: Boolean,
) : BoundStatement()

class BoundInsert(
    val table: Table,
    /** Per row and column: the value expression, or null to use the column's default. */
    val rows: List<List<BExpr?>>,
    val returning: List<OutputColumn>?,
) : BoundStatement()

class BoundUpdate(
    val table: Table,
    val assignments: Map<Int, BExpr>,
    val filter: BExpr?,
    val returning: List<OutputColumn>?,
) : BoundStatement()

class BoundDelete(
    val table: Table,
    val filter: BExpr?,
    val returning: List<OutputColumn>?,
) : BoundStatement()
