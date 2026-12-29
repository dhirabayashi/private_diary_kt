package diary.server

import diary.lib.db.Database
import diary.lib.db.open
import diary.lib.zip.ByteArrayAccess
import diary.lib.zip.ZipReader
import diary.lib.zip.ZipWriter
import diary.server.images.ImageStore
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

class BackupCommandTest {
    private val root = createTempDirectory("backup")
    private val backups = Files.createDirectory(root.resolve("backups"))

    private inner class Place(name: String) {
        val dir: Path = Files.createDirectory(root.resolve(name))
        val db: Path = dir.resolve("diary.db")
        val images: Path = dir.resolve("images")
        val args = listOf("--db", db.toString(), "--image-dir", images.toString())

        /** Every row of the tables: IDs, versions and times included. */
        fun rows() = Database.open(db).use { d ->
            d.withConnection { c -> listOf("entries", "images", "credentials").map { t -> c.queryList("SELECT * FROM $t ORDER BY id") } }
        }
    }

    private class Result(val code: Int, val out: String, val err: String)

    private fun run(f: (ByteArrayOutputStream, ByteArrayOutputStream) -> Int): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = f(out, err)
        return Result(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun backup(p: Place, to: Path = backups) = run { o, e -> BackupCommand(o, e).run(listOf(to.toString()) + p.args, emptyMap()) }
    private fun restore(p: Place, file: Path) = run { o, e -> RestoreCommand(o, e).run(listOf(file.toString()) + p.args, emptyMap()) }

    private fun diary(name: String): Pair<Place, List<String>> {
        val p = Place(name)
        val store = ImageStore(p.images)
        val names = listOf(store.save(ByteArray(100_000) { it.toByte() }, ".png"), store.save(byteArrayOf(1, 2, 3), ".jpg"))
        Database.open(p.db).use { d ->
            openDataStore(d, Clock.System)
            d.withConnection { c ->
                c.prepare("INSERT INTO entries (id, entry_date, body, version, created_at, updated_at) VALUES (7, '2024-03-15', '日記の本文', 4, '2024-03-15T01:02:03+09:00', '2024-03-16T01:02:03+09:00')").execute()
                names.forEachIndexed { i, n ->
                    c.prepare("INSERT INTO images (entry_id, filename, original_name, sort_order, created_at) VALUES (7, '$n', '写真$i', $i, '2024-03-15T01:02:03+09:00')").execute()
                }
                c.prepare("INSERT INTO credentials (id, password_hash, updated_at) VALUES (1, 'hash', 'x')").execute()
            }
        }
        return p to names
    }

    private fun made(): Path = backups.listDirectoryEntries().single()

    @Test
    fun everythingComesBack() {
        val (from, names) = diary("from")
        val b = backup(from)
        assertEquals(0, b.code, b.err)
        assertTrue("日記 1 件、画像 2 枚" in b.out, b.out)
        val file = made()
        assertTrue(Regex("diary_backup_\\d{8}_\\d{6}\\.zip").matches(file.name), file.name)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        // The DB is compressed, the images are not (PLAN.md "M9 の 6").
        val methods = ZipReader(ByteArrayAccess(file.readBytes())).entries.associate { it.name to it.method }
        assertEquals(8, methods["diary.db"])
        for (n in names) assertEquals(0, methods["images/$n"])

        val to = Place("to")
        val r = restore(to, file)
        assertEquals(0, r.code, r.err)
        assertEquals(from.rows(), to.rows())
        assertEquals(names.toSet(), to.images.listDirectoryEntries().map { it.name }.toSet())
        for (n in names) assertContentEquals(from.images.resolve(n).readBytes(), to.images.resolve(n).readBytes())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(to.db)))
        assertTrue(to.dir.listDirectoryEntries().none { it.name.startsWith(".diary-restore-") })
    }

    @Test
    fun commitsStillInTheWalAreInTheBackup() {
        val (from, _) = diary("from")
        // While the DB is open, the last commit is only in the WAL: the DB file does not have it yet.
        Database.open(from.db).use { d ->
            val file = from.db.readBytes()
            d.withConnection { it.prepare("UPDATE entries SET body = 'WAL にだけある'").execute() }
            assertContentEquals(file, from.db.readBytes())
            val copy = root.resolve("snapshot.db").also { it.writeBytes(d.snapshotBytes()) }
            Database.open(copy).use { s ->
                assertEquals("WAL にだけある", s.withConnection { c -> c.queryList("SELECT body FROM entries")[0][0].toString() })
            }
        }
    }

    /** A backup made by the last version with storage v1 (invented entries). */
    @Test
    fun aBackupOfTheOldFormatIsRestored() {
        val old = root.resolve("old.zip").also { it.writeBytes(javaClass.getResourceAsStream("/v1/backup.zip")!!.use { s -> s.readBytes() }) }
        val to = Place("to")
        val r = restore(to, old)
        assertEquals(0, r.code, r.err)
        assertTrue("日記 2 件、画像 1 枚" in r.out, r.out)
        val (entries, images, credentials) = to.rows()
        assertEquals("7, 2024-03-15, 架空の日記の本文, 4, 2024-03-15T01:02:03+09:00, 2024-03-16T01:02:03+09:00", entries[0].joinToString(", "))
        assertEquals("長い本文。".repeat(2000), entries[1][2].toString())
        assertContentEquals(byteArrayOf(1, 2, 3), to.images.resolve(images.single()[2].toString()).readBytes())
        assertEquals(1, credentials.size)
        // The DB in place is of the new format, and nothing else is left: the backup is the old copy.
        assertEquals(2, to.db.readBytes()[7])
        assertEquals(setOf("diary.db", "diary.db-wal", "images"), to.dir.listDirectoryEntries().map { it.name }.toSet())

        assertEquals(0, backup(to).code)
        val again = Place("again")
        assertEquals(0, restore(again, made()).code)
        assertEquals(to.rows(), again.rows())
    }

    @Test
    fun anExistingDiaryIsNotOverwritten() {
        val (from, _) = diary("from")
        assertEquals(0, backup(from).code)
        val before = from.db.readBytes()
        val r = restore(from, made())
        assertEquals(1, r.code)
        assertTrue("今の日記がある" in r.err, r.err)
        assertTrue("${from.db} と ${from.db}-wal を一緒に" in r.err, r.err)
        assertContentEquals(before, from.db.readBytes())
    }

    @Test
    fun damageAnywhereIsRefusedAndLeavesNothing() {
        val (from, names) = diary("from")
        assertEquals(0, backup(from).code)
        val good = made().readBytes()
        val bad = root.resolve("bad.zip")
        for ((i, at) in (0 until good.size step good.size / 40).withIndex()) {
            bad.writeBytes(good.copyOf().also { it[at] = (it[at] + 1).toByte() })
            val to = Place("to$i")
            val r = restore(to, bad)
            // A few bytes of a ZIP mean nothing (local headers' times); then the diary is whole.
            if (r.code == 0) {
                assertEquals(from.rows(), to.rows(), "byte $at")
                for (n in names) assertContentEquals(from.images.resolve(n).readBytes(), to.images.resolve(n).readBytes(), "byte $at")
            } else assertTrue(to.dir.listDirectoryEntries().isEmpty(), "byte $at: ${to.dir.listDirectoryEntries()}")
        }
        bad.writeBytes(good.copyOf(good.size / 2))
        val half = Place("half")
        val r = restore(half, bad)
        assertEquals(1, r.code)
        assertTrue("壊れている" in r.err, r.err)
        assertTrue(half.dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun anInterruptedRestoreCanBeRunAgainButOtherImagesAreKept() {
        val (from, names) = diary("from")
        assertEquals(0, backup(from).code)
        val again = Place("again")
        Files.createDirectory(again.images)
        Files.copy(from.images.resolve(names[0]), again.images.resolve(names[0]))
        assertEquals(0, restore(again, made()).code)
        assertEquals(from.rows(), again.rows())

        val other = Place("other")
        Files.createDirectory(other.images)
        other.images.resolve(names[0]).writeBytes(byteArrayOf(9))
        val r = restore(other, made())
        assertEquals(1, r.code)
        assertTrue("中身の違う画像" in r.err, r.err)
        assertFalse(Files.exists(other.db))
        assertContentEquals(byteArrayOf(9), other.images.resolve(names[0]).readBytes())
    }

    @Test
    fun whatAKilledRunLeftIsRemovedAndNothingElse() {
        val (from, _) = diary("from")
        backups.resolve(".diary_backup_20240101_000000.zip.tmp").writeBytes(byteArrayOf(1))
        val mine = backups.resolve(".mine.zip.tmp").also { it.writeBytes(byteArrayOf(1)) }
        assertEquals(0, backup(from).code)
        assertEquals(2, backups.listDirectoryEntries().size)
        assertTrue(Files.exists(mine))
        Files.delete(mine)

        val to = Place("to")
        val left = Files.createDirectory(to.dir.resolve(".diary-restore-1"))
        left.resolve("diary.db").writeBytes(byteArrayOf(1))
        val other = Files.createDirectory(to.dir.resolve(".diary-restore-mine"))
        other.resolve("note.txt").writeBytes(byteArrayOf(1))
        assertEquals(0, restore(to, made()).code)
        assertFalse(Files.exists(left))
        assertTrue(Files.exists(other.resolve("note.txt")))
    }

    @Test
    fun aMissingImageFileIsReportedNotFatal() {
        val (from, names) = diary("from")
        Files.delete(from.images.resolve(names[1]))
        val b = backup(from)
        assertEquals(0, b.code, b.err)
        assertTrue(names[1] in b.err, b.err)
        val to = Place("to")
        val r = restore(to, made())
        assertEquals(0, r.code, r.err)
        assertTrue(names[1] in r.err, r.err)
        assertEquals(from.rows(), to.rows())
    }

    @Test
    fun otherZipFilesAndBadNamesAreRefused() {
        fun zip(vararg files: Pair<String, String>): Path {
            val o = ByteArrayOutputStream()
            val w = ZipWriter({ b, off, l -> o.write(b, off, l) }, 0)
            for ((n, t) in files) w.add(n, t.encodeToByteArray(), compress = false)
            w.finish()
            return root.resolve("other.zip").also { it.writeBytes(o.toByteArray()) }
        }
        val to = Place("to")
        val export = restore(to, zip("20240315.txt" to "本文"))
        assertEquals(1, export.code)
        assertTrue("インポート" in export.err, export.err)
        val manifest = """{"format":"private_diary_kt backup","version":1,"images":1,"missing_images":[]}"""
        val escape = restore(to, zip("manifest.json" to manifest, "diary.db" to "x", "images/../../evil.png" to "x"))
        assertEquals(1, escape.code)
        assertTrue("unexpected entry" in escape.err, escape.err)
        for (v in listOf("0", "3", "\"2\"")) {
            val newer = restore(to, zip("manifest.json" to manifest.replace("\"version\":1", "\"version\":$v")))
            assertTrue("新しい diary" in newer.err, newer.err)
        }
        assertTrue(to.dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun mistakesMakeNothing() {
        val empty = Place("empty")
        val none = backup(empty)
        assertEquals(1, none.code)
        assertTrue("日記がまだありません" in none.err, none.err)
        assertTrue(empty.dir.listDirectoryEntries().isEmpty(), "no empty DB is made")
        val (from, _) = diary("from")
        assertEquals(1, backup(from, root.resolve("typo")).code)
        assertFalse(Files.exists(root.resolve("typo")))
        assertEquals(2, run { o, e -> BackupCommand(o, e).run(from.args, emptyMap()) }.code)
        Database.open(from.db).use {
            val locked = backup(from)
            assertEquals(1, locked.code)
            assertTrue("サーバーを止めて" in locked.err, locked.err)
        }
        assertTrue(backups.listDirectoryEntries().isEmpty())
    }

    // --- with a passphrase ---

    private val words = "とても長い合言葉です よ"

    private fun lines(s: String) = "$s\n".encodeToByteArray().inputStream()
    private fun encrypted(p: Place, passphrase: String = words) =
        run { o, e -> BackupCommand(o, e, lines(passphrase), logN = 1).run(listOf("--encrypt", backups.toString()) + p.args, emptyMap()) }
    private fun restore(p: Place, file: Path, passphrase: String) = run { o, e -> RestoreCommand(o, e, lines(passphrase)).run(listOf(file.toString()) + p.args, emptyMap()) }

    @Test
    fun anEncryptedBackupComesBackWithItsPassphraseOnly() {
        val (from, names) = diary("from")
        val b = encrypted(from)
        assertEquals(0, b.code, b.err)
        assertTrue("合言葉を忘れると" in b.out && "そのまま読める" !in b.out, b.out)
        val file = made()
        assertTrue(Regex("diary_backup_\\d{8}_\\d{6}\\.zip\\.age").matches(file.name), file.name)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        // Neither a ZIP nor the stored image can be seen in it.
        val bytes = file.readBytes()
        assertFalse(String(bytes, Charsets.ISO_8859_1).let { "PK\u0003\u0004" in it || "diary.db" in it || names[0] in it })

        val to = Place("to")
        for (wrong in listOf("違う合言葉です違う", "")) {
            val r = restore(to, file, wrong)
            assertEquals(1, r.code)
            assertTrue("合言葉が違う" in r.err, r.err)
            assertTrue(to.dir.listDirectoryEntries().isEmpty())
        }
        val r = restore(to, file, words)
        assertEquals(0, r.code, r.err)
        assertEquals(from.rows(), to.rows())
        for (n in names) assertContentEquals(from.images.resolve(n).readBytes(), to.images.resolve(n).readBytes())
    }

    @Test
    fun theTerminalAsksTwiceForANewPassphrase() {
        val (from, _) = diary("from")
        fun answers(vararg a: String): Pair<MutableList<String>, (String) -> CharArray?> {
            val asked = ArrayList<String>()
            return asked to { p -> a.getOrNull(asked.size)?.toCharArray().also { asked += p } }
        }
        val none = java.io.InputStream.nullInputStream()
        val (_, differ) = answers(words, "$words ")
        val r = run { o, e -> BackupCommand(o, e, none, differ, logN = 1).run(listOf(backups.toString(), "--encrypt") + from.args, emptyMap()) }
        assertEquals(1, r.code)
        assertTrue("一致しません" in r.err, r.err)
        for (weak in listOf("short", "")) {
            val w = encrypted(from, weak)
            assertEquals(1, w.code)
            assertTrue("合言葉は12文字以上" in w.err, w.err)
        }
        assertTrue(backups.listDirectoryEntries().isEmpty())
        val (asked, same) = answers(words, words)
        assertEquals(0, run { o, e -> BackupCommand(o, e, none, same, logN = 1).run(listOf(backups.toString(), "--encrypt") + from.args, emptyMap()) }.code)
        assertEquals(2, asked.size)
        val (once, one) = answers(words)
        assertEquals(0, run { o, e -> RestoreCommand(o, e, none, one).run(listOf(made().toString()) + Place("to").args, emptyMap()) }.code)
        assertEquals(1, once.size)
    }

    @Test
    fun damageInAnEncryptedBackupIsRefusedAndLeavesNothing() {
        val (from, _) = diary("from")
        backups.resolve(".diary_backup_20240101_000000.zip.age.tmp").writeBytes(byteArrayOf(1))
        assertEquals(0, encrypted(from).code)
        val good = made().readBytes() // and so the unfinished one is gone
        val bad = root.resolve("bad.age")
        val to = Place("to")
        for (at in 200 until good.size step good.size / 20) {
            bad.writeBytes(good.copyOf().also { it[at] = (it[at] + 1).toByte() })
            val r = restore(to, bad, words)
            assertEquals(1, r.code, "byte $at")
            assertTrue("壊れている" in r.err, r.err)
            assertTrue(to.dir.listDirectoryEntries().isEmpty(), "byte $at: ${to.dir.listDirectoryEntries()}")
        }
        bad.writeBytes(good.copyOf(good.size - 1))
        assertTrue("壊れている" in restore(to, bad, words).err)
        bad.writeBytes("age-encryption.org/v1\n-> X25519 abc\n\n--- ${"A".repeat(43)}\n".encodeToByteArray() + ByteArray(40))
        assertTrue("開けない暗号化" in restore(to, bad, words).err)
        assertTrue(to.dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun aBackupThatCannotBeReadBackIsNotKept() {
        val (from, _) = diary("from")
        for (options in listOf(emptyList(), listOf("--encrypt"))) {
            val r = run { o, e ->
                BackupCommand(o, e, lines(words), logN = 1, beforeCheck = { f -> f.writeBytes(f.readBytes().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }) })
                    .run(listOf(backups.toString()) + options + from.args, emptyMap())
            }
            assertEquals(1, r.code)
            assertTrue("読み直すと壊れていました" in r.err, r.err)
            assertTrue(backups.listDirectoryEntries().isEmpty())
        }
    }

    @Test
    fun problemsWithThePassphraseAreToldOnce() {
        val (from, _) = diary("from")
        fun backup(input: ByteArray, prompt: ((String) -> CharArray?)? = null) =
            run { o, e -> BackupCommand(o, e, input.inputStream(), prompt, logN = 1).run(listOf(backups.toString(), "--encrypt") + from.args, emptyMap()) }
        assertEquals("エラー: 入力が UTF-8 ではありません\n", backup(byteArrayOf(-1, 10)).err)
        assertEquals("エラー: 入力がありませんでした\n", backup(ByteArray(0), { null }).err)
        assertEquals("エラー: 出力が画面ではない\n", backup(ByteArray(0), { throw SecretInputException("出力が画面ではない") }).err)
        assertEquals("エラー: メモリが足りないので、やめました\n", backup(ByteArray(0), { throw OutOfMemoryError() }).err)
        assertTrue(backups.listDirectoryEntries().isEmpty())
        // Written twice, the option means the same.
        assertEquals(0, run { o, e -> BackupCommand(o, e, lines(words), logN = 1).run(listOf("--encrypt", backups.toString(), "--encrypt") + from.args, emptyMap()) }.code)
        assertTrue(made().name.endsWith(".zip.age"))
    }
}
