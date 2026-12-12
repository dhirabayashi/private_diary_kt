package diary.server.entries

import diary.framework.data.Migration
import diary.framework.data.Table
import diary.lib.db.sql.OnDelete

/** The original's tables (PLAN.md 1.5), column for column. */
object Entries : Table("entries") {
    val id = long("id").primaryKey(autoIncrement = true)
    val date = text("entry_date").unique()
    val body = text("body").default("")
    val version = long("version").default(1)
    val createdAt = text("created_at")
    val updatedAt = text("updated_at")
}

object Images : Table("images") {
    val id = long("id").primaryKey(autoIncrement = true)
    val entryId = long("entry_id").references(Entries.id, onDelete = OnDelete.CASCADE)
    val filename = text("filename")
    val originalName = text("original_name")
    val sortOrder = long("sort_order").default(0)
    val createdAt = text("created_at")
}

/**
 * The login password's hash (PLAN.md S1; one user, one row with id 1), and the TOTP secret (Base32,
 * ASVS 5.0 6.3.3) with the last time step a code was used for (6.5.1). New in this version.
 */
object Credentials : Table("credentials") {
    val id = long("id").primaryKey()
    val passwordHash = text("password_hash")
    val updatedAt = text("updated_at")
    val totpSecret = text("totp_secret").nullable()
    val totpLastStep = long("totp_last_step").nullable()
    val totpUpdatedAt = text("totp_updated_at").nullable()
}

val TABLES = listOf(Entries, Images, Credentials)

/**
 * The schema history. Version 1 is the original's final schema (its `CREATE TABLE` statements with
 * the `version` column it added later); data from the original arrives through the ZIP import.
 * Never edit a released migration: add a new one.
 */
val MIGRATIONS = listOf(
    Migration(
        1, "entries and images",
        """
        CREATE TABLE entries (
            id         INTEGER PRIMARY KEY AUTOINCREMENT,
            entry_date TEXT    NOT NULL UNIQUE,
            body       TEXT    NOT NULL DEFAULT '',
            version    INTEGER NOT NULL DEFAULT 1,
            created_at TEXT    NOT NULL,
            updated_at TEXT    NOT NULL
        );
        CREATE TABLE images (
            id            INTEGER PRIMARY KEY AUTOINCREMENT,
            entry_id      INTEGER NOT NULL REFERENCES entries(id) ON DELETE CASCADE,
            filename      TEXT    NOT NULL,
            original_name TEXT    NOT NULL,
            sort_order    INTEGER NOT NULL DEFAULT 0,
            created_at    TEXT    NOT NULL
        );
        """.trimIndent(),
    ),
    Migration(
        2, "login password",
        """
        CREATE TABLE credentials (
            id            INTEGER PRIMARY KEY,
            password_hash TEXT    NOT NULL,
            updated_at    TEXT    NOT NULL
        );
        """.trimIndent(),
    ),
    Migration(
        3, "TOTP",
        """
        ALTER TABLE credentials ADD COLUMN totp_secret TEXT;
        ALTER TABLE credentials ADD COLUMN totp_last_step INTEGER;
        ALTER TABLE credentials ADD COLUMN totp_updated_at TEXT;
        """.trimIndent(),
    ),
)
