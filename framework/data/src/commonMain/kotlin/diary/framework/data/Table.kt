package diary.framework.data

import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.sql.ColumnRef
import diary.lib.db.sql.Expr
import diary.lib.db.sql.OnDelete

/** How a Kotlin type is stored: its SQL type and the conversions both ways. */
class ColumnType<T> internal constructor(
    val sqlType: SqlType,
    internal val toSql: (T) -> SqlValue,
    internal val fromSql: (SqlValue) -> T,
) {
    companion object {
        val LONG: ColumnType<Long> = ColumnType(SqlType.INTEGER, { SqlValue.Int(it) }, { (it as SqlValue.Int).value })
        val TEXT: ColumnType<String> = ColumnType(SqlType.TEXT, { SqlValue.Text(it) }, { (it as SqlValue.Text).value })
        val BOOLEAN: ColumnType<Boolean> = ColumnType(SqlType.BOOLEAN, { SqlValue.of(it) }, { (it as SqlValue.Bool).value })
        val BLOB: ColumnType<ByteArray> = ColumnType(SqlType.BLOB, { SqlValue.Blob(it) }, { (it as SqlValue.Blob).bytes() })
    }

    internal fun nullable(): ColumnType<T?> =
        ColumnType(sqlType, { if (it == null) SqlValue.Null else toSql(it) }, { if (it.isNull) null else fromSql(it) })
}

/**
 * A table definition (PLAN.md 2.5, framework/data). Declare it as an `object` whose properties are
 * its columns; columns are NOT NULL unless made [nullable]:
 *
 * ```
 * object Entries : Table("entries") {
 *     val id = long("id").primaryKey(autoIncrement = true)
 *     val date = text("entry_date").unique()
 *     val body = text("body").default("")
 * }
 * ```
 *
 * The definition does not create anything: the schema comes from versioned migrations, and
 * [SchemaCheck] verifies at startup that the two agree.
 */
abstract class Table(val tableName: String) {
    private val cols = ArrayList<Column<*>>()
    private val indexDefs = ArrayList<IndexDef>()

    val columns: List<Column<*>> get() = cols
    val indexes: List<IndexDef> get() = indexDefs

    private fun <T> add(c: Column<T>): Column<T> { cols += c; return c }

    protected fun long(name: String): Column<Long> = add(Column(this, name, ColumnType.LONG))
    protected fun text(name: String): Column<String> = add(Column(this, name, ColumnType.TEXT))
    protected fun bool(name: String): Column<Boolean> = add(Column(this, name, ColumnType.BOOLEAN))
    protected fun blob(name: String): Column<ByteArray> = add(Column(this, name, ColumnType.BLOB))

    /** Makes the column nullable. Use it right after declaring the column. */
    protected fun <T : Any> Column<T>.nullable(): Column<T?> {
        val c = Column(table, name, type.nullable(), nullable = true)
        c.copyConstraintsFrom(this)
        cols[cols.indexOf(this)] = c
        return c
    }

    /** A secondary index (`CREATE [UNIQUE] INDEX name ON table (columns)`), compared by [SchemaCheck]. */
    protected fun index(name: String, vararg columns: Column<*>, unique: Boolean = false) {
        indexDefs += IndexDef(name, columns.toList(), unique)
    }

    override fun toString() = tableName
}

class IndexDef internal constructor(val name: String, val columns: List<Column<*>>, val unique: Boolean)

class ForeignKeyDef internal constructor(val parent: Column<*>, val onDelete: OnDelete)

/** A column; also an [Expression] usable in queries. */
class Column<T> internal constructor(
    val table: Table,
    val name: String,
    override val type: ColumnType<T>,
    val nullable: Boolean = false,
) : Expression<T>() {
    var primaryKey = false
        private set
    var autoIncrement = false
        private set
    var unique = false
        private set
    /** The DEFAULT value, already converted. */
    var default: SqlValue? = null
        private set
    var references: ForeignKeyDef? = null
        private set

    internal fun copyConstraintsFrom(o: Column<*>) {
        primaryKey = o.primaryKey; autoIncrement = o.autoIncrement; unique = o.unique; default = o.default; references = o.references
    }

    /** `PRIMARY KEY`; an INTEGER primary key is the rowid, and [autoIncrement] never reuses ids. */
    fun primaryKey(autoIncrement: Boolean = false): Column<T> {
        primaryKey = true
        this.autoIncrement = autoIncrement
        return this
    }

    fun unique(): Column<T> { unique = true; return this }

    fun default(value: T): Column<T> { default = type.toSql(value); return this }

    fun references(parent: Column<*>, onDelete: OnDelete = OnDelete.NO_ACTION): Column<T> {
        references = ForeignKeyDef(parent, onDelete)
        return this
    }

    override fun toAst(p: Params): Expr = ColumnRef(null, name)

    override fun toString() = "${table.tableName}.$name"
}
