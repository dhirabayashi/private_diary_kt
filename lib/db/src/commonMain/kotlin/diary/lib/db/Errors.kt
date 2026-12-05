package diary.lib.db

/** Base of every error the DB reports. */
open class DbException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** The SQL text is not valid syntax. [position] is the 0-based offset in the SQL string. */
class SqlSyntaxException(message: String, val position: Int) : DbException("$message (at offset $position)")

/** The SQL is well-formed but meaningless: unknown table or column, type mismatch, wrong argument count, ... */
class SqlSemanticException(message: String) : DbException(message)

enum class ConstraintKind { NOT_NULL, UNIQUE, PRIMARY_KEY, CHECK, FOREIGN_KEY }

/** A write would break a constraint. The statement has no effect. */
class ConstraintException(val kind: ConstraintKind, message: String) : DbException(message)

/** A runtime error while evaluating: integer overflow, a bad parameter, a bad ESCAPE, ... */
class SqlExecutionException(message: String) : DbException(message)

/**
 * The write lock could not be taken in time, or another connection committed after this
 * transaction's snapshot was taken (so writing on top of it would lose that commit).
 */
class DbBusyException(message: String) : DbException(message)

/** Misuse of a transaction: COMMIT without BEGIN, nested BEGIN, ... */
class TransactionStateException(message: String) : DbException(message)

/** The DB was closed, or an earlier I/O failure left it unusable until reopened. */
class DbClosedException(message: String) : DbException(message)

/** Reading or writing the files failed. */
class DbIoException(message: String, cause: Throwable? = null) : DbException(message, cause)

/** The files are not a valid DB of this format (wrong magic, checksum mismatch, impossible contents). */
class DbCorruptException(message: String) : DbException(message)

/** Another process (or another open in this process) holds the DB. */
class DbLockedException(message: String) : DbException(message)

/**
 * The file is an SQLite database (PLAN.md 6.1: the original's diary.db may sit at the same default
 * path). It is never opened; data moves over through the ZIP export and import.
 */
class SqliteFileException(message: String) : DbException(message)
