package diary.lib.db.catalog

import diary.lib.db.DbCorruptException
import diary.lib.db.DbException
import diary.lib.db.SqlSemanticException
import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.sql.ColumnDef
import diary.lib.db.sql.CreateIndex
import diary.lib.db.sql.CreateTable
import diary.lib.db.sql.Expr
import diary.lib.db.sql.OnDelete
import diary.lib.db.sql.Parser
import diary.lib.db.sql.TableConstraint
import diary.lib.db.storage.Row
import diary.lib.db.storage.StorageEngine
import diary.lib.db.storage.TreeReader
import diary.lib.db.storage.TreeSource

/** Name lookups ignore ASCII case, like SQLite. */
internal fun norm(name: String): String = name.lowercase()

class Column(
    val name: String,
    val position: Int,
    val type: SqlType,
    val notNull: Boolean,
    /** Constant default, already type-checked; null means NULL. */
    val default: Expr?,
)

class ForeignKey(
    val columns: List<Int>,
    val parentTable: String,
    /** Parent column names; null means the parent's primary key. */
    val parentColumns: List<String>?,
    val onDelete: OnDelete,
)

class Index(
    val name: String,
    val table: String,
    val treeId: Int,
    val columns: List<Int>,
    val descending: List<Boolean>,
    val unique: Boolean,
    /** Created for a PRIMARY KEY or UNIQUE constraint (it cannot be dropped on its own). */
    val automatic: Boolean,
)

class Check(val expr: Expr, val text: String)

class Table(
    val name: String,
    val treeId: Int,
    val columns: List<Column>,
    /** The INTEGER PRIMARY KEY column, which is the rowid itself (as in SQLite); null if none. */
    val rowidColumn: Int?,
    val autoincrement: Boolean,
    /** The primary key columns (any kind), for foreign keys that name no parent columns. */
    val primaryKey: List<Int>,
    val checks: List<Check>,
    val foreignKeys: List<ForeignKey>,
    val definition: CreateTable,
    /** Filled in by [Catalog] once the table's indexes are known. */
    var indexes: List<Index> = emptyList(),
    val system: Boolean = false,
) {
    /** Evaluated column defaults and bound CHECK expressions, filled in on first use by the executor. */
    internal var defaultValues: List<diary.lib.db.SqlValue>? = null
    internal var boundChecks: List<diary.lib.db.plan.BExpr>? = null

    fun column(name: String): Column? = columns.firstOrNull { norm(it.name) == norm(name) }

    /**
     * Rows written before ALTER TABLE ADD COLUMN are shorter than the table; the missing trailing
     * columns read as their (constant) defaults, as in SQLite.
     */
    fun pad(row: Row, evalDefault: (Column) -> SqlValue): Row {
        if (row.size >= columns.size) return row
        val out = ArrayList<SqlValue>(columns.size)
        out.addAll(row)
        for (i in row.size until columns.size) out += evalDefault(columns[i])
        return out
    }
}

/**
 * The schema, read from the schema table (tree 1). Each object is one row:
 * (type, name, tbl_name, tree, sql), like sqlite_schema. Indexes made for PRIMARY KEY / UNIQUE
 * constraints have no SQL; they are rebuilt from the table definition and named
 * `db_autoindex_<table>_<n>` in constraint order.
 */
class Catalog private constructor(
    private val tables: Map<String, Table>,
    private val indexes: Map<String, Index>,
) {
    fun table(name: String): Table? = tables[norm(name)]

    fun index(name: String): Index? = indexes[norm(name)]

    fun allTables(): Collection<Table> = tables.values

    fun hasObject(name: String) = norm(name) in tables || norm(name) in indexes

    /**
     * Checks, when a file is opened, that every table and index has a tree of its own among [trees]:
     * the engine keeps this so, so only damage breaks it.
     */
    fun checkTrees(trees: Set<Int>) {
        val used = HashSet<Int>()
        for ((name, tree) in tables.values.map { it.name to it.treeId } + indexes.values.map { it.name to it.treeId }) {
            if (tree !in trees) throw DbCorruptException("the data of $name is missing from the database file")
            if (!used.add(tree)) throw DbCorruptException("$name shares its data with another object in the database file")
        }
    }

    /**
     * Where the trees of [src] and the schema disagree (`PRAGMA integrity_check`): what [checkTrees]
     * looks for, trees that belong to nothing, and trees sorted in another direction than their index.
     */
    fun treeProblems(src: TreeSource): List<String> {
        val ids = src.treeIds()
        try {
            checkTrees(ids)
        } catch (e: DbCorruptException) {
            return listOf(e.message ?: "the trees do not match the schema")
        }
        val want = tables.values.associate { it.treeId to (it.name to emptyList<Boolean>()) } + indexes.values.associate { it.treeId to (it.name to it.descending) }
        val problems = ArrayList<String>()
        for (id in ids.sorted()) {
            val owner = want[id]
            if (owner == null) problems += "tree $id belongs to no table or index"
            else if (src.tree(id).descending != owner.second) problems += "${owner.first}: its data is sorted in another direction"
        }
        return problems
    }

    /** Foreign keys in other (or the same) tables that point at [parent]. */
    fun referencing(parent: Table): List<Pair<Table, ForeignKey>> =
        tables.values.flatMap { t -> t.foreignKeys.filter { norm(it.parentTable) == norm(parent.name) }.map { t to it } }

    companion object {
        const val SCHEMA_TABLE = "db_schema"
        const val RESERVED_PREFIX = "db_"

        /** The schema table's own definition (it is not stored in itself). */
        val SCHEMA_DEFINITION: CreateTable = Parser.parse(
            "CREATE TABLE db_schema (type TEXT NOT NULL, name TEXT NOT NULL, tbl_name TEXT NOT NULL, tree INTEGER NOT NULL, sql TEXT)",
        ).statement as CreateTable

        private val schemaTable: Table = buildTable(SCHEMA_DEFINITION, StorageEngine.SCHEMA_TREE, system = true)

        fun autoIndexName(table: String, n: Int) = "${RESERVED_PREFIX}autoindex_${table}_$n"

        /**
         * Builds the catalog from the schema tree. The stored SQL was checked when it was written, so
         * any error in reading it back means the file is damaged: it is reported as such, not as an
         * SQL error the user could fix.
         */
        fun load(schema: TreeReader): Catalog = try {
            loadStored(schema)
        } catch (e: DbCorruptException) {
            throw e
        } catch (e: DbException) {
            throw DbCorruptException("bad schema in the database file: ${e.message}")
        }

        private fun loadStored(schema: TreeReader): Catalog {
            val tables = LinkedHashMap<String, Table>()
            val indexes = LinkedHashMap<String, Index>()
            tables[norm(SCHEMA_TABLE)] = schemaTable
            val indexRows = ArrayList<Row>()
            for (e in schema) {
                val row = e.value
                if (row.size != 5) throw DbCorruptException("bad schema row")
                when ((row[0] as? SqlValue.Text)?.value) {
                    "table" -> {
                        val sql = (row[4] as? SqlValue.Text)?.value ?: throw DbCorruptException("table without SQL")
                        val def = Parser.parse(sql).statement as? CreateTable ?: throw DbCorruptException("bad table SQL")
                        val tree = (row[3] as? SqlValue.Int)?.value?.toInt() ?: throw DbCorruptException("bad tree id")
                        tables[norm(def.name)] = buildTable(def, tree)
                    }
                    "index" -> indexRows += row
                    else -> throw DbCorruptException("unknown schema object type")
                }
            }
            for (row in indexRows) {
                val name = (row[1] as? SqlValue.Text)?.value ?: throw DbCorruptException("bad index row")
                val tableName = (row[2] as? SqlValue.Text)?.value ?: throw DbCorruptException("bad index row")
                val tree = (row[3] as? SqlValue.Int)?.value?.toInt() ?: throw DbCorruptException("bad tree id")
                val table = tables[norm(tableName)] ?: throw DbCorruptException("index $name on missing table")
                val sql = (row[4] as? SqlValue.Text)?.value
                val idx = if (sql == null) {
                    val specs = uniqueConstraints(table)
                    val n = name.removePrefix(autoIndexName(table.name, 0).dropLast(1)).toIntOrNull()
                        ?: throw DbCorruptException("bad automatic index name $name")
                    val cols = specs.getOrNull(n - 1) ?: throw DbCorruptException("automatic index $name has no constraint")
                    Index(name, table.name, tree, cols, cols.map { false }, unique = true, automatic = true)
                } else {
                    val def = Parser.parse(sql).statement as? CreateIndex ?: throw DbCorruptException("bad index SQL")
                    val cols = def.columns.map { c -> table.column(c.name)?.position ?: throw DbCorruptException("index column missing") }
                    Index(def.name, table.name, tree, cols, def.columns.map { it.descending }, def.unique, automatic = false)
                }
                indexes[norm(name)] = idx
            }
            for (t in tables.values) t.indexes = indexes.values.filter { norm(it.table) == norm(t.name) }
            return Catalog(tables, indexes)
        }

        /**
         * Builds a table from its definition. Validation that needs the rest of the schema (foreign
         * keys, name clashes) happens in the executor; this checks the definition itself.
         */
        fun buildTable(def: CreateTable, treeId: Int, system: Boolean = false): Table {
            val seen = HashSet<String>()
            for (c in def.columns) {
                if (!seen.add(norm(c.name))) throw SqlSemanticException("duplicate column name: ${c.name}")
            }
            fun position(name: String): Int {
                val i = def.columns.indexOfFirst { norm(it.name) == norm(name) }
                if (i < 0) throw SqlSemanticException("no such column: $name")
                return i
            }
            val pkConstraints = def.constraints.filterIsInstance<TableConstraint.PrimaryKey>()
            val pkColumns = def.columns.filter { it.constraints.primaryKey }
            if (pkConstraints.size + pkColumns.size > 1) throw SqlSemanticException("table ${def.name} has more than one primary key")
            val primaryKey: List<Int> = when {
                pkColumns.isNotEmpty() -> listOf(position(pkColumns[0].name))
                pkConstraints.isNotEmpty() -> pkConstraints[0].columns.map { position(it) }
                else -> emptyList()
            }
            if (primaryKey.toSet().size != primaryKey.size) throw SqlSemanticException("duplicate column in primary key")
            for (c in def.columns) {
                if (c.constraints.primaryKeyDescending) throw SqlSemanticException("PRIMARY KEY DESC is not supported")
                if (c.constraints.autoincrement && (!c.constraints.primaryKey || c.type != SqlType.INTEGER)) {
                    throw SqlSemanticException("AUTOINCREMENT is only allowed on an INTEGER PRIMARY KEY")
                }
            }
            val rowidColumn = primaryKey.singleOrNull()?.takeIf { def.columns[it].type == SqlType.INTEGER }
            val columns = def.columns.mapIndexed { i, c ->
                Column(
                    name = c.name,
                    position = i,
                    type = c.type,
                    // Primary key columns are NOT NULL (SQLite allows NULL in non-integer keys for
                    // historical reasons; we do not). The rowid column is filled in when NULL.
                    notNull = c.constraints.notNull || i in primaryKey,
                    default = c.constraints.default,
                )
            }
            val checks = def.columns.flatMap { c -> c.constraints.checks } + def.constraints.filterIsInstance<TableConstraint.Check>().map { it.expr }
            val fks = def.columns.mapIndexedNotNull { i, c -> c.constraints.references?.let { ForeignKey(listOf(i), it.table, it.columns, it.onDelete) } } +
                def.constraints.filterIsInstance<TableConstraint.ForeignKey>().map { fk ->
                    ForeignKey(fk.columns.map { position(it) }, fk.references.table, fk.references.columns, fk.references.onDelete)
                }
            for (fk in fks) {
                if (fk.parentColumns != null && fk.parentColumns.size != fk.columns.size) {
                    throw SqlSemanticException("foreign key on ${def.name} has ${fk.columns.size} columns but references ${fk.parentColumns.size}")
                }
            }
            val table = Table(
                name = def.name,
                treeId = treeId,
                columns = columns,
                rowidColumn = rowidColumn,
                autoincrement = def.columns.any { it.constraints.autoincrement },
                primaryKey = primaryKey,
                checks = checks.map { Check(it, diary.lib.db.sql.SqlFormatter.expr(it)) },
                foreignKeys = fks,
                definition = def,
                system = system,
            )
            uniqueConstraints(table) // validates the column names
            return table
        }

        /** Column lists of the automatic indexes, in constraint order (1-based in the index name). */
        fun uniqueConstraints(table: Table): List<List<Int>> {
            val def = table.definition
            val out = ArrayList<List<Int>>()
            fun pos(name: String): Int = table.column(name)?.position ?: throw SqlSemanticException("no such column: $name")
            for ((i, c) in def.columns.withIndex()) {
                if (c.constraints.primaryKey && table.rowidColumn != i) out += listOf(i)
                if (c.constraints.unique && !(c.constraints.primaryKey && table.rowidColumn == i)) out += listOf(i)
            }
            for (c in def.constraints) {
                when (c) {
                    is TableConstraint.PrimaryKey -> {
                        val cols = c.columns.map { pos(it) }
                        if (!(cols.size == 1 && table.rowidColumn == cols[0])) out += cols
                    }
                    is TableConstraint.Unique -> {
                        val cols = c.columns.map { pos(it) }
                        if (cols.toSet().size != cols.size) throw SqlSemanticException("duplicate column in UNIQUE")
                        if (!(cols.size == 1 && table.rowidColumn == cols[0])) out += cols
                    }
                    else -> Unit
                }
            }
            return out
        }

        fun withColumn(def: CreateTable, column: ColumnDef): CreateTable = def.copy(columns = def.columns + column)
    }
}
