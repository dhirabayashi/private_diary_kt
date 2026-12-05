package diary.framework.data

import diary.lib.db.SqlValue
import diary.lib.zip.Crc32

/**
 * One schema change (PLAN.md 2.3: versioned DDL embedded in the binary). Versions run 1, 2, 3, …
 * Once released, a migration must not change: the next start compares its checksum.
 */
class Migration(val version: Int, val description: String, val sql: String) {
    val checksum: Long get() = Crc32.of(sql.encodeToByteArray())
}

class MigrationException(message: String) : Exception(message)

/**
 * Applies the migrations that the database has not seen yet, each in its own transaction together
 * with its row in `schema_migrations`, so a crash leaves either all or none of a migration.
 *
 * Refuses to start when the database has a version this program does not know (a newer program
 * wrote it) or when an applied migration's SQL changed since.
 */
class Migrator(private val store: DataStore, private val migrations: List<Migration>, private val now: () -> String) {
    companion object {
        const val TABLE = "schema_migrations"
    }

    init {
        migrations.forEachIndexed { i, m ->
            require(m.version == i + 1) { "migrations must be numbered 1, 2, 3, … in order; found ${m.version} at position ${i + 1}" }
        }
    }

    /** Returns the migrations that were applied now. */
    fun migrate(): List<Migration> {
        store.transaction {
            execute(
                "CREATE TABLE IF NOT EXISTS $TABLE (version INTEGER PRIMARY KEY, description TEXT NOT NULL, " +
                    "checksum INTEGER NOT NULL, applied_at TEXT NOT NULL)",
            )
        }
        val applied = store.read {
            query("SELECT version, checksum FROM $TABLE ORDER BY version") { r ->
                (r[0] as SqlValue.Int).value.toInt() to (r[1] as SqlValue.Int).value
            }
        }
        for ((version, checksum) in applied) {
            val m = migrations.getOrNull(version - 1)
                ?: throw MigrationException("the database is at schema version ${applied.last().first}, newer than this program knows (${migrations.size}); use a newer program")
            if (m.checksum != checksum) {
                throw MigrationException("migration $version (${m.description}) was changed after it was applied to this database")
            }
        }
        val done = ArrayList<Migration>()
        for (m in migrations.drop(applied.size)) {
            store.transaction {
                executeScript(m.sql)
                execute("INSERT INTO $TABLE (version, description, checksum, applied_at) VALUES (?, ?, ?, ?)", m.version.toLong(), m.description, m.checksum, now())
            }
            done += m
        }
        return done
    }
}
