package diary.lib.db.plan

import diary.lib.db.SqlSemanticException
import diary.lib.db.SqlType
import diary.lib.db.SqlValue
import diary.lib.db.catalog.Catalog
import diary.lib.db.catalog.Table
import diary.lib.db.catalog.norm
import diary.lib.db.sql.Between
import diary.lib.db.sql.Binary
import diary.lib.db.sql.BinaryOp
import diary.lib.db.sql.ColumnRef
import diary.lib.db.sql.Delete
import diary.lib.db.sql.Exists
import diary.lib.db.sql.Expr
import diary.lib.db.sql.FunctionCall
import diary.lib.db.sql.InList
import diary.lib.db.sql.InSelect
import diary.lib.db.sql.Insert
import diary.lib.db.sql.IsNull
import diary.lib.db.sql.JoinKind
import diary.lib.db.sql.Like
import diary.lib.db.sql.Literal
import diary.lib.db.sql.Param
import diary.lib.db.sql.Select
import diary.lib.db.sql.SelectItem
import diary.lib.db.sql.SetOp
import diary.lib.db.sql.SetTerm
import diary.lib.db.sql.SqlFormatter
import diary.lib.db.sql.Subquery
import diary.lib.db.sql.TableRef
import diary.lib.db.sql.Cte
import diary.lib.db.sql.DerivedTable
import diary.lib.db.sql.FromItem
import diary.lib.db.sql.Unary
import diary.lib.db.sql.UnaryOp
import diary.lib.db.sql.Update

/**
 * Semantic analysis (PLAN.md 2.3): resolves names against the catalog and checks types statically.
 * Placeholders take the type of what they are compared with or assigned to; one whose type cannot be
 * inferred (`? = ?`) is an error, as in PostgreSQL.
 */
class Binder(private val catalog: Catalog, parameterCount: Int, private val parameterNames: Map<String, Int> = emptyMap()) {
    private val paramTypes = arrayOfNulls<SqlType>(parameterCount + 1)

    /** The inferred type of each placeholder, indexed from 1 (index 0 is unused). */
    fun parameterTypes(): List<SqlType?> = paramTypes.toList()

    /**
     * The tables whose columns can be used, in the order of the row. In a subquery, names that are not
     * found go to [parent], the scope around it, and become [captures] (one list for the whole query).
     * They may not be one of [aliases], the names of the query's own outputs, which SQLite takes first.
     */
    private class Scope(
        val tables: List<BoundTable>,
        val parent: Scope? = null,
        val captures: MutableList<BExpr> = ArrayList(),
        val aliases: Set<String> = emptySet(),
    ) {
        constructor(table: Table, alias: String?) : this(listOf(BoundTable(StoredTable(table), alias ?: table.name, 0, false, null)))

        /** The column [e] as seen from this query, and the name of its table; null if there is none. */
        fun find(e: ColumnRef): Pair<BExpr, String>? {
            val found = tables.filter { e.table == null || norm(e.table) == norm(it.label) }.flatMap { t ->
                // The result of a query can have several columns of one name.
                columns(t).filter { norm(it.name) == norm(e.column) }.map { it to t.label }
            }
            if (found.size > 1) throw SqlSemanticException("ambiguous column name: " + (if (e.table != null) "${e.table}." else "") + e.column)
            found.firstOrNull()?.let { return it }
            val (outer, label) = parent?.find(e) ?: return null
            if (e.table == null && norm(e.column) in aliases) {
                throw SqlSemanticException("${e.column} is both an alias in the subquery and a column of $label outside it: write $label.${e.column}, or the expression the alias stands for")
            }
            var at = captures.indexOfFirst { same(it, outer) }
            if (at < 0) { at = captures.size; captures += outer }
            val name = if (outer is BColumn) outer.name else (outer as BCapture).name
            return BCapture(at, outer.type, name, label) to label
        }

        fun hasColumn(name: String) = tables.any { t -> t.source.columns.any { norm(it.name) == norm(name) } }
        fun columns(t: BoundTable) = t.source.columns.mapIndexed { i, c -> BColumn(t.offset + i, c.type, c.name, if (tables.size > 1) t.label else null) }
    }

    private class Flags(val params: Boolean = true, val aggregate: Boolean = false, val columns: Boolean = true, val subqueries: Boolean = true, val window: Boolean = false)

    private fun fail(msg: String): Nothing = throw SqlSemanticException(msg)

    fun table(ref: TableRef): Table = catalog.table(ref.name) ?: fail("no such table: ${ref.name}")

    private fun writableTable(ref: TableRef): Table {
        val t = table(ref)
        if (t.system) fail("table ${t.name} may not be modified")
        return t
    }

    // --- statements ---

    private fun aliases(s: Select): Set<String> = s.items.mapNotNullTo(HashSet()) { i -> (i as? SelectItem.Expression)?.alias?.let { norm(it) } }

    /** The tables of FROM. An ON condition sees the tables up to its own. With [self], this is the part of its query that reads it. */
    private fun tables(s: Select, parent: Scope?, captures: MutableList<BExpr>, self: Self? = null, previous: PreviousRow? = null): List<BoundTable> {
        val first = s.from ?: return emptyList()
        if (s.joins.size >= MAX_TABLES) fail("too many tables in FROM: at most $MAX_TABLES")
        val out = ArrayList<BoundTable>()
        fun add(item: FromItem, leftJoin: Boolean, on: Expr?) {
            val t = if (self != null && isSelf(item, self)) {
                if (leftJoin) fail("${self.name} cannot read itself on the right of a LEFT JOIN")
                if (out.any { it.source === previous }) fail("${self.name} can read itself only once")
                previous!!
            } else source(item, parent, captures)
            val label = item.alias ?: when (t) {
                is StoredTable -> t.table.name
                is QueryResult -> t.cte!!
                is PreviousRow -> t.name
                is Combined, is Recursive -> throw IllegalStateException("not a table of FROM")
            }
            if (out.any { norm(it.label) == norm(label) }) fail("table name used more than once: $label; give one an alias")
            val plain = BoundTable(t, label, out.lastOrNull()?.end ?: 0, leftJoin, null)
            if (plain.end > MAX_COLUMNS) fail("too many columns in FROM: at most $MAX_COLUMNS")
            out += if (on == null) plain else BoundTable(t, label, plain.offset, leftJoin, condition(on, Scope(out + plain, parent, captures, aliases(s)), "ON"))
        }
        add(first, false, null)
        for (j in s.joins) add(j.table, j.kind == JoinKind.LEFT, j.on)
        return out
    }

    /** The queries of one WITH by name; null for those that are not bound yet. [binding] is the one that is being bound. */
    private class Ctes(val byName: LinkedHashMap<String, QueryResult?>, var binding: Cte? = null)

    /** A query of WITH RECURSIVE while it is bound: one that may read itself. */
    private class Self(val level: Ctes, val name: String, val columns: List<String>?)

    /** Whether [item] is [self], and not a query of that name in a WITH further in. */
    private fun isSelf(item: FromItem, self: Self) =
        item is TableRef && norm(item.name) == norm(self.name) && ctes.last { norm(item.name) in it.byName } === self.level

    /**
     * The WITH clauses around what is being bound, innermost last. Not in [Scope], as LIMIT and VALUES
     * have none and can still read them in a subquery.
     */
    private val ctes = ArrayList<Ctes>()

    /**
     * How many queries, one reading the other, are below what is being bound. They run inside each
     * other, so without a limit a long chain of WITH would overflow the stack; the parser only
     * limits how deep the parentheses are.
     */
    private var depth = 0

    /** Binds the queries of [with], then [body], which can read them. */
    private fun <T> withCtes(with: List<Cte>, parent: Scope?, body: () -> T): T {
        if (with.isEmpty()) return body()
        val level = Ctes(LinkedHashMap())
        for (w in with) {
            if (norm(w.name) in level.byName) fail("WITH defines ${w.name} more than once")
            level.byName[norm(w.name)] = null
        }
        ctes += level
        for (w in with) {
            val outer = ArrayList<BExpr>()
            val before = depth
            depth = 0
            level.binding = w
            val self = if (w.recursive) Self(level, w.name, w.columns) else null
            val query = bindSelect(w.select, parent?.let { Scope(emptyList(), it, ArrayList()) }, outer, emptyList(), self)
            level.binding = null
            if (outer.isNotEmpty()) {
                val c = outer[0] as BCapture
                fail("${w.name} in WITH uses ${c.table}.${c.name} of the query around it; put the query in FROM instead")
            }
            val names = w.columns
            if (names != null && names.size != query.outputs.size) fail("${w.name} has ${names.size} column names for ${query.outputs.size} columns")
            level.byName[norm(w.name)] = QueryResult(query, emptyList(), w.name, names, depth)
            // It counts where it is read.
            depth = before
        }
        return body().also { ctes.removeAt(ctes.size - 1) }
    }

    /** The query of WITH that [name] stands for, or null if it is not one: the innermost WITH decides. */
    private fun cte(name: String): QueryResult? {
        val level = ctes.lastOrNull { norm(name) in it.byName } ?: return null
        level.byName[norm(name)]?.let { return it }
        val self = level.binding?.takeIf { norm(it.name) == norm(name) }
        fail("$name is read in WITH before it is complete: " + when {
            self == null -> "a query can only read the ones before it"
            self.recursive -> "it can read itself only in the FROM of its last SELECT, after UNION or UNION ALL, and not in a subquery"
            else -> "to read itself it needs WITH RECURSIVE"
        })
    }

    private fun source(item: FromItem, parent: Scope?, captures: MutableList<BExpr>): Source = when (item) {
        is TableRef -> cte(item.name)?.also { it.readers++; depth = maxOf(depth, it.depth) } ?: StoredTable(table(item))
        is DerivedTable -> {
            // The scope in between has no tables: the query sees what is around this one, not the tables beside it.
            val own = ArrayList<BExpr>()
            QueryResult(bindSelect(item.select, parent?.let { Scope(emptyList(), it, captures) }, own, emptyList()), own).also { it.readers++ }
        }
    }

    fun bindSelect(s: Select): BoundSelect = bindSelect(s, null, ArrayList(), emptyList())

    /** [expected] are the types that placeholders among the outputs get. */
    private fun bindSelect(s: Select, parent: Scope?, captures: MutableList<BExpr>, expected: List<SqlType?>, self: Self? = null): BoundSelect =
        withCtes(s.with, parent) {
            val before = depth
            depth = 0
            val query = if (s.terms.isEmpty()) bindBody(s, parent, captures, expected) else combined(s, parent, captures, expected, self)
            if (++depth > MAX_DEPTH) fail("too many queries that read each other: at most $MAX_DEPTH deep")
            depth = maxOf(depth, before)
            query
        }

    /** A query with UNION and the like: its parts, read as the only table of a query that orders and limits them. */
    private fun combined(s: Select, parent: Scope?, captures: MutableList<BExpr>, expected: List<SqlType?>, self: Self?): BoundSelect {
        if (s.terms.size >= MAX_TERMS) fail("too many queries combined with UNION and the like: at most $MAX_TERMS")
        val first = bindBody(s.copy(orderBy = emptyList(), limit = null, offset = null, with = emptyList(), terms = emptyList()), parent, captures, expected)
        val types = first.outputs.mapTo(ArrayList()) { it.expr.type }
        fun term(t: SetTerm, previous: PreviousRow? = null): BoundTerm {
            val q = bindBody(t.select, parent, captures, types.mapIndexed { i, known -> known ?: expected.getOrNull(i) }, self.takeIf { previous != null }, previous)
            if (q.outputs.size != types.size) fail("the queries around ${t.op.sql} have ${types.size} and ${q.outputs.size} columns")
            for ((i, o) in q.outputs.withIndex()) {
                val type = o.expr.type ?: continue
                val known = types[i]
                if (known != null && known != type) fail("column ${i + 1} (${first.outputs[i].name}) of the queries around ${t.op.sql} is $known and $type")
                // The rows it reads have the types of the ones before it, which are known by now.
                if (known == null && previous != null) fail("column ${i + 1} (${previous.columns[i].name}) of ${previous.name} is always NULL in its first SELECT, so its type is not known")
                types[i] = type
            }
            return BoundTerm(t.op, q)
        }
        fun columns() = first.outputs.mapIndexed { i, o -> SourceColumn(o.name, types[i]) }
        val last = s.terms.last()
        val recursive = self != null && (last.op == SetOp.UNION || last.op == SetOp.UNION_ALL) &&
            (listOfNotNull(last.select.from) + last.select.joins.map { it.table }).any { isSelf(it, self) }
        val terms = (if (recursive) s.terms.dropLast(1) else s.terms).map { term(it) }
        val source = if (!recursive) Combined(first, terms, columns()) else {
            if (s.orderBy.isNotEmpty()) fail("${self.name} reads itself, so it cannot have an ORDER BY; put it where ${self.name} is read")
            val names = self.columns
            if (names != null && names.size != types.size) fail("${self.name} has ${names.size} column names for ${types.size} columns")
            val start = if (terms.isEmpty()) first else whole(Combined(first, terms, columns()))
            val next = term(last, PreviousRow(self.name, columns().mapIndexed { i, c -> SourceColumn(names?.get(i) ?: c.name, c.type) })).query
            // What these give would depend on how many rows are handed on at once.
            if (next.group != null) fail("the SELECT in which ${self.name} reads itself cannot have aggregates or GROUP BY")
            if (next.windows.isNotEmpty()) fail("the SELECT in which ${self.name} reads itself cannot have window functions")
            if (next.distinct) fail("the SELECT in which ${self.name} reads itself cannot have DISTINCT; use UNION")
            Recursive(start, last.op, next, columns())
        }
        val outputs = outputsOf(source)
        val order = s.orderBy.map { item ->
            val name = (item.expr as? ColumnRef)?.takeIf { it.table == null }?.column
            val named = if (name == null) emptyList() else outputs.filter { norm(it.name) == norm(name) }
            if (named.size > 1) fail("ambiguous column name: $name")
            val e = named.firstOrNull()?.expr ?: byPosition(item.expr, outputs, "ORDER BY")
                ?: fail("ORDER BY after UNION and the like can only use the names (of the first SELECT) and numbers of the columns; for more, put the query in FROM")
            SortKey(e, item.descending)
        }
        return whole(source, outputs, order, s.limit?.let { integer(it, "LIMIT") }, s.offset?.let { integer(it, "OFFSET") })
    }

    private fun outputsOf(source: Source) = source.columns.mapIndexed { i, c -> OutputColumn(c.name, BColumn(i, c.type, c.name)) }

    /** The query that reads [source] as its only table. */
    private fun whole(source: Source, outputs: List<OutputColumn> = outputsOf(source), order: List<SortKey> = emptyList(), limit: BExpr? = null, offset: BExpr? = null) =
        BoundSelect(listOf(BoundTable(source, "", 0, false, null)), null, outputs, order, limit, offset, null, false)

    /** A single SELECT; [self] and [previous] as in [tables]. */
    private fun bindBody(
        s: Select, parent: Scope?, captures: MutableList<BExpr>, expected: List<SqlType?>, self: Self? = null, previous: PreviousRow? = null,
    ): BoundSelect {
        val tables = tables(s, parent, captures, self, previous)
        val noTables = tables.isEmpty() && parent == null
        val outputs = outputs(s.items, if (noTables) null else Scope(tables, parent, captures), Flags(aggregate = true, window = true), expected)
        val scope = if (noTables) null else Scope(tables, parent, captures, aliases(s))
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        val order = s.orderBy.map { item ->
            val e = item.expr
            SortKey(byAlias(e, s.items, outputs, scope) ?: byPosition(e, outputs, "ORDER BY") ?: bind(e, scope, null, Flags(aggregate = true, window = true)), item.descending)
        }
        val keys = s.groupBy.map { e ->
            // Unlike in ORDER BY, a column of the table comes before an alias of the same name (as in SQLite).
            val isColumn = e is ColumnRef && scope?.hasColumn(e.column) == true
            val b = (if (isColumn) null else byAlias(e, s.items, outputs, scope)) ?: byPosition(e, outputs, "GROUP BY") ?: bind(e, scope, null, Flags())
            if (containsAggregate(b)) fail("aggregates are not allowed in GROUP BY")
            if (containsWindow(b)) fail("window functions are not allowed in GROUP BY")
            b
        }
        val having = s.having?.let { condition(it, scope, "HAVING", Flags(aggregate = true)) }
        val limit = s.limit?.let { integer(it, "LIMIT") }
        val offset = s.offset?.let { integer(it, "OFFSET") }
        val aggregated = keys.isNotEmpty() || (outputs.map { it.expr } + listOfNotNull(having)).any { containsAggregate(it) }
        if (!aggregated && order.any { containsAggregate(it.expr) }) fail("an aggregate in ORDER BY needs GROUP BY or a selected aggregate")
        if (having != null && !aggregated) fail("HAVING needs GROUP BY or an aggregate")
        val query = withWindows(if (!aggregated) BoundSelect(tables, filter, outputs, order, limit, offset, null, s.distinct) else {
            val aggregates = ArrayList<BAggregate>()
            fun ofGroup(b: BExpr) = groupValue(b, keys, aggregates)
            val out = outputs.map { OutputColumn(it.name, ofGroup(it.expr)) }
            val sort = order.map { SortKey(ofGroup(it.expr), it.descending) }
            val cond = having?.let { ofGroup(it) }
            BoundSelect(tables, filter, out, sort, limit, offset, Grouping(keys, aggregates, cond), s.distinct)
        })
        if (s.distinct) for (k in query.orderBy) {
            if (query.outputs.none { same(it.expr, k.expr) }) fail("with SELECT DISTINCT, ORDER BY can only use the selected expressions")
        }
        return query
    }

    private fun subquery(kind: SubqueryKind, s: Select, operand: BExpr?, negated: Boolean, scope: Scope?, expected: SqlType?, f: Flags): BSubquery {
        if (!f.subqueries) fail("subqueries are not allowed here")
        val captures = ArrayList<BExpr>()
        val all = bindSelect(s, scope, captures, listOf(expected))
        val q = if (kind == SubqueryKind.EXISTS) anyRow(all) else all
        if (kind != SubqueryKind.EXISTS && q.outputs.size != 1) fail("a subquery used as a value must have one column, not ${q.outputs.size}")
        return BSubquery(kind, operand, negated, q, captures, if (kind == SubqueryKind.VALUE) q.outputs[0].expr.type else SqlType.BOOLEAN)
    }

    /** [q] for EXISTS, without what cannot change whether there is a row but would have to be computed for all of them. */
    private fun anyRow(q: BoundSelect): BoundSelect {
        val distinct = q.distinct && q.offset != null
        // Without the window functions nothing may read their values.
        val outputs = if (distinct || q.windows.isEmpty()) q.outputs else q.outputs.map { OutputColumn(it.name, BConst(SqlValue.TRUE)) }
        return BoundSelect(q.tables, q.filter, outputs, emptyList(), q.limit, q.offset, q.group, distinct, if (distinct) q.windows else emptyList())
    }

    /** [q] with its window functions in [BoundSelect.windows], and slots in their places. */
    private fun withWindows(q: BoundSelect): BoundSelect {
        val windows = ArrayList<BWindow>()
        val width = q.group?.let { it.keys.size + it.aggregates.size } ?: q.tables.lastOrNull()?.end ?: 0
        fun value(b: BExpr): BExpr {
            if (b !is BWindow) return mapChildren(b, ::value)
            var at = windows.indexOfFirst { same(it, b) }
            if (at < 0) { at = windows.size; windows += b }
            return BSlot(width + at, b.type, b)
        }
        val outputs = q.outputs.map { OutputColumn(it.name, value(it.expr)) }
        val order = q.orderBy.map { SortKey(value(it.expr), it.descending) }
        return if (windows.isEmpty()) q else BoundSelect(q.tables, q.filter, outputs, order, q.limit, q.offset, q.group, q.distinct, windows)
    }

    /** The output that [e] names by its alias, or null. */
    private fun byAlias(e: Expr, items: List<SelectItem>, outputs: List<OutputColumn>, scope: Scope?): BExpr? {
        val name = (e as? ColumnRef)?.takeIf { it.table == null }?.column ?: return null
        val at = items.indexOfFirst { it is SelectItem.Expression && it.alias != null && norm(it.alias) == norm(name) }
        return if (at < 0) null else outputs[outputIndex(items, at, scope)].expr
    }

    /** The output that [e] names by its number, or null. */
    private fun byPosition(e: Expr, outputs: List<OutputColumn>, what: String): BExpr? {
        val k = ((e as? Literal)?.value as? SqlValue.Int)?.value ?: return null
        if (k < 1 || k > outputs.size) fail("$what term out of range: $k (1..${outputs.size})")
        return outputs[(k - 1).toInt()].expr
    }

    /** [b] as computed from a group's row: keys and aggregates become slots, and no column may be left. */
    private fun groupValue(b: BExpr, keys: List<BExpr>, aggregates: MutableList<BAggregate>): BExpr {
        val key = keys.indexOfFirst { same(it, b) }
        return when {
            key >= 0 -> BSlot(key, b.type, b)
            b is BAggregate -> {
                val known = aggregates.indexOfFirst { same(it, b) }
                if (known < 0) aggregates += b
                BSlot(keys.size + (if (known < 0) aggregates.size - 1 else known), b.type, b)
            }
            b is BColumn -> fail("column ${b.name} must be in GROUP BY or inside an aggregate")
            else -> mapChildren(b) { groupValue(it, keys, aggregates) }
        }
    }

    /** Position in the expanded output list of the select item at [itemIndex] (a `*` expands to all columns). */
    private fun outputIndex(items: List<SelectItem>, itemIndex: Int, scope: Scope?): Int =
        items.take(itemIndex).sumOf { if (it is SelectItem.Expression) 1 else starColumns(it, scope).size }

    private fun starColumns(item: SelectItem, scope: Scope?): List<BColumn> {
        if (scope == null || scope.tables.isEmpty()) fail("no tables specified")
        val from = when (item) {
            is SelectItem.TableStar -> scope.tables.filter { norm(it.label) == norm(item.table) }.ifEmpty { fail("no such table: ${item.table}") }
            else -> scope.tables
        }
        return from.flatMap { scope.columns(it) }
    }

    private fun integer(e: Expr, what: String): BExpr {
        val b = bind(e, null, SqlType.INTEGER, Flags(columns = false))
        requireType(b, SqlType.INTEGER, what)
        return b
    }

    fun bindInsert(s: Insert): BoundInsert = withCtes(s.with, null) { insert(s) }

    private fun insert(s: Insert): BoundInsert {
        val table = writableTable(s.table)
        val targets: List<Int> = s.columns?.map { name ->
            table.column(name)?.position ?: fail("table ${table.name} has no column named $name")
        } ?: table.columns.indices.toList()
        if (targets.toSet().size != targets.size) fail("a column is listed more than once")
        val rows = s.rows.map { values ->
            if (values.size != targets.size) fail("${values.size} values for ${targets.size} columns")
            val row = arrayOfNulls<BExpr>(table.columns.size)
            for ((k, colIndex) in targets.withIndex()) {
                val col = table.columns[colIndex]
                val b = bind(values[k], null, col.type, Flags(columns = false))
                requireType(b, col.type, "column ${col.name}")
                row[colIndex] = b
            }
            row.toList()
        }
        val query = s.query?.let { q ->
            val columns = targets.map { table.columns[it] }
            val b = bindSelect(q, null, ArrayList(), columns.map { it.type })
            if (b.outputs.size != columns.size) fail("${b.outputs.size} values for ${columns.size} columns")
            for ((o, col) in b.outputs.zip(columns)) requireType(o.expr, col.type, "column ${col.name}")
            b
        }
        val scope = Scope(table, s.table.alias)
        val all = if (query != null) emptyList() else rows.ifEmpty { listOf(List(table.columns.size) { null }) }
        return BoundInsert(table, all, query, targets, s.returning?.let { outputs(it, scope, Flags(subqueries = false)) })
    }

    fun bindUpdate(s: Update): BoundUpdate = withCtes(s.with, null) { update(s) }

    private fun update(s: Update): BoundUpdate {
        val table = writableTable(s.table)
        val scope = Scope(table, s.table.alias)
        val assignments = LinkedHashMap<Int, BExpr>()
        for (a in s.assignments) {
            val col = table.column(a.column) ?: fail("no such column: ${a.column}")
            if (col.position in assignments) fail("column ${col.name} is assigned more than once")
            val b = bind(a.value, scope, col.type, Flags())
            requireType(b, col.type, "column ${col.name}")
            assignments[col.position] = b
        }
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        return BoundUpdate(table, assignments, filter, s.returning?.let { outputs(it, scope, Flags(subqueries = false)) })
    }

    fun bindDelete(s: Delete): BoundDelete = withCtes(s.with, null) { delete(s) }

    private fun delete(s: Delete): BoundDelete {
        val table = writableTable(s.table)
        val scope = Scope(table, s.table.alias)
        val filter = s.where?.let { condition(it, scope, "WHERE") }
        return BoundDelete(table, filter, s.returning?.let { outputs(it, scope, Flags(subqueries = false)) })
    }

    /** A CHECK constraint: a BOOLEAN expression over [table]'s columns, without placeholders. */
    fun bindCheck(e: Expr, table: Table): BExpr {
        val b = bind(e, Scope(table, null), SqlType.BOOLEAN, Flags(params = false, subqueries = false))
        requireType(b, SqlType.BOOLEAN, "CHECK constraint")
        return b
    }

    /** A DEFAULT value: a constant expression of the column's type. */
    fun bindDefault(e: Expr, type: SqlType, column: String): BExpr {
        val b = bind(e, null, type, Flags(params = false, columns = false, subqueries = false))
        requireType(b, type, "DEFAULT of column $column")
        return b
    }

    /** All placeholders must have a type by the end. */
    fun checkParameters() {
        for (i in 1 until paramTypes.size) {
            if (paramTypes[i] == null) fail("could not determine the type of parameter ${paramLabel(i)}")
        }
    }

    private fun paramLabel(i: Int): String = parameterNames.entries.firstOrNull { it.value == i }?.let { ":${it.key}" } ?: "?$i"

    private fun outputs(items: List<SelectItem>, scope: Scope?, f: Flags, expected: List<SqlType?> = emptyList()): List<OutputColumn> {
        val out = ArrayList<OutputColumn>()
        for (item in items) {
            when (item) {
                SelectItem.Star, is SelectItem.TableStar -> for (c in starColumns(item, scope)) out += OutputColumn(c.name, c)
                is SelectItem.Expression -> {
                    val b = bind(item.expr, scope, expected.getOrNull(out.size), f)
                    val name = item.alias ?: (item.expr as? ColumnRef)?.let { (b as? BColumn)?.name ?: it.column } ?: SqlFormatter.expr(item.expr)
                    out += OutputColumn(name, b)
                }
            }
            if (out.size > MAX_COLUMNS) fail("too many columns in the result: at most $MAX_COLUMNS")
        }
        return out
    }

    private fun condition(e: Expr, scope: Scope?, what: String, f: Flags = Flags()): BExpr {
        val b = bind(e, scope, SqlType.BOOLEAN, f)
        requireType(b, SqlType.BOOLEAN, what)
        return b
    }

    private fun requireType(b: BExpr, t: SqlType, what: String) {
        val actual = b.type ?: return
        if (actual != t) fail("$what must be $t, not $actual")
    }

    private fun usesCapture(b: BExpr): Boolean = b is BCapture || children(b).any { usesCapture(it) }

    private fun containsAggregate(b: BExpr): Boolean = b is BAggregate || children(b).any { containsAggregate(it) }

    private fun containsWindow(b: BExpr): Boolean = b is BWindow || children(b).any { containsWindow(it) }

    // --- expressions ---

    private fun isUntyped(e: Expr): Boolean = e is Param && paramTypes[e.index] == null

    private fun bind(e: Expr, scope: Scope?, expected: SqlType?, f: Flags): BExpr = when (e) {
        is Literal -> BConst(e.value)
        is Param -> {
            if (!f.params) fail("placeholders are not allowed here")
            val known = paramTypes[e.index]
            val label = paramLabel(e.index)
            when {
                known != null && expected != null && known != expected -> fail("parameter $label is used as both $known and $expected")
                known != null -> BParam(e.index, known, e.name)
                expected != null -> { paramTypes[e.index] = expected; BParam(e.index, expected, e.name) }
                else -> fail("could not determine the type of parameter $label")
            }
        }
        is ColumnRef -> {
            if (!f.columns || scope == null) {
                fail(if (scope == null && f.columns) "no such column: ${e.column}" else "column references are not allowed here: ${e.column}")
            }
            scope.find(e)?.first ?: fail("no such column: ${(if (e.table != null) "${e.table}." else "") + e.column}")
        }
        is Subquery -> subquery(SubqueryKind.VALUE, e.select, null, false, scope, expected, f)
        is Exists -> subquery(SubqueryKind.EXISTS, e.select, null, false, scope, null, f)
        is InSelect -> {
            val operand = if (isUntyped(e.operand)) null else bind(e.operand, scope, null, f)
            val q = subquery(SubqueryKind.IN, e.select, operand, e.negated, scope, operand?.type, f)
            val type = q.query.outputs[0].expr.type
            val left = operand ?: bind(e.operand, scope, type, f)
            if (left.type != null && type != null && left.type != type) fail("cannot compare ${left.type} with $type in IN")
            BSubquery(q.kind, left, q.negated, q.query, q.captures, q.type)
        }
        is Unary -> when (e.op) {
            UnaryOp.NOT -> BNot(typed(e.operand, scope, SqlType.BOOLEAN, f, "operand of NOT"))
            UnaryOp.NEG -> BNeg(typed(e.operand, scope, SqlType.INTEGER, f, "operand of -"))
            UnaryOp.PLUS -> typed(e.operand, scope, SqlType.INTEGER, f, "operand of +")
        }
        is Binary -> binary(e, scope, f)
        is IsNull -> {
            val b = if (e.operand is Param && paramTypes[e.operand.index] == null) fail("could not determine the type of parameter ${paramLabel(e.operand.index)}") else bind(e.operand, scope, null, f)
            BIsNull(b, e.negated)
        }
        is Between -> {
            val b = sameType(listOf(e.operand, e.low, e.high), scope, null, f, "BETWEEN operands")
            BBetween(b[0], b[1], b[2], e.negated)
        }
        is InList -> {
            val b = sameType(listOf(e.operand) + e.items, scope, null, f, "IN operands")
            BIn(b[0], b.drop(1), e.negated)
        }
        is Like -> BLike(
            typed(e.operand, scope, SqlType.TEXT, f, "left operand of LIKE"),
            typed(e.pattern, scope, SqlType.TEXT, f, "pattern of LIKE"),
            e.escape?.let { typed(it, scope, SqlType.TEXT, f, "ESCAPE of LIKE") },
            e.negated,
        )
        is FunctionCall -> function(e, scope, expected, f)
    }

    private fun typed(e: Expr, scope: Scope?, t: SqlType, f: Flags, what: String): BExpr {
        val b = bind(e, scope, t, f)
        requireType(b, t, what)
        return b
    }

    /**
     * Binds expressions that must have the same type; NULL goes with any. Each is bound once (twice
     * would double the work at every level of nesting), with the type known so far, which a
     * placeholder inside it may need. Bare placeholders without a type wait for the others.
     */
    private fun sameType(es: List<Expr>, scope: Scope?, expected: SqlType?, f: Flags, what: String): List<BExpr> {
        val bound = arrayOfNulls<BExpr>(es.size)
        var type: SqlType? = null
        for ((i, e) in es.withIndex()) {
            if (isUntyped(e)) continue
            val b = bind(e, scope, type ?: expected, f)
            bound[i] = b
            if (type == null) type = b.type
        }
        val all = es.mapIndexed { i, e -> bound[i] ?: bind(e, scope, type ?: expected, f) }
        val types = all.mapNotNull { it.type }.distinct()
        if (types.size > 1) fail("$what must have the same type, not ${types.joinToString(" and ")}")
        return all
    }

    /** Binds two operands that must have the same type, inferring a placeholder's type from the other side. */
    private fun pair(a: Expr, b: Expr, scope: Scope?, f: Flags, what: String): Pair<BExpr, BExpr> {
        val ba = if (isUntyped(a)) null else bind(a, scope, null, f)
        val bb = if (isUntyped(b)) null else bind(b, scope, ba?.type, f)
        val ra = ba ?: bind(a, scope, bb?.type, f)
        val rb = bb ?: bind(b, scope, ra.type, f)
        if (ra.type != null && rb.type != null && ra.type != rb.type) fail("cannot compare ${ra.type} with ${rb.type} in $what")
        return ra to rb
    }

    private fun binary(e: Binary, scope: Scope?, f: Flags): BExpr {
        val opText = e.op.sql
        return when (e.op) {
            BinaryOp.AND -> BAnd(typed(e.left, scope, SqlType.BOOLEAN, f, "operand of AND"), typed(e.right, scope, SqlType.BOOLEAN, f, "operand of AND"))
            BinaryOp.OR -> BOr(typed(e.left, scope, SqlType.BOOLEAN, f, "operand of OR"), typed(e.right, scope, SqlType.BOOLEAN, f, "operand of OR"))
            BinaryOp.EQ, BinaryOp.NE, BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE -> {
                val (l, r) = pair(e.left, e.right, scope, f, "'$opText'")
                val op = when (e.op) {
                    BinaryOp.EQ -> CompareOp.EQ
                    BinaryOp.NE -> CompareOp.NE
                    BinaryOp.LT -> CompareOp.LT
                    BinaryOp.LE -> CompareOp.LE
                    BinaryOp.GT -> CompareOp.GT
                    else -> CompareOp.GE
                }
                BCompare(op, l, r)
            }
            BinaryOp.IS, BinaryOp.IS_NOT -> {
                val (l, r) = pair(e.left, e.right, scope, f, "'$opText'")
                BIs(l, r, e.op == BinaryOp.IS_NOT)
            }
            BinaryOp.ADD, BinaryOp.SUB, BinaryOp.MUL, BinaryOp.DIV, BinaryOp.MOD -> {
                val op = ArithOp.entries.first { it.sql == opText }
                BArith(op, typed(e.left, scope, SqlType.INTEGER, f, "operand of $opText"), typed(e.right, scope, SqlType.INTEGER, f, "operand of $opText"))
            }
            BinaryOp.CONCAT -> BConcat(typed(e.left, scope, SqlType.TEXT, f, "operand of ||"), typed(e.right, scope, SqlType.TEXT, f, "operand of ||"))
        }
    }

    private fun function(e: FunctionCall, scope: Scope?, expected: SqlType?, f: Flags): BExpr {
        val name = e.name.lowercase()
        fun arity(range: IntRange) {
            if (e.args.size !in range) {
                val want = if (range.first == range.last) "${range.first}" else if (range.last == Int.MAX_VALUE) "at least ${range.first}" else "${range.first} or ${range.last}"
                fail("wrong number of arguments to function ${name.uppercase()}(): expected $want, got ${e.args.size}")
            }
        }
        if (e.star && name != "count") fail("${name.uppercase()}(*) is not a function")
        val window = WindowFn.entries.firstOrNull { it.name.lowercase() == name }
        if (e.over != null && window != null) {
            if (!f.window) fail("window functions are not allowed here: ${name.uppercase()}() OVER")
            if (e.distinct) fail("DISTINCT is not supported in window functions")
            // They run on the rows (or the groups) of the query, so aggregates are fine, but not another window function.
            val inner = Flags(f.params, f.aggregate, f.columns, f.subqueries)
            val args = if (e.star) emptyList() else when (window) {
                WindowFn.ROW_NUMBER, WindowFn.RANK, WindowFn.DENSE_RANK -> { arity(0..0); emptyList() }
                WindowFn.LAG, WindowFn.LEAD -> {
                    if (e.args.size !in 1..3) fail("wrong number of arguments to function ${window.name}(): expected 1 to 3, got ${e.args.size}")
                    val (value, default) = if (e.args.size < 3) bind(e.args[0], scope, expected, inner) to null
                    else sameType(listOf(e.args[0], e.args[2]), scope, expected, inner, "the value and the default of ${window.name}").let { it[0] to it[1] }
                    listOfNotNull(value, e.args.getOrNull(1)?.let { typed(it, scope, SqlType.INTEGER, inner, "argument 2 of ${window.name}") }, default)
                }
                WindowFn.SUM -> { arity(1..1); listOf(typed(e.args[0], scope, SqlType.INTEGER, inner, "argument of SUM")) }
                WindowFn.COUNT -> { arity(1..1); listOf(bind(e.args[0], scope, null, inner)) }
                WindowFn.MIN, WindowFn.MAX -> { arity(1..1); listOf(bind(e.args[0], scope, expected, inner)) }
            }
            fun key(k: Expr, what: String): BExpr {
                // SQLite takes it as a constant, which does nothing; it looks like the number of a column.
                if (k is Literal && k.value is SqlValue.Int) fail("$what ${k.value} in OVER does not stand for a column; write the expression")
                return bind(k, scope, null, inner)
            }
            val type = when (window) {
                WindowFn.LAG, WindowFn.LEAD -> args[0].type ?: args.getOrNull(2)?.type
                WindowFn.MIN, WindowFn.MAX -> args[0].type
                else -> SqlType.INTEGER
            }
            return BWindow(window, args, e.over.partitionBy.map { key(it, "PARTITION BY") }, e.over.orderBy.map { SortKey(key(it.expr, "ORDER BY"), it.descending) }, type)
        }
        if (window != null && window.aggregate == null) fail("${name.uppercase()}() needs OVER (…)")
        val aggregate = AggregateFn.entries.firstOrNull { it.name.lowercase() == name }
        if (e.distinct && aggregate == null) fail("DISTINCT is only for aggregates, not ${name.uppercase()}()")
        if (aggregate != null) {
            if (!f.aggregate) fail("${name.uppercase()}() is not allowed here")
            if (e.star) return BAggregate(aggregate, null, false, SqlType.INTEGER)
            arity(1..1)
            // The argument is about the rows of the group: no aggregate inside an aggregate.
            val inner = Flags(f.params, aggregate = false, f.columns, f.subqueries)
            val arg = when (aggregate) {
                AggregateFn.SUM -> typed(e.args[0], scope, SqlType.INTEGER, inner, "argument of SUM")
                AggregateFn.COUNT -> bind(e.args[0], scope, null, inner)
                AggregateFn.MIN, AggregateFn.MAX -> bind(e.args[0], scope, expected, inner)
            }
            // In standard SQL (and SQLite) this would be an aggregate of the query around it, which is rarely meant.
            if (lastColumn(arg) < 0 && usesCapture(arg)) fail("the argument of ${name.uppercase()}() uses only columns from outside the subquery")
            val type = if (aggregate == AggregateFn.COUNT || aggregate == AggregateFn.SUM) SqlType.INTEGER else arg.type
            return BAggregate(aggregate, arg, e.distinct, type)
        }
        if (name in UNSUPPORTED_WINDOW_FUNCTIONS) fail("${name.uppercase()}() is not supported")
        if (e.over != null && name !in setOf("avg", "total", "group_concat")) fail("${name.uppercase()}() is not a window function")
        return when (name) {
            "coalesce" -> {
                arity(2..Int.MAX_VALUE)
                val args = sameType(e.args, scope, expected, f, "arguments of COALESCE")
                BFunc(Fn.COALESCE, args, args.firstNotNullOfOrNull { it.type })
            }
            "length" -> {
                arity(1..1)
                if (isUntyped(e.args[0])) fail("could not determine the type of the argument of LENGTH")
                val a = bind(e.args[0], scope, null, f)
                if (a.type != null && a.type != SqlType.TEXT && a.type != SqlType.BLOB) fail("LENGTH() takes TEXT or BLOB, not ${a.type}")
                BFunc(Fn.LENGTH, listOf(a), SqlType.INTEGER)
            }
            "lower", "upper" -> {
                arity(1..1)
                val a = typed(e.args[0], scope, SqlType.TEXT, f, "argument of ${name.uppercase()}")
                BFunc(if (name == "lower") Fn.LOWER else Fn.UPPER, listOf(a), SqlType.TEXT)
            }
            "substr", "substring" -> {
                arity(2..3)
                if (isUntyped(e.args[0])) fail("could not determine the type of the first argument of SUBSTR")
                val s = bind(e.args[0], scope, null, f)
                if (s.type != null && s.type != SqlType.TEXT && s.type != SqlType.BLOB) fail("SUBSTR() takes TEXT or BLOB, not ${s.type}")
                val rest = e.args.drop(1).mapIndexed { i, a -> typed(a, scope, SqlType.INTEGER, f, "argument ${i + 2} of SUBSTR") }
                BFunc(Fn.SUBSTR, listOf(s) + rest, s.type)
            }
            "avg", "total" -> fail("${name.uppercase()}() is not supported: there are no floating point numbers; use SUM(x) / COUNT(x)")
            "group_concat" -> fail("GROUP_CONCAT() is not supported yet")
            else -> fail("no such function: ${e.name}")
        }
    }

    companion object {
        /** As in SQLite. */
        const val MAX_TABLES = 64

        /** How many queries UNION and the like can combine. As in SQLite. */
        const val MAX_TERMS = 500

        /** In a result, and in all tables of a FROM together. SQLite has the same limit for a result. */
        const val MAX_COLUMNS = 2000

        private val UNSUPPORTED_WINDOW_FUNCTIONS = setOf("first_value", "last_value", "nth_value", "ntile", "percent_rank", "cume_dist")

        /** See [depth]. */
        const val MAX_DEPTH = 100

        /** The position of the last column of the row that [b] uses, or -1. */
        fun lastColumn(b: BExpr): Int = if (b is BColumn) b.index else children(b).maxOfOrNull { lastColumn(it) } ?: -1

        fun containsSubquery(b: BExpr): Boolean = b is BSubquery || children(b).any { containsSubquery(it) }

        fun children(b: BExpr): List<BExpr> = when (b) {
            is BConst, is BColumn, is BParam, is BSlot, is BCapture -> emptyList()
            is BSubquery -> listOfNotNull(b.operand) + b.captures
            is BAggregate -> listOfNotNull(b.arg)
            is BWindow -> b.args + b.partitionBy + b.orderBy.map { it.expr }
            is BIn -> listOf(b.operand) + b.items
            is BNot -> listOf(b.operand)
            is BNeg -> listOf(b.operand)
            is BAnd -> listOf(b.left, b.right)
            is BOr -> listOf(b.left, b.right)
            is BCompare -> listOf(b.left, b.right)
            is BIs -> listOf(b.left, b.right)
            is BIsNull -> listOf(b.operand)
            is BBetween -> listOf(b.operand, b.low, b.high)
            is BLike -> listOfNotNull(b.operand, b.pattern, b.escape)
            is BArith -> listOf(b.left, b.right)
            is BConcat -> listOf(b.left, b.right)
            is BFunc -> b.args
        }

        /** [b] with [f] applied to its operands. */
        private fun mapChildren(b: BExpr, f: (BExpr) -> BExpr): BExpr = when (b) {
            is BConst, is BColumn, is BParam, is BSlot, is BCapture -> b
            is BSubquery -> BSubquery(b.kind, b.operand?.let(f), b.negated, b.query, b.captures.map(f), b.type)
            is BAggregate -> BAggregate(b.fn, b.arg?.let(f), b.distinct, b.type)
            is BWindow -> BWindow(b.fn, b.args.map(f), b.partitionBy.map(f), b.orderBy.map { SortKey(f(it.expr), it.descending) }, b.type)
            is BNot -> BNot(f(b.operand))
            is BNeg -> BNeg(f(b.operand))
            is BAnd -> BAnd(f(b.left), f(b.right))
            is BOr -> BOr(f(b.left), f(b.right))
            is BCompare -> BCompare(b.op, f(b.left), f(b.right))
            is BIs -> BIs(f(b.left), f(b.right), b.negated)
            is BIsNull -> BIsNull(f(b.operand), b.negated)
            is BBetween -> BBetween(f(b.operand), f(b.low), f(b.high), b.negated)
            is BIn -> BIn(f(b.operand), b.items.map(f), b.negated)
            is BLike -> BLike(f(b.operand), f(b.pattern), b.escape?.let(f), b.negated)
            is BArith -> BArith(b.op, f(b.left), f(b.right))
            is BConcat -> BConcat(f(b.left), f(b.right))
            is BFunc -> BFunc(b.fn, b.args.map(f), b.type)
        }

        /** Whether [a] and [b] are the same expression, node for node. */
        fun same(a: BExpr, b: BExpr): Boolean {
            val alike = when (a) {
                is BConst -> b is BConst && a.value == b.value
                is BColumn -> b is BColumn && a.index == b.index
                is BParam -> b is BParam && a.index == b.index
                is BSlot -> b is BSlot && a.index == b.index
                is BCapture -> b is BCapture && a.index == b.index
                // Only one that was written once (and is named by an alias or a number).
                is BSubquery -> b is BSubquery && a.query === b.query
                is BAggregate -> b is BAggregate && a.fn == b.fn && a.distinct == b.distinct
                is BWindow -> b is BWindow && a.fn == b.fn && a.args.size == b.args.size &&
                    a.orderBy.map { it.descending } == b.orderBy.map { it.descending }
                is BNot -> b is BNot
                is BNeg -> b is BNeg
                is BAnd -> b is BAnd
                is BOr -> b is BOr
                is BCompare -> b is BCompare && a.op == b.op
                is BIs -> b is BIs && a.negated == b.negated
                is BIsNull -> b is BIsNull && a.negated == b.negated
                is BBetween -> b is BBetween && a.negated == b.negated
                is BIn -> b is BIn && a.negated == b.negated
                is BLike -> b is BLike && a.negated == b.negated
                is BArith -> b is BArith && a.op == b.op
                is BConcat -> b is BConcat
                is BFunc -> b is BFunc && a.fn == b.fn
            }
            if (!alike) return false
            val x = children(a)
            val y = children(b)
            return x.size == y.size && x.indices.all { same(x[it], y[it]) }
        }
    }
}
