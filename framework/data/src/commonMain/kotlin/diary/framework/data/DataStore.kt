package diary.framework.data

import diary.lib.db.Connection
import diary.lib.db.Database
import diary.lib.db.SqlValue

/** One row of a [Query] result, read by the expressions that were selected. */
class ResultRow internal constructor(private val columns: List<Expression<*>>, private val values: List<SqlValue>) {
    operator fun <T> get(e: Expression<T>): T {
        val i = columns.indexOf(e)
        require(i >= 0) { "$e was not selected" }
        return e.type.fromSql(values[i])
    }
}

/**
 * Statements on one connection (PLAN.md 2.5). Obtained from [DataStore.read] or
 * [DataStore.transaction]; not usable after the block returns, and not thread-safe.
 */
class Session internal constructor(private val conn: Connection) {
    private fun run(b: BuiltStatement) = conn.prepare(b.parsed()).also { ps -> b.values.forEachIndexed { i, v -> ps.bind(i + 1, v) } }

    fun <R> list(query: Query, map: (ResultRow) -> R): List<R> =
        run(query.build()).query().use { rs -> rs.toList().map { map(ResultRow(query.columns, it)) } }

    /** The first row, or null. */
    fun <R> first(query: Query, map: (ResultRow) -> R): R? = list(query.limit(1), map).firstOrNull()

    fun count(table: Table, where: Condition? = null): Long {
        val c = countAll()
        return list(table.select(c).where(where)) { it[c] }.single()
    }

    /** Inserts one row; returns its rowid. */
    fun insert(table: Table, values: (ValuesBuilder) -> Unit): Long {
        val v = ValuesBuilder(table).also(values)
        return run(buildInsert(table, v)).execute().lastInsertRowid ?: error("no rowid after INSERT")
    }

    /** Updates the rows matching [where] (all rows when null); returns how many changed. */
    fun update(table: Table, where: Condition?, values: (ValuesBuilder) -> Unit): Long =
        run(buildUpdate(table, ValuesBuilder(table).also(values), where)).execute().rowsAffected

    /**
     * Optimistic locking: updates the row matching [where] only if its [version] is [expected], and
     * increments the version. Returns false when no row matched (changed or gone meanwhile); the
     * caller reads the row again to tell which.
     */
    fun updateVersioned(table: Table, version: Column<Long>, expected: Long, where: Condition, values: (ValuesBuilder) -> Unit): Boolean {
        val n = update(table, where and (version eq expected)) { v ->
            values(v)
            v[version] = version + 1
        }
        check(n <= 1) { "optimistic update matched $n rows; the condition must select one row" }
        return n == 1L
    }

    /** Deletes the rows matching [where]; returns how many. */
    fun delete(table: Table, where: Condition?): Long = run(buildDelete(table, where)).execute().rowsAffected

    /**
     * Raw SQL with placeholders (PLAN.md 2.5). There is deliberately no way to put a value into the
     * SQL text other than a placeholder.
     */
    fun <R> query(sql: String, vararg params: Any?, map: (List<SqlValue>) -> R): List<R> =
        conn.prepare(sql).bindAll(*params).query().use { rs -> rs.toList().map(map) }

    fun execute(sql: String, vararg params: Any?): Long = conn.prepare(sql).bindAll(*params).execute().rowsAffected

    /** Runs `;`-separated statements without placeholders (migrations). */
    fun executeScript(sql: String) = conn.executeScript(sql)
}

/**
 * The data access entry point over an open [Database] (PLAN.md 2.5). Each block gets its own
 * connection, so it can be used from any number of threads.
 */
class DataStore(val database: Database) {
    /**
     * Reads on one snapshot: every statement in [block] sees the same committed state, so related
     * reads (a count and a page, say) agree. Write in [transaction] instead: a write here takes the
     * write lock late and fails with a busy error if another commit came in between.
     */
    fun <T> read(block: Session.() -> T): T = database.withConnection { c ->
        c.execute("BEGIN")
        val result = try {
            Session(c).block()
        } catch (e: Throwable) {
            if (c.inTransaction) c.execute("ROLLBACK")
            throw e
        }
        c.execute("COMMIT")
        result
    }

    /** Runs [block] holding the write lock from the start; commits when it returns, rolls back if it throws. */
    fun <T> transaction(block: Session.() -> T): T = database.withConnection { c -> c.transaction { Session(c).block() } }
}
