package diary.lib.db.sql

import diary.lib.db.SqlType
import diary.lib.db.SqlValue

/**
 * The SQL syntax tree (PLAN.md 2.3). The SQL parser and framework/data's DSL both build it, so
 * everything after semantic analysis is shared. Identifiers keep their spelling; lookups ignore ASCII case.
 */
sealed class Statement

sealed class Expr {
    /** Offset in the SQL text, for error messages (-1 when built by code). */
    abstract val pos: Int
}

data class Literal(val value: SqlValue, override val pos: Int = -1) : Expr()

/** A placeholder. [index] is 1-based; `:name` placeholders with the same name share one index. */
data class Param(val index: Int, val name: String?, override val pos: Int = -1) : Expr()

data class ColumnRef(val table: String?, val column: String, override val pos: Int = -1) : Expr()

enum class UnaryOp(val sql: String) { NEG("-"), PLUS("+"), NOT("NOT") }

data class Unary(val op: UnaryOp, val operand: Expr, override val pos: Int = -1) : Expr()

enum class BinaryOp(val sql: String) {
    OR("OR"), AND("AND"),
    EQ("="), NE("<>"), LT("<"), LE("<="), GT(">"), GE(">="),
    IS("IS"), IS_NOT("IS NOT"),
    ADD("+"), SUB("-"), MUL("*"), DIV("/"), MOD("%"),
    CONCAT("||"),
}

data class Binary(val op: BinaryOp, val left: Expr, val right: Expr, override val pos: Int = -1) : Expr()

data class IsNull(val operand: Expr, val negated: Boolean, override val pos: Int = -1) : Expr()

data class Between(val operand: Expr, val low: Expr, val high: Expr, val negated: Boolean, override val pos: Int = -1) : Expr()

data class Like(val operand: Expr, val pattern: Expr, val escape: Expr?, val negated: Boolean, override val pos: Int = -1) : Expr()

/** `operand IN (item, …)`; the list may be empty, as in SQLite. */
data class InList(val operand: Expr, val items: List<Expr>, val negated: Boolean, override val pos: Int = -1) : Expr()

/** A function call. `COUNT(*)` has [star] set and no arguments; [distinct] is `COUNT(DISTINCT x)`. */
data class FunctionCall(
    val name: String,
    val args: List<Expr>,
    val star: Boolean = false,
    override val pos: Int = -1,
    val distinct: Boolean = false,
    /** With OVER, it is a window function. */
    val over: Window? = null,
) : Expr()

/** `(PARTITION BY … ORDER BY …)` after OVER; either part may be missing. */
data class Window(val partitionBy: List<Expr>, val orderBy: List<OrderItem>)

/** `(SELECT …)` as a value: its only column in its only row, or NULL if there is none. */
data class Subquery(val select: Select, override val pos: Int = -1) : Expr()

data class Exists(val select: Select, override val pos: Int = -1) : Expr()

/** `operand IN (SELECT …)`. */
data class InSelect(val operand: Expr, val select: Select, val negated: Boolean, override val pos: Int = -1) : Expr()

// --- queries and DML ---

sealed class SelectItem {
    data object Star : SelectItem()
    /** `table.*`; [table] is the table's alias, or its name if it has none. */
    data class TableStar(val table: String) : SelectItem()
    data class Expression(val expr: Expr, val alias: String?) : SelectItem()
}

data class OrderItem(val expr: Expr, val descending: Boolean)

/** What FROM and a join read. */
sealed class FromItem {
    abstract val alias: String?
}

data class TableRef(val name: String, override val alias: String?, val pos: Int = -1) : FromItem()

/** `(SELECT …) AS alias` in place of a table. */
data class DerivedTable(val select: Select, override val alias: String, val pos: Int = -1) : FromItem()

enum class JoinKind { INNER, LEFT, CROSS }

/** One more table for FROM, joined to everything before it. [on] is null exactly for CROSS (and a comma). */
data class Join(val kind: JoinKind, val table: FromItem, val on: Expr?)

/**
 * `name (column, …) AS (SELECT …)` of WITH: a query that the statement reads by [name], like a table.
 * In a WITH RECURSIVE all are [recursive]: they may read themselves, but need not.
 */
data class Cte(val name: String, val columns: List<String>?, val select: Select, val pos: Int = -1, val recursive: Boolean = false)

enum class SetOp(val sql: String) { UNION("UNION"), UNION_ALL("UNION ALL"), INTERSECT("INTERSECT"), EXCEPT("EXCEPT") }

/** `op SELECT …` after a query. [select] has no WITH, ORDER BY or LIMIT of its own. */
data class SetTerm(val op: SetOp, val select: Select)

/** With [terms], they are combined with this query from left to right; [with], [orderBy], [limit] and [offset] are about the whole. */
data class Select(
    val items: List<SelectItem>,
    val from: FromItem?,
    val where: Expr? = null,
    val orderBy: List<OrderItem> = emptyList(),
    val limit: Expr? = null,
    val offset: Expr? = null,
    val distinct: Boolean = false,
    val groupBy: List<Expr> = emptyList(),
    val having: Expr? = null,
    val joins: List<Join> = emptyList(),
    val with: List<Cte> = emptyList(),
    val terms: List<SetTerm> = emptyList(),
) : Statement()

data class Insert(
    val table: TableRef,
    val columns: List<String>?,
    /** Empty for `DEFAULT VALUES`. */
    val rows: List<List<Expr>>,
    val returning: List<SelectItem>? = null,
    /** `INSERT … SELECT`, in place of [rows]. */
    val query: Select? = null,
    val with: List<Cte> = emptyList(),
) : Statement()

data class Assignment(val column: String, val value: Expr, val pos: Int = -1)

data class Update(
    val table: TableRef,
    val assignments: List<Assignment>,
    val where: Expr? = null,
    val returning: List<SelectItem>? = null,
    val with: List<Cte> = emptyList(),
) : Statement()

data class Delete(
    val table: TableRef,
    val where: Expr? = null,
    val returning: List<SelectItem>? = null,
    val with: List<Cte> = emptyList(),
) : Statement()

// --- DDL ---

enum class OnDelete(val sql: String) { NO_ACTION("NO ACTION"), RESTRICT("RESTRICT"), CASCADE("CASCADE") }

data class ForeignKeyClause(val table: String, val columns: List<String>?, val onDelete: OnDelete)

data class ColumnConstraints(
    val primaryKey: Boolean = false,
    val primaryKeyDescending: Boolean = false,
    val autoincrement: Boolean = false,
    val notNull: Boolean = false,
    val unique: Boolean = false,
    val default: Expr? = null,
    val checks: List<Expr> = emptyList(),
    val references: ForeignKeyClause? = null,
)

data class ColumnDef(val name: String, val type: SqlType, val constraints: ColumnConstraints = ColumnConstraints(), val pos: Int = -1)

sealed class TableConstraint {
    data class PrimaryKey(val columns: List<String>) : TableConstraint()
    data class Unique(val columns: List<String>) : TableConstraint()
    data class Check(val expr: Expr) : TableConstraint()
    data class ForeignKey(val columns: List<String>, val references: ForeignKeyClause) : TableConstraint()
}

data class CreateTable(
    val name: String,
    val ifNotExists: Boolean,
    val columns: List<ColumnDef>,
    val constraints: List<TableConstraint> = emptyList(),
) : Statement()

data class IndexedColumn(val name: String, val descending: Boolean)

data class CreateIndex(
    val name: String,
    val table: String,
    val columns: List<IndexedColumn>,
    val unique: Boolean,
    val ifNotExists: Boolean,
) : Statement()

data class DropTable(val name: String, val ifExists: Boolean) : Statement()

data class DropIndex(val name: String, val ifExists: Boolean) : Statement()

data class AddColumn(val table: String, val column: ColumnDef) : Statement()

// --- transactions and tools ---

enum class BeginMode { DEFERRED, IMMEDIATE }

data class Begin(val mode: BeginMode) : Statement()
data object Commit : Statement()
data object Rollback : Statement()

data class Explain(val statement: Statement) : Statement()

data class Pragma(val name: String, val argument: String?) : Statement()
