package diary.framework.data

import diary.lib.db.SqlValue
import diary.lib.db.sql.ColumnDef
import diary.lib.db.sql.CreateIndex
import diary.lib.db.sql.CreateTable
import diary.lib.db.sql.ForeignKeyClause
import diary.lib.db.sql.Literal
import diary.lib.db.sql.Parser
import diary.lib.db.sql.SqlFormatter
import diary.lib.db.sql.TableConstraint

class SchemaMismatchException(val problems: List<String>) :
    Exception("the database schema does not match the table definitions:\n" + problems.joinToString("\n") { "  - $it" })

/**
 * Compares the table definitions of the program with the schema the migrations produced (PLAN.md
 * 2.5), so a forgotten or wrong migration stops the server at startup instead of failing later.
 *
 * Compared: the columns (type, NOT NULL, PRIMARY KEY, AUTOINCREMENT, UNIQUE, DEFAULT, REFERENCES)
 * and the secondary indexes. Not compared: column order and CHECK constraints (the DSL has none).
 * Names are compared ignoring ASCII case, like the database does.
 */
object SchemaCheck {
    private data class ColumnShape(
        val type: String,
        val notNull: Boolean,
        val primaryKey: Boolean,
        val autoIncrement: Boolean,
        val unique: Boolean,
        val default: String?,
        val references: String?,
    )

    private fun n(s: String) = s.lowercase()

    fun verify(store: DataStore, tables: List<Table>) {
        val schema = store.read {
            query("SELECT type, name, sql FROM db_schema WHERE sql IS NOT NULL") { r ->
                Triple((r[0] as SqlValue.Text).value, (r[1] as SqlValue.Text).value, (r[2] as SqlValue.Text).value)
            }
        }
        val dbTables = HashMap<String, CreateTable>()
        val dbIndexes = ArrayList<CreateIndex>()
        for ((type, _, sql) in schema) {
            when (val s = Parser.parse(sql).statement) {
                is CreateTable -> if (type == "table") dbTables[n(s.name)] = s
                is CreateIndex -> dbIndexes += s
                else -> Unit
            }
        }
        val problems = ArrayList<String>()
        for (t in tables) {
            val actual = dbTables[n(t.tableName)]
            if (actual == null) {
                problems += "table ${t.tableName} does not exist"
                continue
            }
            compareColumns(t, actual, problems)
            compareIndexes(t, dbIndexes.filter { n(it.table) == n(t.tableName) }, problems)
        }
        if (problems.isNotEmpty()) throw SchemaMismatchException(problems)
    }

    private fun refText(table: String, columns: List<String>?, onDelete: String) =
        n(table) + (columns?.let { "(" + it.joinToString(", ") { c -> n(c) } + ")" } ?: "") + " ON DELETE " + onDelete

    private fun expected(c: Column<*>) = ColumnShape(
        type = c.type.sqlType.name,
        notNull = !c.nullable || c.primaryKey,
        primaryKey = c.primaryKey,
        autoIncrement = c.autoIncrement,
        unique = c.unique,
        default = c.default?.let { SqlFormatter.expr(Literal(it)) },
        references = c.references?.let { refText(it.parent.table.tableName, listOf(it.parent.name), it.onDelete.sql) },
    )

    private fun compareColumns(t: Table, def: CreateTable, problems: MutableList<String>) {
        // Single-column table constraints are the same as column constraints; fold them in.
        val pk = HashSet<String>()
        val unique = HashSet<String>()
        val refs = HashMap<String, ForeignKeyClause>()
        for (tc in def.constraints) {
            when (tc) {
                is TableConstraint.PrimaryKey -> if (tc.columns.size == 1) pk += n(tc.columns[0]) else problems += "${t.tableName}: composite PRIMARY KEY (${tc.columns.joinToString()}) is not in the definition"
                is TableConstraint.Unique -> if (tc.columns.size == 1) unique += n(tc.columns[0]) else problems += "${t.tableName}: UNIQUE (${tc.columns.joinToString()}) is not in the definition"
                is TableConstraint.ForeignKey -> if (tc.columns.size == 1) refs[n(tc.columns[0])] = tc.references else problems += "${t.tableName}: FOREIGN KEY (${tc.columns.joinToString()}) is not in the definition"
                is TableConstraint.Check -> Unit
            }
        }
        fun actual(c: ColumnDef): ColumnShape {
            val k = c.constraints
            val isPk = k.primaryKey || n(c.name) in pk
            val ref = k.references ?: refs[n(c.name)]
            return ColumnShape(
                type = c.type.name,
                notNull = k.notNull || isPk,
                primaryKey = isPk,
                autoIncrement = k.autoincrement,
                unique = k.unique || n(c.name) in unique,
                default = k.default?.let { SqlFormatter.expr(it) },
                references = ref?.let { refText(it.table, it.columns, it.onDelete.sql) },
            )
        }
        val dbCols = def.columns.associateBy { n(it.name) }
        val dslCols = t.columns.associateBy { n(it.name) }
        for ((name, c) in dslCols) {
            val d = dbCols[name]
            if (d == null) { problems += "${t.tableName}.${c.name}: column does not exist"; continue }
            val e = expected(c)
            val a = actual(d)
            if (e != a) problems += "${t.tableName}.${c.name}: defined as $e but the database has $a"
        }
        for (name in dbCols.keys - dslCols.keys) problems += "${t.tableName}.${dbCols.getValue(name).name}: column is not in the definition"
    }

    private fun compareIndexes(t: Table, db: List<CreateIndex>, problems: MutableList<String>) {
        val byName = db.associateBy { n(it.name) }
        for (i in t.indexes) {
            val d = byName[n(i.name)]
            if (d == null) { problems += "index ${i.name} does not exist"; continue }
            val expectedCols = i.columns.map { n(it.name) to false }
            val actualCols = d.columns.map { n(it.name) to it.descending }
            if (expectedCols != actualCols || i.unique != d.unique) {
                problems += "index ${i.name}: defined as ${if (i.unique) "UNIQUE " else ""}(${i.columns.joinToString { it.name }}) " +
                    "but the database has ${if (d.unique) "UNIQUE " else ""}(${d.columns.joinToString { it.name + if (it.descending) " DESC" else "" }})"
            }
        }
        for (name in byName.keys - t.indexes.map { n(it.name) }.toSet()) problems += "index ${byName.getValue(name).name} on ${t.tableName} is not in the definition"
    }
}
