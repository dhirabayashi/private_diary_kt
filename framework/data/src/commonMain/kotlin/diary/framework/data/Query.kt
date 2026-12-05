package diary.framework.data

import diary.lib.db.sql.Assignment
import diary.lib.db.sql.Delete
import diary.lib.db.sql.Insert
import diary.lib.db.sql.OrderItem
import diary.lib.db.sql.ParsedStatement
import diary.lib.db.sql.Select
import diary.lib.db.sql.SelectItem
import diary.lib.db.sql.Statement
import diary.lib.db.sql.TableRef
import diary.lib.db.sql.Update
import diary.lib.db.SqlValue

/** A statement built by the DSL: its syntax tree and the values of its placeholders. */
class BuiltStatement internal constructor(val statement: Statement, val values: List<SqlValue>) {
    internal fun parsed() = ParsedStatement(statement, values.size, emptyMap())
}

/**
 * `SELECT columns FROM table [WHERE] [ORDER BY] [LIMIT … OFFSET …]`, built immutably:
 * `Entries.select(Entries.id, Entries.date).where(Entries.date greaterEq from).orderBy(Entries.date.desc()).limit(10, 20)`.
 */
class Query internal constructor(
    val table: Table,
    val columns: List<Expression<*>>,
    private val where: Condition? = null,
    private val order: List<OrderBy> = emptyList(),
    private val limit: Long? = null,
    private val offset: Long? = null,
) {
    fun where(condition: Condition?): Query = Query(table, columns, condition, order, limit, offset)
    fun orderBy(vararg by: OrderBy): Query = Query(table, columns, where, by.toList(), limit, offset)

    /** At most [count] rows after skipping [offset]. Negative values mean "no limit" / "none", as in SQLite. */
    fun limit(count: Long, offset: Long = 0): Query = Query(table, columns, where, order, count, offset)

    internal fun build(): BuiltStatement {
        val p = Params()
        val items = columns.map { SelectItem.Expression(it.toAst(p), null) }
        val w = where?.toAst(p)
        val o = order.map { OrderItem(it.expression.toAst(p), it.descending) }
        val lim = limit?.let { p.add(SqlValue.Int(it)) }
        val off = offset?.let { p.add(SqlValue.Int(it)) }
        return BuiltStatement(Select(items, TableRef(table.tableName, null), w, o, lim, off), p.list())
    }
}

fun Table.select(vararg columns: Expression<*>): Query = Query(this, columns.toList())

fun Table.selectAll(): Query = Query(this, this.columns)

/** Values for INSERT and UPDATE: `it[Entries.body] = "…"` or `it[Entries.version] = Entries.version + 1`. */
class ValuesBuilder internal constructor(private val table: Table) {
    internal val values = LinkedHashMap<Column<*>, Expression<*>>()

    operator fun <T> set(column: Column<T>, value: T) {
        values[check(column)] = column.valueOf(value)
    }

    operator fun <T> set(column: Column<T>, value: Expression<T>) {
        values[check(column)] = value
    }

    private fun check(c: Column<*>): Column<*> {
        require(c.table === table) { "$c is not a column of ${table.tableName}" }
        return c
    }
}

internal fun buildInsert(table: Table, values: ValuesBuilder): BuiltStatement {
    val p = Params()
    val cols = values.values.keys.map { it.name }
    val row = values.values.values.map { it.toAst(p) }
    return BuiltStatement(Insert(TableRef(table.tableName, null), cols.ifEmpty { null }, if (cols.isEmpty()) emptyList() else listOf(row)), p.list())
}

internal fun buildUpdate(table: Table, values: ValuesBuilder, where: Condition?): BuiltStatement {
    require(values.values.isNotEmpty()) { "UPDATE without values" }
    val p = Params()
    val set = values.values.map { (c, e) -> Assignment(c.name, e.toAst(p)) }
    return BuiltStatement(Update(TableRef(table.tableName, null), set, where?.toAst(p)), p.list())
}

internal fun buildDelete(table: Table, where: Condition?): BuiltStatement {
    val p = Params()
    return BuiltStatement(Delete(TableRef(table.tableName, null), where?.toAst(p)), p.list())
}
