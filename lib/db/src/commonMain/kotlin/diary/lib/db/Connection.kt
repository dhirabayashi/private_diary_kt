package diary.lib.db

import diary.lib.db.catalog.Catalog
import diary.lib.db.exec.Eval
import diary.lib.db.plan.Binder
import diary.lib.db.plan.BoundDelete
import diary.lib.db.plan.BoundInsert
import diary.lib.db.plan.BoundStatement
import diary.lib.db.plan.BoundUpdate
import diary.lib.db.plan.Explainer
import diary.lib.db.plan.Planner
import diary.lib.db.plan.QueryPlan
import diary.lib.db.sql.AddColumn
import diary.lib.db.sql.Begin
import diary.lib.db.sql.BeginMode
import diary.lib.db.sql.Commit
import diary.lib.db.sql.CreateIndex
import diary.lib.db.sql.CreateTable
import diary.lib.db.sql.Delete
import diary.lib.db.sql.DropIndex
import diary.lib.db.sql.DropTable
import diary.lib.db.sql.Explain
import diary.lib.db.sql.Insert
import diary.lib.db.sql.ParsedStatement
import diary.lib.db.sql.Parser
import diary.lib.db.sql.Pragma
import diary.lib.db.sql.Rollback
import diary.lib.db.sql.Select
import diary.lib.db.sql.Statement
import diary.lib.db.sql.Update
import diary.lib.db.storage.Row
import diary.lib.db.storage.Snapshot
import diary.lib.db.storage.TreeSource
import diary.lib.db.storage.WriteTransaction

/** The result of a statement that does not return rows (or whose rows were not asked for). */
class ExecResult(val rowsAffected: Long, val lastInsertRowid: Long?)

/**
 * Rows of a query, read one at a time with [next]. Column indexes are 0-based. A result reads the
 * snapshot it started with, so later writes do not change it. It holds that snapshot until it is
 * read to the end or closed: close results that are not read to the end.
 */
class ResultSet internal constructor(val columns: List<String>, rows: Sequence<Row>, private var onDone: (() -> Unit)? = null) : AutoCloseable {
    private val it = rows.iterator()
    private var current: Row? = null

    /** True if this result holds a snapshot (released when it is done). */
    internal val holdsSnapshot: Boolean = onDone != null

    private fun done() {
        val f = onDone ?: return
        onDone = null
        f()
    }

    fun next(): Boolean {
        if (!it.hasNext()) { current = null; done(); return false }
        current = it.next()
        return true
    }

    private fun row(): Row = current ?: throw IllegalStateException("no current row (call next() first)")

    operator fun get(i: Int): SqlValue = row()[i]

    operator fun get(name: String): SqlValue {
        val i = columns.indexOfFirst { it.equals(name, ignoreCase = true) }
        require(i >= 0) { "no column named $name" }
        return row()[i]
    }

    fun isNull(i: Int): Boolean = get(i).isNull

    fun getLong(i: Int): Long? = when (val v = get(i)) {
        SqlValue.Null -> null
        is SqlValue.Int -> v.value
        else -> throw IllegalStateException("column ${columns[i]} is ${v.type}, not INTEGER")
    }

    fun getString(i: Int): String? = when (val v = get(i)) {
        SqlValue.Null -> null
        is SqlValue.Text -> v.value
        else -> throw IllegalStateException("column ${columns[i]} is ${v.type}, not TEXT")
    }

    fun getBoolean(i: Int): Boolean? = when (val v = get(i)) {
        SqlValue.Null -> null
        is SqlValue.Bool -> v.value
        else -> throw IllegalStateException("column ${columns[i]} is ${v.type}, not BOOLEAN")
    }

    fun getBytes(i: Int): ByteArray? = when (val v = get(i)) {
        SqlValue.Null -> null
        is SqlValue.Blob -> v.bytes()
        else -> throw IllegalStateException("column ${columns[i]} is ${v.type}, not BLOB")
    }

    /** The remaining rows. */
    fun toList(): List<List<SqlValue>> {
        val out = ArrayList<List<SqlValue>>()
        while (next()) out += row()
        return out
    }

    override fun close() {
        current = null
        done()
    }
}

/**
 * A parsed statement with its placeholder values. Placeholders are numbered from 1 in order of
 * appearance; `:name` placeholders can also be bound by name. Values: null, Long, Int, String,
 * ByteArray, Boolean or a [SqlValue].
 */
class PreparedStatement internal constructor(private val conn: Connection, internal val parsed: ParsedStatement, val sql: String) {
    val parameterCount: Int get() = parsed.parameterCount

    /** True for statements that produce rows: SELECT, EXPLAIN, PRAGMA, and writes with RETURNING. */
    val returnsRows: Boolean
        get() = when (val s = parsed.statement) {
            is Select, is Explain, is Pragma -> true
            is Insert -> s.returning != null
            is Update -> s.returning != null
            is Delete -> s.returning != null
            else -> false
        }

    private val values = arrayOfNulls<SqlValue>(parsed.parameterCount)
    internal var analysis: Pair<Catalog, Analysis>? = null

    fun bind(index: Int, value: Any?): PreparedStatement {
        require(index in 1..parameterCount) { "parameter index $index out of range 1..$parameterCount" }
        values[index - 1] = SqlValue.from(value)
        return this
    }

    fun bind(name: String, value: Any?): PreparedStatement {
        val i = parsed.parameterNames[name.removePrefix(":")] ?: throw IllegalArgumentException("no parameter named :$name")
        return bind(i, value)
    }

    fun bindAll(vararg values: Any?): PreparedStatement {
        require(values.size == parameterCount) { "${values.size} values for $parameterCount parameters" }
        values.forEachIndexed { i, v -> bind(i + 1, v) }
        return this
    }

    fun clearBindings() = values.fill(null)

    internal fun boundValues(): List<SqlValue> = values.mapIndexed { i, v ->
        v ?: throw SqlExecutionException("parameter ${label(i + 1)} is not bound")
    }

    internal fun label(i: Int) = parsed.parameterNames.entries.firstOrNull { it.value == i }?.let { ":${it.key}" } ?: "?$i"

    /** Runs the statement. For a query, reads all its rows and discards them. */
    fun execute(): ExecResult = conn.run(this, wantRows = false).exec

    /** Runs a query (or a write with RETURNING, which is carried out at once) and returns its rows. */
    fun query(): ResultSet = conn.run(this, wantRows = true).rows ?: throw IllegalStateException("statement returns no rows: $sql")
}

internal sealed class Analysis {
    abstract val paramTypes: List<SqlType?>

    class Query(val plan: QueryPlan, override val paramTypes: List<SqlType?>) : Analysis()
    class Write(val bound: BoundStatement, override val paramTypes: List<SqlType?>) : Analysis()
    class ExplainQuery(val lines: List<String>, override val paramTypes: List<SqlType?>) : Analysis()
}

internal class Outcome(val exec: ExecResult, val rows: ResultSet?)

/**
 * A session with the DB. Not thread-safe: use one connection per thread. Outside an explicit
 * transaction every statement commits on its own (autocommit).
 *
 * `BEGIN` (DEFERRED) starts on a snapshot and takes the write lock at the first write; if another
 * connection committed in between, that write fails with [DbBusyException] (writing on top of the
 * old snapshot would lose the other commit). `BEGIN IMMEDIATE` takes the write lock at once.
 * A failed statement inside a transaction is undone on its own; the transaction stays open.
 */
class Connection internal constructor(private val db: Database) : AutoCloseable {
    private class Tx(val snapshot: Snapshot, var writer: WriteTransaction?)

    private var tx: Tx? = null
    private var closed = false

    val inTransaction: Boolean get() = tx != null

    private fun checkOpen() {
        if (closed) throw DbClosedException("the connection is closed")
    }

    fun prepare(sql: String): PreparedStatement {
        checkOpen()
        return PreparedStatement(this, db.parse(sql), sql)
    }

    /**
     * Prepares a statement built as a syntax tree (framework/data's DSL, PLAN.md 2.5): no SQL text is
     * involved, so values can only arrive through placeholders. [statement]'s `Param` nodes must be
     * numbered 1..[ParsedStatement.parameterCount].
     */
    fun prepare(statement: ParsedStatement): PreparedStatement {
        checkOpen()
        return PreparedStatement(this, statement, "<statement built by code>")
    }

    fun execute(sql: String, vararg params: Any?): ExecResult = prepare(sql).bindAll(*params).execute()

    fun query(sql: String, vararg params: Any?): ResultSet = prepare(sql).bindAll(*params).query()

    /** Runs [sql] and collects the rows. */
    fun queryList(sql: String, vararg params: Any?): List<List<SqlValue>> = query(sql, *params).use { it.toList() }

    /** Runs `;`-separated statements without placeholders, in order; stops at the first error. */
    fun executeScript(sql: String) {
        for (ps in prepareScript(sql)) ps.execute()
    }

    /** Parses `;`-separated statements; each is prepared on its own (the SQL shell runs them one by one). */
    fun prepareScript(sql: String): List<PreparedStatement> {
        checkOpen()
        return Parser.parseScript(sql).map { PreparedStatement(this, it, sql) }
    }

    /**
     * Runs [block] in a transaction that holds the write lock from the start (`BEGIN IMMEDIATE`), then
     * commits; rolls back if [block] throws.
     */
    fun <T> transaction(block: () -> T): T {
        begin(BeginMode.IMMEDIATE)
        val result = try {
            block()
        } catch (e: Throwable) {
            if (tx != null) rollback()
            throw e
        }
        commit()
        return result
    }

    override fun close() {
        if (closed) return
        if (tx != null) rollback()
        closed = true
    }

    // --- transactions ---

    private fun acquire() {
        if (!db.store.writeLock.tryLock(db.options.busyTimeoutMillis)) {
            throw DbBusyException("database is locked: another connection is writing")
        }
    }

    private fun begin(mode: BeginMode) {
        checkOpen()
        if (tx != null) throw TransactionStateException("cannot start a transaction within a transaction")
        if (mode == BeginMode.IMMEDIATE) {
            acquire()
            try {
                val s = db.store.acquire()
                tx = try { Tx(s, db.store.begin(s)) } catch (e: Throwable) { db.store.release(s); throw e }
            } catch (e: Throwable) {
                db.store.writeLock.unlock()
                throw e
            }
        } else {
            tx = Tx(db.store.acquire(), null)
        }
    }

    private fun commit() {
        val t = tx ?: throw TransactionStateException("cannot commit: no transaction is active")
        tx = null
        try {
            val w = t.writer ?: return
            try {
                db.store.commit(w)
            } finally {
                db.store.writeLock.unlock()
            }
        } finally {
            db.store.release(t.snapshot)
        }
    }

    private fun rollback() {
        val t = tx ?: throw TransactionStateException("cannot roll back: no transaction is active")
        tx = null
        db.store.release(t.snapshot)
        if (t.writer != null) db.store.writeLock.unlock()
    }

    /**
     * Runs [block] on the state reads see: this transaction's changes, its snapshot, or the latest
     * commit. The snapshot is held for the result [block] returns and released when it is done; if
     * [block] returns no result (or throws), it is released at once.
     */
    private fun read(block: (TreeSource, onDone: () -> Unit) -> Outcome): Outcome {
        val t = tx
        val snapshot = if (t == null) db.store.acquire() else t.snapshot.also { db.store.retain(it) }
        var released = false
        val release = { if (!released) { released = true; db.store.release(snapshot) } }
        val source: TreeSource = t?.writer?.view() ?: snapshot
        try {
            val out = block(source, release)
            if (out.rows?.holdsSnapshot != true) release()
            return out
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    private fun <T> write(block: (WriteTransaction) -> T): T {
        val t = tx
        if (t == null) {
            acquire()
            try {
                val s = db.store.acquire()
                try {
                    val w = db.store.begin(s)
                    val r = block(w)
                    db.store.commit(w)
                    return r
                } finally {
                    db.store.release(s)
                }
            } finally {
                db.store.writeLock.unlock()
            }
        }
        val w = t.writer ?: run {
            acquire()
            try {
                if (db.store.currentSeq() != t.snapshot.seq) {
                    throw DbBusyException("the database changed since this transaction started; roll back and retry")
                }
                db.store.begin(t.snapshot).also { t.writer = it }
            } catch (e: Throwable) {
                db.store.writeLock.unlock()
                throw e
            }
        }
        val mark = w.mark()
        try {
            return block(w)
        } catch (e: Throwable) {
            w.rollbackTo(mark)
            throw e
        }
    }

    // --- statements ---

    private fun analyze(ps: PreparedStatement, catalog: Catalog): Analysis {
        ps.analysis?.let { (c, a) -> if (c === catalog) return a }
        val binder = Binder(catalog, ps.parsed.parameterCount, ps.parsed.parameterNames)
        fun done(a: Analysis): Analysis { ps.analysis = catalog to a; return a }
        fun bind(s: Statement): BoundStatement = when (s) {
            is Select -> binder.bindSelect(s)
            is Insert -> binder.bindInsert(s)
            is Update -> binder.bindUpdate(s)
            is Delete -> binder.bindDelete(s)
            else -> throw SqlSemanticException("EXPLAIN is not supported for this statement")
        }
        return when (val s = ps.parsed.statement) {
            is Select -> {
                val b = binder.bindSelect(s)
                binder.checkParameters()
                done(Analysis.Query(Planner.planSelect(b), binder.parameterTypes()))
            }
            is Insert, is Update, is Delete -> {
                val b = bind(s)
                binder.checkParameters()
                done(Analysis.Write(b, binder.parameterTypes()))
            }
            is Explain -> {
                val inner = s.statement
                val lines = when (val b = bind(inner)) {
                    is diary.lib.db.plan.BoundSelect -> Explainer.select(Planner.planSelect(b))
                    is BoundInsert -> listOf("INSERT INTO ${b.table.name} (${b.rows.size} row${if (b.rows.size == 1) "" else "s"})")
                    is BoundUpdate -> Explainer.write("UPDATE ${b.table.name}", Planner.planWrite(b.table, b.filter), b.filter)
                    is BoundDelete -> Explainer.write("DELETE FROM ${b.table.name}", Planner.planWrite(b.table, b.filter), b.filter)
                }
                binder.checkParameters()
                done(Analysis.ExplainQuery(lines, binder.parameterTypes()))
            }
            else -> throw IllegalStateException("not analysable: $s")
        }
    }

    private fun params(ps: PreparedStatement, a: Analysis): List<SqlValue> {
        val values = ps.boundValues()
        for ((i, v) in values.withIndex()) {
            val t = a.paramTypes.getOrNull(i + 1)
            if (!v.isNull && t != null && v.type != t) throw SqlExecutionException("parameter ${ps.label(i + 1)} must be $t, not ${v.type}")
        }
        return values
    }

    private fun noRows(n: Long = 0, last: Long? = null) = Outcome(ExecResult(n, last), null)

    internal fun run(ps: PreparedStatement, wantRows: Boolean): Outcome {
        checkOpen()
        val stmt = ps.parsed.statement
        if (stmt !is Select && stmt !is Insert && stmt !is Update && stmt !is Delete && stmt !is Explain && ps.parameterCount > 0) {
            throw SqlSemanticException("placeholders are not allowed in this statement")
        }
        return when (stmt) {
            is Begin -> { begin(stmt.mode); noRows() }
            Commit -> { commit(); noRows() }
            Rollback -> { rollback(); noRows() }
            is Select, is Explain -> read { src, onDone ->
                val a = analyze(ps, db.catalog(src))
                val ev = Eval(params(ps, a))
                when (a) {
                    is Analysis.Query -> {
                        val rows = db.executor.select(src, a.plan, ev)
                        if (wantRows) Outcome(ExecResult(0, null), ResultSet(a.plan.outputs.map { it.name }, rows, onDone))
                        else { rows.forEach { _ -> }; noRows() }
                    }
                    is Analysis.ExplainQuery ->
                        if (wantRows) Outcome(ExecResult(0, null), ResultSet(listOf("plan"), a.lines.asSequence().map { listOf(SqlValue.Text(it)) })) else noRows()
                    else -> error("unexpected analysis")
                }
            }
            is Pragma -> read { src, _ ->
                // Read in full here, so the result needs no snapshot.
                val rows = when (stmt.name) {
                    "integrity_check" -> db.executor.integrityCheck(src).map { listOf<SqlValue>(SqlValue.Text(it)) }
                    "table_info" -> db.executor.tableInfo(db.catalog(src), stmt.argument ?: throw SqlSemanticException("PRAGMA table_info needs a table name"))
                    else -> throw SqlSemanticException("unknown pragma: ${stmt.name}")
                }
                val columns = if (stmt.name == "integrity_check") listOf("integrity_check") else listOf("cid", "name", "type", "notnull", "dflt_value", "pk")
                if (wantRows) Outcome(ExecResult(0, null), ResultSet(columns, rows.asSequence())) else noRows()
            }
            is Insert, is Update, is Delete -> write { w ->
                val a = analyze(ps, db.catalog(w)) as Analysis.Write
                val ev = Eval(params(ps, a))
                val r = when (val b = a.bound) {
                    is BoundInsert -> db.executor.insert(w, b, ev)
                    is BoundUpdate -> db.executor.update(w, b, ev)
                    is BoundDelete -> db.executor.delete(w, b, ev)
                    else -> error("unexpected bound statement")
                }
                val returning = when (val b = a.bound) {
                    is BoundInsert -> b.returning
                    is BoundUpdate -> b.returning
                    is BoundDelete -> b.returning
                }
                val rows = r.returned?.let { ResultSet(returning!!.map { it.name }, it.asSequence()) }
                Outcome(ExecResult(r.rowsAffected, r.lastInsertRowid), rows)
            }
            is CreateTable -> write { w -> db.executor.createTable(w, stmt); noRows() }
            is CreateIndex -> write { w -> db.executor.createIndex(w, stmt); noRows() }
            is DropTable -> write { w -> db.executor.dropTable(w, stmt); noRows() }
            is DropIndex -> write { w -> db.executor.dropIndex(w, stmt); noRows() }
            is AddColumn -> write { w -> db.executor.addColumn(w, stmt); noRows() }
        }
    }
}
