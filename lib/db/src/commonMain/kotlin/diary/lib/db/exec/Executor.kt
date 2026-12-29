package diary.lib.db.exec

import diary.lib.db.ConstraintException
import diary.lib.db.ConstraintKind
import diary.lib.db.DatabaseOptions
import diary.lib.db.DbCorruptException
import diary.lib.db.DbException
import diary.lib.db.SqlExecutionException
import diary.lib.db.SqlSemanticException
import diary.lib.db.SqlValue
import diary.lib.db.catalog.Catalog
import diary.lib.db.catalog.Column
import diary.lib.db.catalog.ForeignKey
import diary.lib.db.catalog.Index
import diary.lib.db.catalog.Table
import diary.lib.db.catalog.norm
import diary.lib.db.plan.Access
import diary.lib.db.plan.AggregateFn
import diary.lib.db.plan.BAggregate
import diary.lib.db.plan.BExpr
import diary.lib.db.plan.Binder
import diary.lib.db.plan.BoundDelete
import diary.lib.db.plan.BoundSelect
import diary.lib.db.plan.Combined
import diary.lib.db.plan.BoundInsert
import diary.lib.db.plan.BoundUpdate
import diary.lib.db.plan.Grouping
import diary.lib.db.plan.OutputColumn
import diary.lib.db.plan.Planner
import diary.lib.db.plan.PreviousRow
import diary.lib.db.plan.QueryPlan
import diary.lib.db.plan.QueryResult
import diary.lib.db.plan.Recursive
import diary.lib.db.plan.Step
import diary.lib.db.plan.StoredTable
import diary.lib.db.plan.WindowFn
import diary.lib.db.plan.WindowPass
import diary.lib.db.plan.WritePlan
import diary.lib.db.sql.AddColumn
import diary.lib.db.sql.CreateIndex
import diary.lib.db.sql.SetOp
import diary.lib.db.sql.CreateTable
import diary.lib.db.sql.DropIndex
import diary.lib.db.sql.DropTable
import diary.lib.db.sql.SqlFormatter
import diary.lib.db.storage.Key
import diary.lib.db.storage.Row
import diary.lib.db.storage.StorageEngine
import diary.lib.db.storage.WriteTransaction
import diary.lib.db.storage.TreeSource

/** The outcome of a write: rows inserted, updated or deleted (not counting cascades), and the last new rowid. */
class WriteResult(val rowsAffected: Long, val lastInsertRowid: Long?, val returned: List<Row>?)

private fun rowKey(rowid: Long): Key = listOf(SqlValue.Int(rowid))

// Keys come from the files, which may be damaged behind right checksums.
private fun rowidOf(key: Key): Long = (key.lastOrNull() as? SqlValue.Int)?.value ?: throw DbCorruptException("a stored key has no rowid")

private fun keyColumn(key: Key, i: Int): SqlValue = key.getOrNull(i) ?: throw DbCorruptException("a stored key has too few columns")

/**
 * Runs plans against storage (PLAN.md 2.3, iterator style: rows are produced lazily, so LIMIT
 * stops the scan). Writes keep every index in step with the table and enforce NOT NULL, CHECK,
 * UNIQUE / PRIMARY KEY and FOREIGN KEY (with ON DELETE CASCADE) row by row.
 */
class Executor(private val options: DatabaseOptions = DatabaseOptions(), private val catalogOf: (TreeSource) -> Catalog) {

    // --- reading ---

    fun defaults(table: Table, catalog: Catalog): List<SqlValue> {
        table.defaultValues?.let { return it }
        val binder = Binder(catalog, 0)
        val ev = Eval(emptyList())
        val values = table.columns.map { c -> c.default?.let { ev.eval(binder.bindDefault(it, c.type, c.name), null) } ?: SqlValue.Null }
        table.defaultValues = values
        return values
    }

    private fun checks(table: Table, catalog: Catalog): List<BExpr> {
        table.boundChecks?.let { return it }
        val binder = Binder(catalog, 0)
        val bound = table.checks.map { binder.bindCheck(it.expr, table) }
        table.boundChecks = bound
        return bound
    }

    private fun pad(table: Table, row: Row, catalog: Catalog): Row =
        if (row.size >= table.columns.size) row else table.pad(row) { defaults(table, catalog)[it.position] }

    /** Rows of [a]'s range as (rowid, full row). In a join, the range may depend on [outer], the row of the tables before. */
    fun scan(src: TreeSource, a: Access, ev: Eval, catalog: Catalog, outer: Row? = null): Sequence<Pair<Long, Row>> {
        val eq = a.eq.map { ev.eval(it, outer) }
        val lo = a.lower?.let { ev.eval(it.expr, outer) }
        val hi = a.upper?.let { ev.eval(it.expr, outer) }
        // A NULL key value can match nothing: "col = NULL" and "col > NULL" are never true.
        if (eq.any { it.isNull } || lo?.isNull == true || hi?.isNull == true) return emptySequence()
        val dirs = a.descending
        val hasRange = a.lower != null || a.upper != null
        val locate: ((Key) -> Int)? = if (a.isFullScan) null else { k ->
            var result = 0
            for (i in eq.indices) {
                val c = keyColumn(k, i).compareTo(eq[i])
                if (c != 0) { result = if (dirs.getOrElse(i) { false }) -c else c; break }
            }
            if (result == 0 && hasRange) {
                val v = keyColumn(k, eq.size)
                val pos = when {
                    v.isNull -> -1
                    lo != null && v.compareTo(lo).let { it < 0 || (it == 0 && !a.lower.inclusive) } -> -1
                    hi != null && v.compareTo(hi).let { it > 0 || (it == 0 && !a.upper.inclusive) } -> 1
                    else -> 0
                }
                result = if (dirs.getOrElse(eq.size) { false }) -pos else pos
            }
            result
        }
        val table = a.table
        val tableTree = src.tree(table.treeId)
        return if (a.index == null) {
            tableTree.range(locate, a.reverse).asSequence().map { rowidOf(it.key) to pad(table, it.value, catalog) }
        } else {
            src.tree(a.index.treeId).range(locate, a.reverse).asSequence().map {
                val rowid = rowidOf(it.key)
                val row = tableTree[rowKey(rowid)] ?: throw diary.lib.db.DbCorruptException("index ${a.index.name} points at a missing row")
                rowid to pad(table, row, catalog)
            }
        }
    }

    /** The evaluator for one run of a statement on [src]. */
    fun evaluator(src: TreeSource, params: List<SqlValue>) = Eval(params, subqueries = Eval.Subqueries { plan, ev -> select(src, plan, ev) })

    /** Reads the table of [s] for a row of the tables before it; [first] if there are none. */
    private fun reader(src: TreeSource, s: Step, first: Boolean, ev: Eval, catalog: Catalog): (Row) -> Sequence<Row> =
        when (val source = s.table.source) {
            is StoredTable -> { outer -> scan(src, s.access!!, ev, catalog, outer).map { it.second } }
            is QueryResult -> ev.rowsOf(source, again = !first || source.readers > 1).let { rows -> { rows() } }
            // A sort or a group is computed as soon as the query is set up: not before its turn.
            is Combined -> { _ -> Sequence { combine(source) { Sequence { select(src, it.plan, ev).iterator() } }.iterator() } }
            is Recursive -> { _ -> recurse(source) { q, previous -> select(src, q.plan, if (previous == null) ev else ev.withPrevious(previous)) } }
            is PreviousRow -> { _ -> sequenceOf(ev.previous!!) }
        }

    /**
     * The rows of [r], as they are found. Rows wait in a queue for their turn, so the calls do not nest
     * however long the recursion is. Nothing else could stop one that has no end: hence the limits.
     */
    private fun recurse(r: Recursive, run: (BoundSelect, Row?) -> Sequence<Row>): Sequence<Row> = sequence {
        val waiting = ArrayDeque<Row>()
        val seen = if (r.op == SetOp.UNION) HashSet<Row>() else null
        var count = 0
        var text = 0L
        var rows = run(r.first, null)
        while (true) {
            for (row in rows) {
                if (seen?.add(row) == false) continue
                if (++count > options.maxRecursiveRows) throw SqlExecutionException("a recursive query returned more than ${options.maxRecursiveRows} rows; does it end?")
                for (v in row) text += when (v) { is SqlValue.Text -> v.value.length; is SqlValue.Blob -> v.size; else -> 0 }
                if (text > options.maxRecursiveText) throw SqlExecutionException("the rows of a recursive query have more than ${options.maxRecursiveText} characters; does it end?")
                waiting.addLast(row)
                yield(row)
            }
            rows = run(r.next, waiting.removeFirstOrNull() ?: break)
        }
    }

    /**
     * The rows of [c], from left to right. The queries of UNION and UNION ALL are only run when their
     * turn comes. It stays a flat list of parts however many there are, so that the calls do not nest.
     */
    private fun combine(c: Combined, run: (BoundSelect) -> Sequence<Row>): Sequence<Row> {
        // The result so far: the first [distinct] parts without equal rows, then the others as they are.
        var parts = arrayListOf(run(c.first))
        var distinct = 0
        fun result(): Sequence<Row> {
            val (once, rest) = parts.take(distinct) to parts.drop(distinct)
            return (if (once.isEmpty()) emptySequence() else once.asSequence().flatten().distinct()) + rest.asSequence().flatten()
        }
        for (t in c.terms) {
            val rows = run(t.query)
            when (t.op) {
                SetOp.UNION_ALL -> parts.add(rows)
                SetOp.UNION -> { parts.add(rows); distinct = parts.size }
                SetOp.INTERSECT, SetOp.EXCEPT -> {
                    val left = result().toCollection(LinkedHashSet())
                    if (t.op == SetOp.EXCEPT) for (r in rows) left.remove(r)
                    else {
                        val both = rows.filterTo(HashSet()) { it in left }
                        left.retainAll(both)
                    }
                    parts = arrayListOf(left.asSequence())
                    // Already without equal rows.
                    distinct = 0
                }
            }
        }
        return result()
    }

    /** [outer] joined with the rows of [s] that go with it. */
    private fun join(s: Step, read: (Row) -> Sequence<Row>, outer: Row, ev: Eval): Sequence<Row> {
        var rows = read(outer).map { r -> if (outer.isEmpty()) r else outer + r }
        if (s.leftJoin) {
            rows = rows.filter { r -> s.on.all { ev.isTrue(it, r) } }
                .ifEmpty { sequenceOf(outer + List(s.table.source.columns.size) { SqlValue.Null }) }
        }
        return if (s.filters.isEmpty()) rows else rows.filter { r -> s.filters.all { ev.isTrue(it, r) } }
    }

    fun select(src: TreeSource, plan: QueryPlan, ev: Eval): Sequence<Row> {
        val catalog = catalogOf(src)
        var rows: Sequence<Row> = sequenceOf(emptyList())
        for ((i, s) in plan.steps.withIndex()) {
            val read = reader(src, s, i == 0, ev, catalog)
            rows = rows.flatMap { join(s, read, it, ev) }
        }
        plan.filter?.let { f -> rows = rows.filter { ev.isTrue(f, it) } }
        plan.group?.let { g ->
            // COUNT(*) alone does not need the rows, which may be long and on pages of their own.
            val only = plan.steps.singleOrNull()?.takeIf { it.filters.isEmpty() }?.access?.takeIf { it.isFullScan }
            val countOnly = only != null && g.keys.isEmpty() && g.aggregates.all { it.fn == AggregateFn.COUNT && it.arg == null }
            val groups = when {
                countOnly -> SqlValue.Int(src.tree(only.table.treeId).count()).let { n -> listOf(g.aggregates.map { n }) }
                else -> groups(rows, g, plan.firstValueOnly, ev)
            }
            rows = groups.asSequence().let { all -> if (g.having == null) all else all.filter { ev.isTrue(g.having, it) } }
        }
        if (plan.windows.isNotEmpty()) rows = windows(rows.toList(), plan.windows, ev).asSequence()
        plan.sort?.let { keys ->
            val all = rows.map { r -> r to keys.map { k -> ev.eval(k.expr, r) } }.toMutableList()
            all.sortWith { a, b ->
                var c = 0
                for (i in keys.indices) {
                    c = a.second[i].compareTo(b.second[i])
                    if (keys[i].descending) c = -c
                    if (c != 0) break
                }
                c
            }
            rows = all.asSequence().map { it.first }
        }
        fun output(r: Row): Row = plan.outputs.map { ev.eval(it.expr, r) }
        // LIMIT counts the rows that are left after DISTINCT.
        return if (plan.distinct) limit(rows.map(::output).distinct(), plan, ev) else limit(rows, plan, ev).map(::output)
    }

    /** One aggregate of one group, as the rows come in. NULLs are left out, except by COUNT(*). */
    private class Accumulator(private val a: BAggregate, private val ev: Eval) {
        private var count = 0L
        private var value: SqlValue = SqlValue.Null
        private val seen = if (a.distinct) HashSet<SqlValue>() else null
        val hasValue get() = !value.isNull

        fun add(row: Row) {
            if (a.arg == null) { count++; return }
            val v = ev.eval(a.arg, row)
            if (v.isNull || seen?.add(v) == false) return
            when (a.fn) {
                AggregateFn.COUNT -> count++
                AggregateFn.SUM -> value = if (value.isNull) v else SqlValue.Int(ev.add((value as SqlValue.Int).value, (v as SqlValue.Int).value))
                AggregateFn.MIN -> if (value.isNull || v < value) value = v
                AggregateFn.MAX -> if (value.isNull || v > value) value = v
            }
        }

        fun result(): SqlValue = if (a.fn == AggregateFn.COUNT) SqlValue.Int(count) else value
    }

    /** The rows of the groups of [g], in the order of their keys. Only the keys and the running results are kept in memory. */
    private fun groups(rows: Sequence<Row>, g: Grouping, firstValueOnly: Boolean, ev: Eval): List<Row> {
        fun start() = g.aggregates.map { Accumulator(it, ev) }
        if (g.keys.isEmpty()) {
            val all = start()
            for (r in rows) {
                for (a in all) a.add(r)
                if (firstValueOnly && all[0].hasValue) break
            }
            return listOf(all.map { it.result() })
        }
        val byKey = LinkedHashMap<Row, List<Accumulator>>()
        for (r in rows) for (a in byKey.getOrPut(g.keys.map { ev.eval(it, r) }, ::start)) a.add(r)
        return byKey.entries.sortedWith { a, b ->
            g.keys.indices.firstNotNullOfOrNull { i -> a.key[i].compareTo(b.key[i]).takeIf { it != 0 } } ?: 0
        }.map { (key, results) -> key + results.map { it.result() } }
    }

    /** [rows], in their order, each with the values of the window functions behind its columns. */
    private fun windows(rows: List<Row>, passes: List<WindowPass>, ev: Eval): List<Row> {
        val values = List(rows.size) { MutableList<SqlValue>(passes.sumOf { it.functions.size }) { SqlValue.Null } }
        for (pass in passes) {
            val partitions = pass.partitionBy.size
            val keys = rows.map { r -> pass.partitionBy.map { ev.eval(it, r) } + pass.orderBy.map { ev.eval(it.expr, r) } }
            /** How [a] and [b] compare by the keys in [which]; 0 if they are equal in all. */
            fun compare(a: Int, b: Int, which: IntRange): Int {
                for (k in which) {
                    val c = keys[a][k].compareTo(keys[b][k])
                    if (c != 0) return if (k >= partitions && pass.orderBy[k - partitions].descending) -c else c
                }
                return 0
            }
            val all = 0 until partitions + pass.orderBy.size
            val sorted = rows.indices.sortedWith { a, b -> compare(a, b, all) }
            var from = 0
            while (from < sorted.size) {
                var to = from + 1
                while (to < sorted.size && compare(sorted[from], sorted[to], 0 until partitions) == 0) to++
                partition(sorted.subList(from, to), rows, values, pass, ev) { a, b -> compare(a, b, all) == 0 }
                from = to
            }
        }
        return rows.mapIndexed { i, r -> r + values[i] }
    }

    /** The values for one partition: [at] are the positions of its rows, in the order of the window. */
    private fun partition(at: List<Int>, rows: List<Row>, values: List<MutableList<SqlValue>>, pass: WindowPass, ev: Eval, peers: (Int, Int) -> Boolean) {
        val aggregates = pass.functions.mapNotNull { (slot, f) -> f.fn.aggregate?.let { slot to Accumulator(BAggregate(it, f.args.firstOrNull(), false, f.type), ev) } }
        var rank = 0L
        var first = 0
        while (first < at.size) {
            // Rows that are equal in the window's order get the same rank and, from an aggregate, the same result.
            var end = first + 1
            while (end < at.size && peers(at[first], at[end])) end++
            rank++
            for ((_, a) in aggregates) for (i in first until end) a.add(rows[at[i]])
            for ((slot, a) in aggregates) a.result().let { v -> for (i in first until end) values[at[i]][slot] = v }
            for ((slot, f) in pass.functions) if (f.fn.aggregate == null) for (i in first until end) {
                values[at[i]][slot] = when (f.fn) {
                    WindowFn.ROW_NUMBER -> SqlValue.Int(i + 1L)
                    WindowFn.RANK -> SqlValue.Int(first + 1L)
                    WindowFn.DENSE_RANK -> SqlValue.Int(rank)
                    else -> {
                        val n = if (f.args.size < 2) 1L else (ev.eval(f.args[1], rows[at[i]]) as? SqlValue.Int)?.value
                        // Any longer step leaves the partition, and could overflow.
                        val step = n?.takeIf { it in -at.size.toLong()..at.size.toLong() }?.toInt()
                        val other = step?.let { at.getOrNull(if (f.fn == WindowFn.LAG) i - it else i + it) }
                        if (other != null) ev.eval(f.args[0], rows[other]) else f.args.getOrNull(2)?.let { ev.eval(it, rows[at[i]]) } ?: SqlValue.Null
                    }
                }
            }
            first = end
        }
    }

    private fun limit(rows: Sequence<Row>, plan: QueryPlan, ev: Eval): Sequence<Row> {
        var out = rows
        // As in SQLite: a negative LIMIT means no limit, a negative OFFSET means none.
        val offset = plan.offset?.let { (ev.eval(it, null) as? SqlValue.Int)?.value } ?: 0
        val limit = plan.limit?.let { e ->
            when (val v = ev.eval(e, null)) {
                SqlValue.Null -> throw SqlExecutionException("LIMIT must not be NULL")
                else -> (v as SqlValue.Int).value
            }
        }
        if (plan.offset != null && ev.eval(plan.offset, null).isNull) throw SqlExecutionException("OFFSET must not be NULL")
        if (offset > 0) out = out.drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        if (limit != null && limit >= 0) out = out.take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        return out
    }

    // --- writing: rows ---

    private fun fail(kind: ConstraintKind, msg: String): Nothing = throw ConstraintException(kind, msg)

    private fun checkText(v: SqlValue) {
        if (v !is SqlValue.Text) return
        val s = v.value
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) { i += 2; continue }
            if (c.isSurrogate()) throw SqlExecutionException("text contains an unpaired surrogate (not valid Unicode)")
            i++
        }
    }

    /** NOT NULL, valid text and CHECK. */
    private fun checkRow(table: Table, row: Row, catalog: Catalog, ev: Eval) {
        for (c in table.columns) {
            val v = row[c.position]
            if (c.notNull && v.isNull) fail(ConstraintKind.NOT_NULL, "NOT NULL constraint failed: ${table.name}.${c.name}")
            checkText(v)
        }
        for ((i, ch) in checks(table, catalog).withIndex()) {
            // NULL passes a CHECK; only FALSE fails it.
            if (ev.eval(ch, row) == SqlValue.FALSE) fail(ConstraintKind.CHECK, "CHECK constraint failed: ${table.checks[i].text}")
        }
    }

    private fun indexKey(idx: Index, row: Row, rowid: Long): Key = idx.columns.map { row[it] } + SqlValue.Int(rowid)

    /** Rowids in [idx] whose leading key values equal [values]. */
    private fun indexMatches(src: TreeSource, idx: Index, values: List<SqlValue>): Sequence<Long> {
        val dirs = idx.descending
        return src.tree(idx.treeId).range({ k ->
            var r = 0
            for (i in values.indices) {
                val c = keyColumn(k, i).compareTo(values[i])
                if (c != 0) { r = if (dirs.getOrElse(i) { false }) -c else c; break }
            }
            r
        }, false).asSequence().map { rowidOf(it.key) }
    }

    private fun uniqueKind(table: Table, idx: Index?) =
        if (idx == null || (idx.automatic && idx.columns == table.primaryKey)) ConstraintKind.PRIMARY_KEY else ConstraintKind.UNIQUE

    private fun uniqueFailure(table: Table, idx: Index?): Nothing {
        val cols = idx?.columns ?: listOfNotNull(table.rowidColumn)
        val names = if (cols.isEmpty()) "${table.name}.rowid" else cols.joinToString(", ") { "${table.name}.${table.columns[it].name}" }
        fail(uniqueKind(table, idx), "UNIQUE constraint failed: $names")
    }

    private fun checkUnique(w: WriteTransaction, table: Table, row: Row, rowid: Long) {
        for (idx in table.indexes) {
            if (!idx.unique) continue
            val values = idx.columns.map { row[it] }
            // NULLs are distinct from each other in UNIQUE (SQL standard and SQLite).
            if (values.any { it.isNull }) continue
            if (indexMatches(w, idx, values).any { it != rowid }) uniqueFailure(table, idx)
        }
    }

    /** Parent key column positions of [fk] in [parent]. Validated at CREATE TABLE. */
    private fun parentColumns(fk: ForeignKey, parent: Table): List<Int> =
        fk.parentColumns?.map { parent.column(it)?.position ?: throw SqlSemanticException("foreign key mismatch: no column $it in ${parent.name}") }
            ?: parent.primaryKey.ifEmpty { throw SqlSemanticException("foreign key mismatch: ${parent.name} has no primary key") }

    /** Rows of [table] whose [cols] equal [values]: through the rowid, an index with those leading columns, or a scan. */
    private fun rowsWhere(w: WriteTransaction, table: Table, cols: List<Int>, values: List<SqlValue>, catalog: Catalog): List<Pair<Long, Row>> {
        val tree = w.tree(table.treeId)
        if (cols.size == 1 && cols[0] == table.rowidColumn) {
            val id = (values[0] as SqlValue.Int).value
            return listOfNotNull(tree[rowKey(id)]?.let { id to pad(table, it, catalog) })
        }
        val idx = table.indexes.firstOrNull { it.columns.size >= cols.size && it.columns.take(cols.size).toSet() == cols.toSet() }
        if (idx != null) {
            val ordered = idx.columns.take(cols.size).map { c -> values[cols.indexOf(c)] }
            return indexMatches(w, idx, ordered).toList().map { id -> id to pad(table, tree[rowKey(id)] ?: throw DbCorruptException("index ${idx.name} points at a missing row"), catalog) }
        }
        return tree.asSequence().map { rowidOf(it.key) to pad(table, it.value, catalog) }
            .filter { (_, r) -> cols.indices.all { i -> r[cols[i]].compareTo(values[i]) == 0 } }.toList()
    }

    private fun checkParents(w: WriteTransaction, table: Table, row: Row, catalog: Catalog, only: ((ForeignKey) -> Boolean)? = null) {
        for (fk in table.foreignKeys) {
            if (only != null && !only(fk)) continue
            val values = fk.columns.map { row[it] }
            if (values.any { it.isNull }) continue
            val parent = catalog.table(fk.parentTable) ?: fail(ConstraintKind.FOREIGN_KEY, "FOREIGN KEY constraint failed")
            if (rowsWhere(w, parent, parentColumns(fk, parent), values, catalog).isEmpty()) {
                fail(ConstraintKind.FOREIGN_KEY, "FOREIGN KEY constraint failed")
            }
        }
    }

    private fun newRowid(w: WriteTransaction, table: Table): Long {
        val tree = w.tree(table.treeId)
        val last = tree.lastEntryOrNull()?.let { rowidOf(it.key) } ?: 0
        val base = if (table.autoincrement) maxOf(last, tree.counter) else last
        if (base == Long.MAX_VALUE) throw SqlExecutionException("no more rowids available in ${table.name}")
        return base + 1
    }

    fun insertRow(w: WriteTransaction, table: Table, values: MutableList<SqlValue>, catalog: Catalog, ev: Eval): Long {
        val rc = table.rowidColumn
        val rowid = if (rc != null && !values[rc].isNull) (values[rc] as SqlValue.Int).value else newRowid(w, table)
        if (rc != null) values[rc] = SqlValue.Int(rowid)
        checkRow(table, values, catalog, ev)
        val tree = w.tree(table.treeId)
        if (tree.containsKey(rowKey(rowid))) uniqueFailure(table, null)
        checkUnique(w, table, values, rowid)
        checkParents(w, table, values, catalog)
        w.put(table.treeId, rowKey(rowid), values.toList())
        for (idx in table.indexes) w.put(idx.treeId, indexKey(idx, values, rowid), emptyList())
        if (table.autoincrement && rowid > tree.counter) w.setCounter(table.treeId, rowid)
        return rowid
    }

    private fun deleteRow(w: WriteTransaction, table: Table, rowid: Long, row: Row, catalog: Catalog) {
        if (!w.tree(table.treeId).containsKey(rowKey(rowid))) return
        w.delete(table.treeId, rowKey(rowid))
        for (idx in table.indexes) w.delete(idx.treeId, indexKey(idx, row, rowid))
        for ((child, fk) in catalog.referencing(table)) {
            val key = parentColumns(fk, table).map { row[it] }
            if (key.any { it.isNull }) continue
            val kids = rowsWhere(w, child, fk.columns, key, catalog)
            if (kids.isEmpty()) continue
            if (fk.onDelete != diary.lib.db.sql.OnDelete.CASCADE) fail(ConstraintKind.FOREIGN_KEY, "FOREIGN KEY constraint failed")
            for ((kidId, kidRow) in kids) deleteRow(w, child, kidId, kidRow, catalog)
        }
    }

    private fun updateRow(w: WriteTransaction, table: Table, oldId: Long, old: Row, new: MutableList<SqlValue>, catalog: Catalog, ev: Eval) {
        val rc = table.rowidColumn
        checkRow(table, new, catalog, ev)
        val newId = if (rc != null) (new[rc] as SqlValue.Int).value else oldId
        if (newId != oldId && w.tree(table.treeId).containsKey(rowKey(newId))) uniqueFailure(table, null)
        for (idx in table.indexes) {
            if (!idx.unique || idx.columns.all { old[it].compareTo(new[it]) == 0 }) continue
            val values = idx.columns.map { new[it] }
            if (values.any { it.isNull }) continue
            if (indexMatches(w, idx, values).any { it != oldId }) uniqueFailure(table, idx)
        }
        checkParents(w, table, new, catalog) { fk -> fk.columns.any { old[it].compareTo(new[it]) != 0 } }
        // A changed parent key must not leave children behind (there are no ON UPDATE actions).
        for ((child, fk) in catalog.referencing(table)) {
            val cols = parentColumns(fk, table)
            if (cols.all { old[it].compareTo(new[it]) == 0 }) continue
            val key = cols.map { old[it] }
            if (key.any { it.isNull }) continue
            val kids = rowsWhere(w, child, fk.columns, key, catalog).filter { !(child === table && it.first == oldId) }
            if (kids.isNotEmpty()) fail(ConstraintKind.FOREIGN_KEY, "FOREIGN KEY constraint failed")
        }
        if (newId != oldId) w.delete(table.treeId, rowKey(oldId))
        w.put(table.treeId, rowKey(newId), new.toList())
        for (idx in table.indexes) {
            val ok = indexKey(idx, old, oldId)
            val nk = indexKey(idx, new, newId)
            if (ok != nk) {
                w.delete(idx.treeId, ok)
                w.put(idx.treeId, nk, emptyList())
            }
        }
        if (table.autoincrement && newId > w.tree(table.treeId).counter) w.setCounter(table.treeId, newId)
    }

    // --- writing: statements ---
    //
    // A statement reads the data as it was at its start. So whatever reads tables (the rows to
    // change, subqueries, the query of INSERT … SELECT) is done before the first change.

    private fun project(outputs: List<OutputColumn>?, row: Row, ev: Eval): Row? = outputs?.map { ev.eval(it.expr, row) }

    fun insert(w: WriteTransaction, s: BoundInsert, ev: Eval): WriteResult {
        val catalog = catalogOf(w)
        val defaults = defaults(s.table, catalog)
        var last: Long? = null
        val returned = if (s.returning != null) ArrayList<Row>() else null
        var count = 0L
        val rows = if (s.query != null) {
            select(w, s.query.plan, ev).map { out -> defaults.toMutableList().also { for ((i, c) in s.targets.withIndex()) it[c] = out[i] } }.toList().asSequence()
        } else {
            val each = s.rows.asSequence().map { exprs -> exprs.mapIndexedTo(ArrayList(exprs.size)) { i, e -> if (e == null) defaults[i] else ev.eval(e, null) } }
            if (s.rows.any { row -> row.any { it != null && Binder.containsSubquery(it) } }) each.toList().asSequence() else each
        }
        for (values in rows) {
            count++
            last = insertRow(w, s.table, values, catalog, ev)
            project(s.returning, values, ev)?.let { returned!! += it }
        }
        return WriteResult(count, last, returned)
    }

    /** All of them, before the first is written. */
    private fun targets(w: WriteTransaction, p: WritePlan, ev: Eval, catalog: Catalog): List<Pair<Long, Row>> =
        scan(w, p.access, ev, catalog).filter { (_, r) -> p.filters.all { ev.isTrue(it, r) } }.toList()

    fun update(w: WriteTransaction, s: BoundUpdate, ev: Eval): WriteResult {
        val catalog = catalogOf(w)
        val targets = targets(w, Planner.planWrite(s.table, s.filter), ev, catalog)
        val returned = if (s.returning != null) ArrayList<Row>() else null
        val each = targets.asSequence().map { (_, old) -> old.toMutableList().also { for ((col, e) in s.assignments) it[col] = ev.eval(e, old) } }
        val rows = if (s.assignments.values.any { Binder.containsSubquery(it) }) each.toList().asSequence() else each
        for ((target, new) in targets.asSequence().zip(rows)) {
            val (id, old) = target
            updateRow(w, s.table, id, old, new, catalog, ev)
            project(s.returning, new, ev)?.let { returned!! += it }
        }
        return WriteResult(targets.size.toLong(), null, returned)
    }

    fun delete(w: WriteTransaction, s: BoundDelete, ev: Eval): WriteResult {
        val catalog = catalogOf(w)
        val targets = targets(w, Planner.planWrite(s.table, s.filter), ev, catalog)
        val returned = if (s.returning != null) ArrayList<Row>() else null
        for ((id, row) in targets) {
            deleteRow(w, s.table, id, row, catalog)
            project(s.returning, row, ev)?.let { returned!! += it }
        }
        return WriteResult(targets.size.toLong(), null, returned)
    }

    // --- DDL ---

    private fun semantic(msg: String): Nothing = throw SqlSemanticException(msg)

    private fun checkNewName(catalog: Catalog, name: String) {
        if (norm(name).startsWith(Catalog.RESERVED_PREFIX)) semantic("object name reserved for internal use: $name")
        catalog.table(name)?.let { semantic("table ${it.name} already exists") }
        catalog.index(name)?.let { semantic("index ${it.name} already exists") }
    }

    private fun schemaRows(w: WriteTransaction): List<Pair<Key, Row>> = w.tree(StorageEngine.SCHEMA_TREE).map { it.key to it.value }

    private fun addSchemaRow(w: WriteTransaction, type: String, name: String, table: String, tree: Int, sql: String?) {
        val last = w.tree(StorageEngine.SCHEMA_TREE).lastEntryOrNull()?.let { rowidOf(it.key) } ?: 0
        w.put(
            StorageEngine.SCHEMA_TREE,
            rowKey(last + 1),
            listOf(SqlValue.Text(type), SqlValue.Text(name), SqlValue.Text(table), SqlValue.Int(tree.toLong()), sql?.let { SqlValue.Text(it) } ?: SqlValue.Null),
        )
    }

    /**
     * Checks a schema read from a file as each table was checked when it was made: a table that no
     * longer passes (a foreign key to a missing column, say) can only come from damage.
     */
    fun checkStoredSchema(catalog: Catalog) {
        for (t in catalog.allTables()) {
            if (t.system) continue
            try {
                validateTable(t, catalog)
            } catch (e: DbCorruptException) {
                throw e
            } catch (e: DbException) {
                throw DbCorruptException("bad schema in the database file: ${e.message}")
            }
        }
    }

    /** Checks defaults, CHECKs and foreign keys of a new table definition against the schema. */
    private fun validateTable(table: Table, catalog: Catalog) {
        val binder = Binder(catalog, 0)
        for (c in table.columns) c.default?.let { binder.bindDefault(it, c.type, c.name) }
        for (ch in table.checks) binder.bindCheck(ch.expr, table)
        for (fk in table.foreignKeys) {
            val parent = if (norm(fk.parentTable) == norm(table.name)) table else catalog.table(fk.parentTable)
                ?: semantic("foreign key on ${table.name} references a missing table: ${fk.parentTable}")
            if (parent.system) semantic("foreign keys cannot reference ${parent.name}")
            val cols = parentColumns(fk, parent)
            if (cols.size != fk.columns.size) semantic("foreign key on ${table.name} has ${fk.columns.size} columns but the key of ${parent.name} has ${cols.size}")
            val isKey = (cols.size == 1 && cols[0] == parent.rowidColumn) || cols.toSet() == parent.primaryKey.toSet() ||
                Catalog.uniqueConstraints(parent).any { it.toSet() == cols.toSet() } ||
                parent.indexes.any { it.unique && it.columns.toSet() == cols.toSet() }
            if (!isKey) semantic("foreign key on ${table.name} must reference a PRIMARY KEY or UNIQUE column set of ${parent.name}")
            for ((i, c) in fk.columns.withIndex()) {
                val ct = table.columns[c].type
                val pt = parent.columns[cols[i]].type
                if (ct != pt) semantic("foreign key column ${table.columns[c].name} is $ct but ${parent.name}.${parent.columns[cols[i]].name} is $pt")
            }
        }
    }

    /** Returns false when IF NOT EXISTS skipped it. */
    fun createTable(w: WriteTransaction, def: CreateTable): Boolean {
        val catalog = catalogOf(w)
        if (def.ifNotExists && catalog.table(def.name) != null) return false
        checkNewName(catalog, def.name)
        val treeId = w.nextTreeId()
        val table = Catalog.buildTable(def, treeId)
        validateTable(table, catalog)
        w.createTree(treeId, emptyList())
        addSchemaRow(w, "table", def.name, def.name, treeId, SqlFormatter.createTable(def))
        for ((i, cols) in Catalog.uniqueConstraints(table).withIndex()) {
            val id = w.nextTreeId()
            w.createTree(id, cols.map { false })
            addSchemaRow(w, "index", Catalog.autoIndexName(def.name, i + 1), def.name, id, null)
        }
        return true
    }

    fun createIndex(w: WriteTransaction, def: CreateIndex): Boolean {
        val catalog = catalogOf(w)
        if (def.ifNotExists && catalog.index(def.name) != null) return false
        checkNewName(catalog, def.name)
        val table = catalog.table(def.table) ?: semantic("no such table: ${def.table}")
        if (table.system) semantic("cannot index ${table.name}")
        val cols = def.columns.map { c -> table.column(c.name)?.position ?: semantic("no such column: ${c.name}") }
        if (cols.toSet().size != cols.size) semantic("a column is indexed more than once")
        val treeId = w.nextTreeId()
        val dirs = def.columns.map { it.descending }
        w.createTree(treeId, dirs)
        val idx = Index(def.name, table.name, treeId, cols, dirs, def.unique, automatic = false)
        val tableTree = w.tree(table.treeId)
        for (e in tableTree) {
            val row = pad(table, e.value, catalog)
            val rowid = rowidOf(e.key)
            if (def.unique) {
                val values = cols.map { row[it] }
                if (values.none { it.isNull } && indexMatches(w, idx, values).any()) uniqueFailure(table, idx)
            }
            w.put(treeId, indexKey(idx, row, rowid), emptyList())
        }
        addSchemaRow(w, "index", def.name, table.name, treeId, SqlFormatter.createIndex(def))
        return true
    }

    fun dropTable(w: WriteTransaction, def: DropTable): Boolean {
        val catalog = catalogOf(w)
        val table = catalog.table(def.name) ?: if (def.ifExists) return false else semantic("no such table: ${def.name}")
        if (table.system) semantic("table ${table.name} may not be dropped")
        catalog.referencing(table).firstOrNull { it.first !== table }?.let { (child, _) ->
            semantic("cannot drop table ${table.name}: table ${child.name} references it")
        }
        w.dropTree(table.treeId)
        for (idx in table.indexes) w.dropTree(idx.treeId)
        for ((key, row) in schemaRows(w)) {
            if (norm((row[2] as SqlValue.Text).value) == norm(table.name)) w.delete(StorageEngine.SCHEMA_TREE, key)
        }
        return true
    }

    fun dropIndex(w: WriteTransaction, def: DropIndex): Boolean {
        val catalog = catalogOf(w)
        val idx = catalog.index(def.name) ?: if (def.ifExists) return false else semantic("no such index: ${def.name}")
        if (idx.automatic) semantic("index ${idx.name} belongs to a PRIMARY KEY or UNIQUE constraint and cannot be dropped")
        w.dropTree(idx.treeId)
        for ((key, row) in schemaRows(w)) {
            if (row[0] == SqlValue.Text("index") && norm((row[1] as SqlValue.Text).value) == norm(idx.name)) w.delete(StorageEngine.SCHEMA_TREE, key)
        }
        return true
    }

    fun addColumn(w: WriteTransaction, s: AddColumn) {
        val catalog = catalogOf(w)
        val table = catalog.table(s.table) ?: semantic("no such table: ${s.table}")
        if (table.system) semantic("table ${table.name} may not be modified")
        val c = s.column.constraints
        if (c.primaryKey) semantic("cannot add a PRIMARY KEY column")
        if (c.unique) semantic("cannot add a UNIQUE column")
        val newDef = Catalog.withColumn(table.definition, s.column)
        val newTable = Catalog.buildTable(newDef, table.treeId)
        newTable.indexes = table.indexes
        validateTable(newTable, catalog)
        val col: Column = newTable.columns.last()
        val default = defaults(newTable, catalog).last()
        if (col.notNull && default.isNull) semantic("cannot add a NOT NULL column with default value NULL")
        if (c.references != null && !default.isNull) semantic("cannot add a REFERENCES column with a non-NULL default value")
        // Existing rows get the default; they must satisfy the new column's CHECKs.
        val ev = Eval(emptyList())
        if (c.checks.isNotEmpty()) {
            val binder = Binder(catalog, 0)
            val bound = c.checks.map { binder.bindCheck(it, newTable) }
            for (e in w.tree(table.treeId)) {
                val row = pad(newTable, e.value, catalog)
                if (bound.any { ev.eval(it, row) == SqlValue.FALSE }) fail(ConstraintKind.CHECK, "CHECK constraint failed: ${SqlFormatter.expr(c.checks.first())}")
            }
        }
        for ((key, row) in schemaRows(w)) {
            if (row[0] == SqlValue.Text("table") && norm((row[1] as SqlValue.Text).value) == norm(table.name)) {
                w.put(StorageEngine.SCHEMA_TREE, key, row.take(4) + SqlValue.Text(SqlFormatter.createTable(newDef)))
            }
        }
    }

    // --- PRAGMA ---

    fun tableInfo(catalog: Catalog, name: String): List<Row> {
        val t = catalog.table(name) ?: semantic("no such table: $name")
        return t.columns.map { c ->
            listOf(
                SqlValue.Int(c.position.toLong()),
                SqlValue.Text(c.name),
                SqlValue.Text(c.type.name),
                SqlValue.of(c.notNull),
                c.default?.let { SqlValue.Text(SqlFormatter.expr(it)) } ?: SqlValue.Null,
                SqlValue.Int((t.primaryKey.indexOf(c.position) + 1).toLong()),
            )
        }
    }

    /**
     * Checks how the trees are stored and that they are those of the schema, then every table against its constraints and every index
     * against its table. Returns problems, or ["ok"]. If the trees are damaged, only that is
     * reported: the rows cannot be trusted (or read) then.
     */
    fun integrityCheck(src: TreeSource): List<String> {
        src.checkStorage().let { if (it.isNotEmpty()) return it }
        val catalog = catalogOf(src)
        catalog.treeProblems(src).let { if (it.isNotEmpty()) return it }
        val problems = ArrayList<String>()
        val ev = Eval(emptyList())
        for (t in catalog.allTables()) {
            val tree = src.tree(t.treeId)
            for (e in tree) {
                val rowid = rowidOf(e.key)
                if (e.value.size > t.columns.size) { problems += "${t.name}: row $rowid has too many values"; continue }
                val row = pad(t, e.value, catalog)
                for (c in t.columns) {
                    val v = row[c.position]
                    if (c.notNull && v.isNull) problems += "${t.name}: NULL in NOT NULL column ${c.name} (row $rowid)"
                    if (!v.isNull && v.type != c.type) problems += "${t.name}: ${v.type} value in ${c.type} column ${c.name} (row $rowid)"
                }
                if (t.rowidColumn != null && row[t.rowidColumn] != SqlValue.Int(rowid)) problems += "${t.name}: rowid mismatch in row $rowid"
                if (!t.system) {
                    for ((i, ch) in checks(t, catalog).withIndex()) {
                        if (ev.eval(ch, row) == SqlValue.FALSE) problems += "${t.name}: CHECK ${t.checks[i].text} fails for row $rowid"
                    }
                    for (fk in t.foreignKeys) {
                        val values = fk.columns.map { row[it] }
                        if (values.any { it.isNull }) continue
                        val parent = catalog.table(fk.parentTable)
                        val found = parent != null && parent.columns.size > 0 &&
                            src.tree(parent.treeId).any { pe -> parentColumns(fk, parent).withIndex().all { (k, pc) -> pad(parent, pe.value, catalog)[pc].compareTo(values[k]) == 0 } }
                        if (!found) problems += "${t.name}: row $rowid has no parent in ${fk.parentTable}"
                    }
                }
                for (idx in t.indexes) {
                    if (!src.tree(idx.treeId).containsKey(indexKey(idx, row, rowid))) problems += "${idx.name}: missing entry for row $rowid"
                }
            }
            for (idx in t.indexes) {
                val itree = src.tree(idx.treeId)
                val entries = itree.count()
                val rows = tree.count()
                if (entries != rows) problems += "${idx.name}: $entries entries for $rows rows"
                var prev: Key? = null
                for (e in itree) {
                    if (idx.unique && prev != null) {
                        val a = prev.dropLast(1)
                        val b = e.key.dropLast(1)
                        if (a.none { it.isNull } && a == b) problems += "${idx.name}: duplicate key ${a.joinToString(", ")}"
                    }
                    prev = e.key
                }
            }
        }
        return problems.ifEmpty { listOf("ok") }
    }
}
