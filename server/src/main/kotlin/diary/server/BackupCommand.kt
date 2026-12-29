package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.data.MigrationException
import diary.framework.data.SchemaMismatchException
import diary.lib.db.Database
import diary.lib.db.DbException
import diary.lib.db.DbLockedException
import diary.lib.db.SqlValue
import diary.lib.db.open
import diary.lib.fs.Durability
import diary.lib.fs.OwnerOnly
import diary.lib.json.JsonArray
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.json.JsonSyntaxException
import diary.lib.json.JsonWriter
import diary.lib.security.Age
import diary.lib.security.AgeException
import diary.lib.security.AgeReader
import diary.lib.security.AgeWriter
import diary.lib.time.DateTime
import diary.lib.zip.Crc32
import diary.lib.zip.FileAccess
import diary.lib.zip.RandomAccess
import diary.lib.zip.ZipEntry
import diary.lib.zip.ZipException
import diary.lib.zip.ZipLimits
import diary.lib.zip.ZipReader
import diary.lib.zip.ZipWriter
import diary.server.auth.PasswordPolicy
import diary.server.images.ImageStore
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock

/*
 * `diary backup [--encrypt] <folder>` and `diary restore <file>` (PLAN.md 2.4): the whole diary in one ZIP file.
 *
 *   manifest.json     what this is, when it was made, how many entries and images it has
 *   diary.db          the DB as one file (nothing is left in a WAL)
 *   images/<name>     the image files under their stored names
 *
 * With `--encrypt` the ZIP is inside a file of the age format, which opens with a passphrase ([Age]).
 *
 * Unlike the export, it keeps everything (times, versions, IDs, the login), and restores it exactly.
 * Both commands open the DB themselves, so the server must be stopped, as for `diary passwd`.
 */
private const val FORMAT = "private_diary_kt backup"

/** Version 1 has a DB of storage v1, version 2 one of storage v2. Both can be restored: opening the DB moves it to v2. */
private const val FORMAT_VERSION = 2L
private val READABLE_VERSIONS = 1L..FORMAT_VERSION
private const val MANIFEST = "manifest.json"
private const val DB = "diary.db"
private const val IMAGES = "images/"
private const val ENCRYPT = "--encrypt"

/** The start of the name of the folder a restore works in, beside the DB. */
private const val WORK = ".diary-restore-"

/** A problem to tell the user in these words. */
private class BackupException(message: String) : Exception(message)

/** What the two commands share: their arguments, messages, and how failures end. */
abstract class BackupCommands internal constructor(private val out: OutputStream, private val err: OutputStream, input: InputStream, prompt: ((String) -> CharArray?)?) {
    private val secrets = SecretInput(input, prompt)

    /** Runs [block] with a passphrase as bytes and wipes them; [ask] says how to get it. */
    protected fun <T> withPassphrase(ask: (SecretInput) -> CharArray, check: (CharArray) -> String?, block: (ByteArray) -> T): T {
        val chars = try { ask(secrets) } catch (e: SecretInputException) { throw BackupException(e.message!!) }
        val bytes = try {
            check(chars)?.let { throw BackupException(it) }
            String(chars).encodeToByteArray()
        } finally {
            chars.fill('\u0000')
        }
        try { return block(bytes) } finally { bytes.fill(0) }
    }

    protected fun say(s: String) { out.write((s + "\n").encodeToByteArray()); out.flush() }
    protected fun warn(s: String) { err.write(("注意: $s\n").encodeToByteArray()); err.flush() }
    private fun error(s: String) { err.write(("エラー: $s\n").encodeToByteArray()); err.flush() }

    /** The first argument is [usage]'s file or folder; the rest are settings like the server's. */
    internal fun start(args: List<String>, env: Map<String, String>, usage: String, block: (String, Path, ImageStore) -> Unit): Int {
        val target = args.firstOrNull()?.takeIf { it.isNotEmpty() && !it.startsWith("--") }
        if (target == null) {
            error("使い方: $usage")
            return 2
        }
        val reader = ConfigReader(ConfigSource(env, args.drop(1)))
        val dbPath = reader.string("DIARY_DB_PATH", cli = "db", default = DataDir.DB)
        val imageDir = reader.string("DIARY_IMAGE_DIR", cli = "image-dir", default = DataDir.IMAGES)
        try {
            reader.finish()
            block(target, Path.of(dbPath).toAbsolutePath(), ImageStore(Path.of(imageDir)))
            return 0
        } catch (e: ConfigException) {
            error(e.message ?: "invalid arguments")
            return 2
        } catch (e: BackupException) {
            error(e.message!!)
        } catch (_: DbLockedException) {
            error("DB を開けません: サーバー（または SQL シェル）が使用中です。サーバーを止めてから実行してください（$dbPath）")
        } catch (e: DbException) {
            error("DB を開けません: ${e.message}")
        } catch (e: InvalidPathException) {
            error("パスが正しくありません: ${e.message}")
        } catch (e: IOException) {
            error("ファイルを読み書きできません: $e")
        } catch (_: OutOfMemoryError) {
            error("メモリが足りないので、やめました")
        }
        return 1
    }
}

private fun FileChannel.writeAll(b: ByteArray, off: Int = 0, len: Int = b.size) {
    val buf = ByteBuffer.wrap(b, off, len)
    while (buf.hasRemaining()) write(buf)
}

/**
 * Runs [block], then [clean], which removes its unfinished files (they hold the diary in plain text).
 * [clean] also runs on Ctrl-C and SIGTERM, when `finally` does not. After a SIGKILL or a power loss
 * the next run removes them.
 */
private fun <T> cleaning(clean: () -> Unit, block: () -> T): T {
    val stopping = AtomicBoolean()
    val hook = Thread {
        stopping.set(true)
        // [block] is still running and may make one more file in between.
        repeat(20) {
            try { clean() } catch (_: IOException) { }
            Thread.sleep(5)
        }
    }
    Runtime.getRuntime().addShutdownHook(hook)
    try {
        return block()
    } catch (e: Throwable) {
        // It failed because the hook took its files away, not because a backup is damaged: say
        // nothing, the process ends as soon as the hook is done.
        if (stopping.get()) Thread.sleep(10_000)
        throw e
    } finally {
        try {
            Runtime.getRuntime().removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
            // Already shutting down.
        }
        clean()
    }
}

/** The stored names of the images the diary refers to. */
private fun imageNames(db: Database): List<String> = db.withConnection { c ->
    c.queryList("SELECT filename FROM images ORDER BY id").map { (it[0] as SqlValue.Text).value }.distinct()
}

private fun count(db: Database): Long = db.withConnection { c -> (c.queryList("SELECT COUNT(*) FROM entries")[0][0] as SqlValue.Int).value }

/** A backup may be larger than an upload is allowed to be. */
private fun reader(file: RandomAccess) = ZipReader(file, ZipLimits(maxEntries = 10_000_000, maxTotalUncompressed = Long.MAX_VALUE))

/** An encrypted backup as the ZIP file in it. */
private class DecryptedAccess(file: FileAccess, passphrase: ByteArray) : RandomAccess {
    private val age = AgeReader(file.size, passphrase) { at, b -> file.readFully(at, b) }
    override val size: Long get() = age.size
    override fun readFully(position: Long, buf: ByteArray, off: Int, len: Int) {
        if (position < 0 || position > size - len) throw ZipException("read past the end of the archive")
        try {
            age.read(position, buf, off, len)
        } catch (e: AgeException) {
            throw ZipException(e.message!!)
        }
    }
}

/**
 * `diary backup <folder>`: writes `diary_backup_<date>_<time>.zip` there, and reads it back to check it.
 * With `--encrypt` it is `….zip.age` and needs a passphrase. The contents are encrypted on the way to
 * the file, and decrypted in memory for the check: nothing readable is ever on the disk.
 */
class BackupCommand(
    out: OutputStream, err: OutputStream, input: InputStream = InputStream.nullInputStream(), prompt: ((String) -> CharArray?)? = null,
    /** The cost of the passphrase's key (lower only in tests). */
    private val logN: Int = Age.LOG_N,
    /** Runs on the written file before it is read back (only in tests). */
    private val beforeCheck: (Path) -> Unit = {},
) : BackupCommands(out, err, input, prompt) {
    fun run(args: List<String>, env: Map<String, String>, clock: Clock = Clock.System): Int =
        start(args.filter { it != ENCRYPT }, env, "diary backup [$ENCRYPT] <保存先のフォルダ>") { target, dbPath, images ->
            val folder = Path.of(target).toAbsolutePath().normalize()
            if (!Files.isDirectory(folder)) throw BackupException("保存先のフォルダがありません: $folder")
            // Opening a DB that does not exist would make an empty one.
            if (!Files.exists(dbPath)) throw BackupException("日記がまだありません: $dbPath")
            fun write(passphrase: ByteArray?) = Database.open(dbPath).use { db -> write(db, images, folder, clock, passphrase) }
            if (ENCRYPT !in args) write(null)
            else withPassphrase({ it.new("バックアップの合言葉: ") }, { PasswordPolicy.problem(it, "合言葉") }, ::write)
        }

    private fun write(db: Database, images: ImageStore, folder: Path, clock: Clock, passphrase: ByteArray?) {
        val now = DateTime.ofInstant(clock.now(), DateTime.JST)
        fun two(n: Int) = n.toString().padStart(2, '0')
        val file = folder.resolve("diary_backup_${now.date.toCompactString()}_${two(now.hour)}${two(now.minute)}${two(now.second)}.zip${if (passphrase == null) "" else ".age"}")
        if (Files.exists(file)) throw BackupException("同じ名前のファイルがすでにあります: $file")

        val bytes = db.snapshotBytes()
        val (present, missing) = imageNames(db).partition { n -> images.pathOf(n)?.let { Files.isRegularFile(it) } == true }
        val entries = count(db)
        val manifest = JsonWriter().beginObject()
            .name("format").value(FORMAT).name("version").value(FORMAT_VERSION)
            .name("created_at").value(now.formatRfc3339())
            .name("entries").value(entries).name("images").value(present.size)
            .name("missing_images").beginArray().also { w -> missing.forEach { w.value(it) } }.endArray()
            .endObject().toString().encodeToByteArray()

        Files.newDirectoryStream(folder).use { s -> for (p in s) if (UNFINISHED.matches(p.fileName.toString())) Files.deleteIfExists(p) }
        val tmp = folder.resolve(".${file.fileName}.tmp")
        val written = HashMap<String, Long>() // name → CRC
        cleaning({ Files.deleteIfExists(tmp) }) {
            FileChannel.open(tmp, setOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE), *OwnerOnly.fileIn(folder)).use { ch ->
                val age = passphrase?.let { AgeWriter(it, { b, o, l -> ch.writeAll(b, o, l) }, logN) }
                val zip = ZipWriter({ b, o, l -> if (age != null) age.write(b, o, l) else ch.writeAll(b, o, l) },
                    ZipWriter.dosTime(now.date.year, now.date.month, now.date.day, now.hour, now.minute, now.second))
                fun add(name: String, data: ByteArray, compress: Boolean) {
                    val crc = Crc32.of(data)
                    written[name] = crc
                    zip.add(name, data, compress, crc)
                }
                add(MANIFEST, manifest, compress = true)
                add(DB, bytes, compress = true)
                for (n in present) add(IMAGES + n, Files.readAllBytes(images.pathOf(n)!!), compress = false) // one image at a time
                zip.finish()
                age?.finish()
                Durability.syncFile(ch)
            }
            beforeCheck(tmp)
            check(tmp, written, passphrase)
            Files.move(tmp, file)
            try {
                Durability.syncDirectory(folder)
            } catch (_: IOException) {
                // Some file systems (external and network drives) cannot; the file itself is synced.
            }
        }
        say("バックアップを作りました: $file")
        say("日記 $entries 件、画像 ${present.size} 枚。読み直して、壊れていないことを確かめました")
        if (missing.isNotEmpty()) warn("画像 ${missing.size} 枚は、ファイルがないので入っていません: ${missing.joinToString("、")}")
        if (passphrase == null) say("日記の本文がそのまま読めるファイルです。人に見られない場所に置いてください")
        else say("合言葉で暗号化しました。合言葉を忘れると、だれにも（diary にも）戻せません")
    }

    /** Reads the finished file back: every entry is there, with the bytes that were meant. */
    private fun check(file: Path, written: Map<String, Long>, passphrase: ByteArray?) {
        try {
            FileAccess(file).use { f ->
                val zip = reader(if (passphrase == null) f else DecryptedAccess(f, passphrase))
                if (zip.entries.associate { it.name to it.crc } != written) throw ZipException("the contents differ")
                for (e in zip.entries) zip.read(e, { _, _, _ -> })
            }
        } catch (e: AgeException) {
            throw BackupException("書いたバックアップを読み直すと壊れていました。保存先のディスクを確かめてください（${e.message}）")
        } catch (e: ZipException) {
            throw BackupException("書いたバックアップを読み直すと壊れていました。保存先のディスクを確かめてください（${e.message}）")
        }
    }

    private companion object {
        /** What a killed backup leaves in the folder. */
        val UNFINISHED = Regex("\\.diary_backup_\\d{8}_\\d{6}\\.zip(\\.age)?\\.tmp")
    }
}

/**
 * `diary restore <file>`: puts a backup back where there is no diary yet. Everything is checked before
 * anything is put in place; the DB comes last, so an interrupted restore can simply be run again.
 */
class RestoreCommand(
    out: OutputStream, err: OutputStream, input: InputStream = InputStream.nullInputStream(), prompt: ((String) -> CharArray?)? = null,
) : BackupCommands(out, err, input, prompt) {
    fun run(args: List<String>, env: Map<String, String>, clock: Clock = Clock.System): Int =
        start(args, env, "diary restore <バックアップのファイル>") { target, dbPath, images ->
            val file = Path.of(target).toAbsolutePath().normalize()
            if (!Files.isRegularFile(file)) throw BackupException("バックアップのファイルがありません: $file")
            val wal = dbPath.resolveSibling("${dbPath.fileName}-wal")
            val current = listOf(dbPath, wal).filter { Files.exists(it) }
            if (current.isNotEmpty()) {
                // The latest changes may be only in the WAL: the two files must stay together.
                val how = if (dbPath.parent == DataDir.dir.toAbsolutePath()) "${dbPath.parent} のフォルダの名前を変えてください"
                else "${current.joinToString(" と ")} を${if (current.size > 1) "一緒に" else ""}別の場所へ移してください"
                throw BackupException("今の日記があるので、戻しませんでした。戻すときは、先に $how")
            }
            val parentExisted = Files.exists(dbPath.parent)
            DataDir.prepare(dbPath.toString())
            if (!Files.isDirectory(dbPath.parent)) throw BackupException("DB を置くフォルダがありません: ${dbPath.parent}")
            try {
                FileAccess(file).use { f ->
                    val start = ByteArray(minOf(f.size, Age.MAGIC.size.toLong()).toInt()).also { f.readFully(0, it) }
                    if (!AgeReader.recognizes(start)) restore(reader(f), dbPath, images, clock)
                    else withPassphrase({ it.existing("バックアップの合言葉: ") }, { null }) { restore(reader(DecryptedAccess(f, it)), dbPath, images, clock) }
                }
            } catch (_: AgeException.WrongPassphrase) {
                throw BackupException("合言葉が違うか、ファイルの先頭が壊れているので、戻しませんでした")
            } catch (e: AgeException.Unsupported) {
                throw BackupException("diary では開けない暗号化のファイルです（${e.message}）")
            } catch (e: AgeException.Damaged) {
                throw BackupException("バックアップのファイルが壊れているか、バックアップではありません（${e.message}）")
            } catch (e: ZipException) {
                throw BackupException("バックアップのファイルが壊れているか、バックアップではありません（${e.message}）")
            } finally {
                // A refused backup leaves nothing, not even the folder made for it.
                if (!parentExisted) try { Files.deleteIfExists(dbPath.parent) } catch (_: DirectoryNotEmptyException) { }
            }
        }

    /** Removes the work folder [dir] and the files a DB makes in it, nothing else. */
    private fun removeWork(dir: Path) {
        for (n in listOf(DB, "$DB-wal", "$DB-tmp", "$DB.v1")) Files.deleteIfExists(dir.resolve(n))
        try {
            Files.deleteIfExists(dir)
        } catch (_: DirectoryNotEmptyException) {
            // Not only ours: kept.
        }
    }

    private class Manifest(val images: Long, val missing: Set<String>)

    private fun manifest(zip: ZipReader, entry: ZipEntry?): Manifest {
        val notBackup = "diary backup で作ったファイルではありません（画面のエクスポートの ZIP は、画面のインポートで取り込みます）"
        if (entry == null) throw BackupException(notBackup)
        val json = try {
            JsonParser.parse(zip.readBytes(entry, 64L * 1024 * 1024).decodeToString()) as? JsonObject
        } catch (_: JsonSyntaxException) {
            null
        }
        if ((json?.get("format") as? JsonString)?.value != FORMAT) throw BackupException(notBackup)
        val version = (json["version"] as? JsonNumber)?.toLongOrNull()
        if (version == null || version !in READABLE_VERSIONS) throw BackupException("このバージョンの diary では戻せない形式です（形式 $version）。新しい diary を使ってください")
        val images = (json["images"] as? JsonNumber)?.toLongOrNull() ?: throw ZipException("bad manifest")
        val missing = (json["missing_images"] as? JsonArray)?.items?.map { (it as? JsonString)?.value ?: throw ZipException("bad manifest") }
        return Manifest(images, missing.orEmpty().toSet())
    }

    private fun restore(zip: ZipReader, dbPath: Path, images: ImageStore, clock: Clock) {
        val byName = zip.entries.associateBy { it.name }
        if (byName.size != zip.entries.size) throw ZipException("a name appears twice")
        val manifest = manifest(zip, byName[MANIFEST])
        val dbEntry = byName[DB] ?: throw ZipException("no $DB")
        // Only names the image store makes: none can lead out of its folder.
        val files = (byName.keys - MANIFEST - DB).associateBy { it.removePrefix(IMAGES) }
        files.forEach { (n, full) -> if (full != IMAGES + n || !ImageStore.isStoredName(n)) throw ZipException("unexpected entry $full") }
        if (files.size.toLong() != manifest.images) throw ZipException("${files.size} images instead of ${manifest.images}")

        // Beside the DB, so that the last step is a rename; not in tmp/, which the server empties.
        Files.newDirectoryStream(dbPath.parent, "$WORK*").use { s -> for (p in s) if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) removeWork(p) }
        val work = Files.createTempDirectory(dbPath.parent, WORK, *OwnerOnly.directoryIn(dbPath.parent))
        cleaning({ removeWork(work) }) {
            val copy = work.resolve(DB)
            FileChannel.open(copy, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), *OwnerOnly.fileIn(work)).use { ch ->
                zip.read(dbEntry, { b, o, l -> ch.writeAll(b, o, l) })
                Durability.syncFile(ch)
            }
            val (entries, names) = inspect(copy, clock)
            val lost = names.filter { it !in files }
            lost.firstOrNull { it !in manifest.missing }?.let { throw ZipException("the image $it is missing") }
            // All of the images are read once before the first is put in place.
            for ((n, full) in files) {
                val e = byName.getValue(full)
                zip.read(e, { _, _, _ -> })
                val there = images.pathOf(n)!!
                if (Files.exists(there) && !same(there, e)) throw BackupException("同じ名前で中身の違う画像があるので、戻しませんでした: $there")
            }
            for ((n, full) in files) images.restore(n) { ch -> zip.read(byName.getValue(full), { b, o, l -> ch.writeAll(b, o, l) }) }
            Files.move(copy, dbPath) // fails if a DB has appeared meanwhile
            Durability.syncDirectory(dbPath.parent)
            say("バックアップから戻しました: 日記 $entries 件、画像 ${files.size} 枚（$dbPath）")
            if (lost.isNotEmpty()) warn("画像 ${lost.size} 枚は、バックアップを作ったときからファイルがありませんでした: ${lost.joinToString("、")}")
        }
    }

    /** Opens the copy of the DB as the server would (checksum, move to storage v2, migrations, schema); its entries and image names. */
    private fun inspect(copy: Path, clock: Clock): Pair<Long, List<String>> = try {
        Database.open(copy).use { db ->
            openDataStore(db, clock)
            val problems = db.withConnection { c -> c.queryList("PRAGMA integrity_check").map { (it[0] as SqlValue.Text).value } }
            if (problems != listOf("ok")) throw ZipException("the DB is damaged: ${problems.first()}")
            count(db) to imageNames(db)
        }
    } catch (e: MigrationException) {
        throw BackupException("バックアップの DB を、この diary では使えません: ${e.message}")
    } catch (e: SchemaMismatchException) {
        throw BackupException("バックアップの DB を、この diary では使えません: ${e.message}")
    } catch (e: DbException) {
        throw ZipException("the DB cannot be opened: ${e.message}")
    }

    private fun same(file: Path, e: ZipEntry): Boolean =
        Files.isRegularFile(file) && Files.size(file) == e.size && Crc32.of(Files.readAllBytes(file)) == e.crc
}
