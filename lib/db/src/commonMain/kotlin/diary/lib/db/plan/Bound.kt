package diary.lib.db.plan

import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.catalog.Table
import diary.lib.db.sql.SetOp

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

/**
 * A column of the current row. In a join the row is the columns of all tables, one table after the
 * other, and [table] is what the query calls the column's table (null with a single table).
 */
class BColumn(val index: Int, override val type: SqlType?, val name: String, val table: String? = null) : BExpr()

/** In a subquery: a value from the row of the query around it, by position in [BSubquery.captures]. */
class BCapture(val index: Int, override val type: SqlType?, val name: String, val table: String) : BExpr()

enum class SubqueryKind { VALUE, EXISTS, IN }

/**
 * A subquery. What it uses of the query around it are its [captures], expressions about that query's
 * row; a column from further out is captured level by level. As they are operands like any other,
 * grouping, joins and the choice of an index treat a subquery right without knowing about it.
 * Without captures, the result is the same for the whole statement.
 */
class BSubquery(
    val kind: SubqueryKind,
    /** The left side of IN. */
    val operand: BExpr?,
    val negated: Boolean,
    val query: BoundSelect,
    val captures: List<BExpr>,
    override val type: SqlType?,
) : BExpr()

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

class BIn(val operand: BExpr, val items: List<BExpr>, val negated: Boolean) : BExpr() {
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

enum class AggregateFn { COUNT, SUM, MIN, MAX }

/**
 * An aggregate over the rows of a group; [arg] is null for COUNT(*). The binder moves these into
 * [Grouping], so an expression that is evaluated has a [BSlot] in its place.
 */
class BAggregate(val fn: AggregateFn, val arg: BExpr?, val distinct: Boolean, override val type: SqlType?) : BExpr()

enum class WindowFn(val aggregate: AggregateFn? = null) {
    ROW_NUMBER, RANK, DENSE_RANK, LAG, LEAD,
    COUNT(AggregateFn.COUNT), SUM(AggregateFn.SUM), MIN(AggregateFn.MIN), MAX(AggregateFn.MAX),
}

/**
 * A window function: a value for each row that depends on the rows with the same [partitionBy].
 * [args] is empty for COUNT(*). The binder moves these into [BoundSelect.windows], so an expression
 * that is evaluated has a [BSlot] in its place.
 */
class BWindow(
    val fn: WindowFn,
    val args: List<BExpr>,
    val partitionBy: List<BExpr>,
    val orderBy: List<SortKey>,
    override val type: SqlType?,
) : BExpr()

/**
 * A computed value of the row: in a group's row a key of GROUP BY or, after those, an aggregate (see
 * [Grouping]), and behind the columns of any row a window function. [source] is what it stands for.
 */
class BSlot(val index: Int, override val type: SqlType?, val source: BExpr) : BExpr()

class OutputColumn(val name: String, val expr: BExpr)

class SortKey(val expr: BExpr, val descending: Boolean)

/**
 * Turns rows into groups: one per distinct value of [keys] (NULLs count as equal), or a single one
 * for all rows, even none, without keys. A group's row is its keys, then its [aggregates]; [having]
 * and the query's outputs and sort keys read that row.
 */
class Grouping(val keys: List<BExpr>, val aggregates: List<BAggregate>, val having: BExpr?)

/** Statements after semantic analysis. */
sealed class BoundStatement

class SourceColumn(val name: String, val type: SqlType?)

/** Where the rows of a table of FROM come from. */
sealed class Source {
    abstract val columns: List<SourceColumn>
}

class StoredTable(val table: Table) : Source() {
    override val columns = table.columns.map { SourceColumn(it.name, it.type) }
}

/**
 * The rows of a query in place of a table. [captures] are what it uses of the query around the one
 * whose FROM it is in (never the tables beside it), as in [BSubquery]. Without them the rows are the
 * same for the whole statement. A query of WITH ([cte] is its name) has none, and one instance for
 * all the places that read it; [depth] is how many queries deep it is, itself included.
 */
class QueryResult(val query: BoundSelect, val captures: List<BExpr>, val cte: String? = null, names: List<String>? = null, val depth: Int = 0) : Source() {
    override val columns = query.outputs.mapIndexed { i, o -> SourceColumn(names?.get(i) ?: o.name, o.expr.type) }

    /** In how many places of the statement it is read. */
    var readers = 0
}

class BoundTerm(val op: SetOp, val query: BoundSelect)

/**
 * [first] and [terms] combined from left to right. It is the only table of the query that stands for
 * the whole, which adds ORDER BY and LIMIT. All of them use the captures of that query.
 */
class Combined(val first: BoundSelect, val terms: List<BoundTerm>, override val columns: List<SourceColumn>) : Source()

/**
 * A query of WITH RECURSIVE that reads itself. Starting with the rows of [first], [next] runs for
 * every row of the result, reading it as its [PreviousRow], and adds its rows to the result. [op] is
 * UNION, which leaves out rows that are there already, or UNION ALL. Like [Combined] it is the only
 * table of the query that stands for the whole.
 */
class Recursive(val first: BoundSelect, val op: SetOp, val next: BoundSelect, override val columns: List<SourceColumn>) : Source()

/** Where a query of WITH RECURSIVE reads itself, by its [name]: the one row it is running for. */
class PreviousRow(val name: String, override val columns: List<SourceColumn>) : Source()

/** A table of FROM. Its columns start at [offset] in the row; [label] is its name in the query. */
class BoundTable(val source: Source, val label: String, val offset: Int, val leftJoin: Boolean, val on: BExpr?) {
    val end get() = offset + source.columns.size
}

class BoundSelect(
    /** In the order of FROM; empty for a query without it. */
    val tables: List<BoundTable>,
    val filter: BExpr?,
    val outputs: List<OutputColumn>,
    val orderBy: List<SortKey>,
    val limit: BExpr?,
    val offset: BExpr?,
    /** Null for a query without GROUP BY and aggregates. */
    val group: Grouping?,
    /** Removes equal output rows. ORDER BY then only uses outputs, so equal rows are equal in its order too. */
    val distinct: Boolean,
    /** Their values go behind the columns of the row (or of the group's row), for [outputs] and [orderBy]. */
    val windows: List<BWindow> = emptyList(),
) : BoundStatement() {
    val plan: QueryPlan by lazy { Planner.planSelect(this) }
}

class BoundInsert(
    val table: Table,
    /** Per row and column: the value expression, or null to use the column's default. */
    val rows: List<List<BExpr?>>,
    /** `INSERT … SELECT`, in place of [rows]: its outputs go to the columns [targets]. */
    val query: BoundSelect?,
    val targets: List<Int>,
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
