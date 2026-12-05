package diary.framework.data

import diary.lib.db.ConstraintException
import diary.lib.db.Database
import diary.lib.db.sql.OnDelete
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

object Notes : Table("notes") {
    val id = long("id").primaryKey(autoIncrement = true)
    val day = text("day").unique()
    val body = text("body").default("")
    val version = long("version").default(1)
    val memo = text("memo").nullable()
    init {
        index("notes_body", body)
    }
}

object Tags : Table("tags") {
    val id = long("id").primaryKey(autoIncrement = true)
    val noteId = long("note_id").references(Notes.id, onDelete = OnDelete.CASCADE)
    val name = text("name")
}

val MIGRATIONS = listOf(
    Migration(
        1, "notes",
        """
        CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, day TEXT NOT NULL UNIQUE, body TEXT NOT NULL DEFAULT '', version INTEGER NOT NULL DEFAULT 1);
        CREATE INDEX notes_body ON notes (body);
        """.trimIndent(),
    ),
    Migration(2, "memo", "ALTER TABLE notes ADD COLUMN memo TEXT"),
    Migration(3, "tags", "CREATE TABLE tags (id INTEGER PRIMARY KEY AUTOINCREMENT, note_id INTEGER NOT NULL REFERENCES notes(id) ON DELETE CASCADE, name TEXT NOT NULL)"),
)

class DataTest {
    private val db = Database.inMemory()
    private val store = DataStore(db)

    private fun migrated(): DataStore {
        Migrator(store, MIGRATIONS) { "2026-12-05T00:00:00+09:00" }.migrate()
        SchemaCheck.verify(store, listOf(Notes, Tags))
        return store
    }

    private fun Session.addNote(day: String, body: String) = insert(Notes) { it[Notes.day] = day; it[Notes.body] = body }

    @Test
    fun migrationsRunOnceInOrder() {
        val m = Migrator(store, MIGRATIONS) { "t" }
        assertEquals(listOf(1, 2, 3), m.migrate().map { it.version })
        assertEquals(emptyList(), m.migrate())
        val rows = store.read { query("SELECT version, description FROM schema_migrations ORDER BY version") { it[1].toString() } }
        assertEquals(listOf("'notes'", "'memo'", "'tags'").map { it.trim('\'') }, rows.map { it.trim('\'') })
        // A later program adds migration 4: only that one runs.
        val more = MIGRATIONS + Migration(4, "index", "CREATE INDEX tags_name ON tags (name)")
        assertEquals(listOf(4), Migrator(store, more) { "t" }.migrate().map { it.version })
    }

    @Test
    fun aChangedOrUnknownMigrationStopsTheStart() {
        Migrator(store, MIGRATIONS) { "t" }.migrate()
        val changed = MIGRATIONS.toMutableList().also { it[1] = Migration(2, "memo", "ALTER TABLE notes ADD COLUMN memo2 TEXT") }
        assertFailsWith<MigrationException> { Migrator(store, changed) { "t" }.migrate() }.also {
            assertTrue(it.message!!.contains("changed after it was applied"), it.message)
        }
        assertFailsWith<MigrationException> { Migrator(store, MIGRATIONS.take(2)) { "t" }.migrate() }.also {
            assertTrue(it.message!!.contains("newer than this program"), it.message)
        }
        assertFailsWith<IllegalArgumentException> { Migrator(store, listOf(Migration(2, "x", "SELECT 1"))) { "t" } }
    }

    @Test
    fun aFailingMigrationLeavesNothingBehind() {
        val bad = MIGRATIONS.take(1) + Migration(2, "bad", "CREATE TABLE half (v INTEGER); CREATE TABLE half (v INTEGER)")
        assertFailsWith<Exception> { Migrator(store, bad) { "t" }.migrate() }
        val tables = store.read { query("SELECT name FROM db_schema WHERE type = 'table' ORDER BY name") { it[0].toString() } }
        assertFalse(tables.any { it.contains("half") }, tables.toString())
        assertEquals(1L, store.read { count(Table("schema_migrations")) })
    }

    private fun Table(name: String) = object : diary.framework.data.Table(name) {}

    @Test
    fun schemaCheckReportsEveryDifference() {
        store.transaction {
            executeScript(
                """
                CREATE TABLE notes (id INTEGER PRIMARY KEY, day TEXT NOT NULL, body INTEGER NOT NULL DEFAULT 0, extra TEXT);
                CREATE INDEX notes_other ON notes (day);
                CREATE TABLE tags (id INTEGER PRIMARY KEY AUTOINCREMENT, note_id INTEGER NOT NULL REFERENCES notes(id), name TEXT NOT NULL);
                """.trimIndent(),
            )
        }
        val e = assertFailsWith<SchemaMismatchException> { SchemaCheck.verify(store, listOf(Notes, Tags)) }
        val text = e.problems.joinToString("\n")
        for (expected in listOf("notes.id:", "notes.day:", "notes.body:", "notes.version: column does not exist", "notes.memo: column does not exist",
            "notes.extra: column is not in the definition", "index notes_body does not exist", "index notes_other on notes is not in the definition", "tags.note_id:")) {
            assertTrue(text.contains(expected), "missing '$expected' in:\n$text")
        }
    }

    @Test
    fun schemaCheckAcceptsTableLevelConstraints() {
        store.transaction {
            executeScript(
                """
                CREATE TABLE notes (id INTEGER PRIMARY KEY);
                CREATE TABLE tags (id INTEGER, note_id INTEGER NOT NULL, name TEXT NOT NULL, PRIMARY KEY (id), FOREIGN KEY (note_id) REFERENCES notes(id) ON DELETE CASCADE);
                """.trimIndent(),
            )
        }
        // AUTOINCREMENT can only be written on the column, so only that differs.
        val e = assertFailsWith<SchemaMismatchException> { SchemaCheck.verify(store, listOf(Tags)) }
        assertEquals(1, e.problems.size, e.problems.toString())
        assertTrue(e.problems[0].startsWith("tags.id:"))
    }

    @Test
    fun crudThroughTheDsl() {
        val s = migrated()
        val id = s.transaction { addNote("2024-03-15", "最初") }
        s.transaction { addNote("2024-03-16", "二番目"); addNote("2024-03-17", "三番目") }
        assertEquals(1, id)
        val q = Notes.select(Notes.id, Notes.day, Notes.body, Notes.version, Notes.memo)
        val all = s.read { list(q.orderBy(Notes.day.desc())) { Triple(it[Notes.day], it[Notes.body], it[Notes.memo]) } }
        assertEquals(listOf("2024-03-17", "2024-03-16", "2024-03-15"), all.map { it.first })
        assertNull(all[0].third)
        assertEquals(1, s.read { first(q.where(Notes.day eq "2024-03-15")) { it[Notes.version] } })
        assertNull(s.read { first(q.where(Notes.day eq "1999-01-01")) { it[Notes.id] } })
        assertEquals(listOf("2024-03-16"), s.read { list(q.orderBy(Notes.day.asc()).limit(1, 1)) { it[Notes.day] } })
        assertEquals(2, s.read { count(Notes, (Notes.day greaterEq "2024-03-16") and (Notes.day lessEq "2024-03-17")) })
        assertEquals(1, s.transaction { update(Notes, Notes.day eq "2024-03-16") { it[Notes.memo] = "メモ" } })
        assertEquals("メモ", s.read { first(q.where(Notes.day eq "2024-03-16")) { it[Notes.memo] } })
        assertEquals(1, s.transaction { delete(Notes, Notes.day eq "2024-03-16") })
        assertEquals(2, s.read { count(Notes) })
        assertFailsWith<ConstraintException> { s.transaction { addNote("2024-03-15", "重複") } }
        assertEquals(2, s.read { count(Notes) }, "the failed transaction was rolled back")
    }

    @Test
    fun valuesNeverBecomeSql() {
        val s = migrated()
        val evil = "x'); DROP TABLE notes; --"
        s.transaction { addNote(evil, evil) }
        assertEquals(evil, s.read { first(Notes.select(Notes.body).where(Notes.day eq evil)) { it[Notes.body] } })
        assertEquals(1, s.read { count(Notes) })
    }

    @Test
    fun optimisticLocking() {
        val s = migrated()
        s.transaction { addNote("d", "v1") }
        val where = Notes.day eq "d"
        assertTrue(s.transaction { updateVersioned(Notes, Notes.version, 1, where) { it[Notes.body] = "v2" } })
        assertFalse(s.transaction { updateVersioned(Notes, Notes.version, 1, where) { it[Notes.body] = "stale" } })
        assertEquals("v2" to 2L, s.read { first(Notes.select(Notes.body, Notes.version).where(where)) { it[Notes.body] to it[Notes.version] } })
    }

    @Test
    fun likeKeepsSqliteMeaningAndCanBeEscaped() {
        val s = migrated()
        s.transaction { addNote("1", "100% ABC"); addNote("2", "1000 abc"); addNote("3", "a_b") }
        fun days(c: Condition) = s.read { list(Notes.select(Notes.day).where(c).orderBy(Notes.day.asc())) { it[Notes.day] } }
        assertEquals(listOf("1", "2"), days(Notes.body.like("%abc%")))
        assertEquals(listOf("1", "2"), days(Notes.body.like("%0%")))
        assertEquals(listOf("1"), days(Notes.body.like("%" + likeLiteral("0%") + "%", '\\')))
        assertEquals(listOf("3"), days(Notes.body.like(likeLiteral("a_b"), '\\')))
    }

    @Test
    fun foreignKeysCascade() {
        val s = migrated()
        val note = s.transaction { addNote("d", "x") }
        s.transaction { insert(Tags) { it[Tags.noteId] = note; it[Tags.name] = "t" } }
        assertFailsWith<ConstraintException> { s.transaction { insert(Tags) { it[Tags.noteId] = 999; it[Tags.name] = "t" } } }
        s.transaction { delete(Notes, Notes.id eq note) }
        assertEquals(0, s.read { count(Tags) })
    }

    @Test
    fun readsSeeOneSnapshot() {
        val s = migrated()
        s.transaction { addNote("1", "a") }
        val (before, after) = s.read {
            val before = count(Notes)
            s.transaction { addNote("2", "b") } // another connection commits meanwhile
            before to count(Notes)
        }
        assertEquals(1L to 1L, before to after)
        assertEquals(2, s.read { count(Notes) })
    }

    @Test
    fun rawSqlTakesPlaceholdersOnly() {
        val s = migrated()
        s.transaction { execute("INSERT INTO notes (day, body) VALUES (?, ?)", "d", "raw") }
        assertEquals(listOf("raw"), s.read { query("SELECT body FROM notes WHERE day = ?", "d") { it[0].toString().trim('\'') } })
    }
}
