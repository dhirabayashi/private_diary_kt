package diary.lib.db

import diary.lib.db.btree.FileHeader
import diary.lib.db.btree.PageGeometry
import diary.lib.db.catalog.Catalog
import diary.lib.db.exec.Executor
import diary.lib.db.storage.Codec
import diary.lib.db.storage.MemoryPageStore
import diary.lib.db.storage.PagedEngine
import diary.lib.db.storage.PagedState
import diary.lib.db.storage.StateBuilder
import diary.lib.db.storage.StoreState
import diary.lib.db.storage.firstDifference
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/*
 * Moving a DB of storage v1 to v2 (PLAN.md 2.3, "v1 からの移行"). It happens by itself when the DB is
 * opened. A crash at any point leaves files that the next open continues from.
 */

private fun startOf(path: Path, n: Int): ByteArray = Files.newInputStream(path).use { it.readNBytes(n) }

internal fun isV1(path: Path): Boolean = startOf(path, Codec.SNAPSHOT_MAGIC.size).contentEquals(Codec.SNAPSHOT_MAGIC)

private fun readAll(ch: FileChannel): ByteArray {
    val size = ch.size()
    if (size > Int.MAX_VALUE) throw DbIoException("WAL too large")
    val buf = ByteBuffer.allocate(size.toInt())
    while (buf.hasRemaining()) if (ch.read(buf, buf.position().toLong()) < 0) break
    return buf.array().copyOf(buf.position())
}

/** The last committed state of the v1 DB in [files]: its snapshot and the commits in its WAL. Changes nothing. */
internal fun readV1(files: LockedFiles): StoreState {
    val snapshot = Codec.decodeSnapshot(Files.readAllBytes(files.path))
    val wal = readAll(files.wal)
    val magic = Codec.WAL_MAGIC
    if (!wal.copyOf(minOf(wal.size, magic.size)).contentEquals(magic.copyOf(minOf(wal.size, magic.size)))) {
        throw DbCorruptException("${files.walPath} is not a WAL file of this format")
    }
    // Shorter than its magic: new, or a crash while it was being emptied. A torn commit at the end was
    // never acknowledged: scanWal stops before it.
    val records = if (wal.size > magic.size) Codec.scanWal(wal, magic.size).records else emptyList()
    val builder = StateBuilder(snapshot)
    var seq = snapshot.seq
    for (r in records) {
        if (r.seq <= snapshot.seq) continue // already in the snapshot (a crash between writing it and emptying the WAL)
        if (r.seq != seq + 1) throw DbCorruptException("WAL commit ${r.seq} follows $seq")
        try {
            for (op in r.ops) builder.apply(op)
        } catch (e: IllegalStateException) {
            throw DbCorruptException("WAL commit ${r.seq} does not apply: ${e.message}")
        }
        seq = r.seq
    }
    val state = builder.build(seq)
    val catalog = Catalog.load(state.tree(StoreState.SCHEMA_TREE))
    catalog.checkTrees(state.treeIds())
    Executor { catalog }.checkStoredSchema(catalog)
    return state
}

/**
 * Replaces the v1 DB in [files] by one of v2 with the same contents, after checking both. The old DB,
 * with the commits of its WAL, stays beside it as `<path>.v1`, for the owner to delete.
 */
internal fun migrateV1(files: LockedFiles, step: (String) -> Unit) {
    val old = readV1(files)
    // Checked on the old state, so that damage from before is not mistaken for a mistake in the copy.
    val catalog = Catalog.load(old.tree(StoreState.SCHEMA_TREE))
    val problems = Executor { catalog }.integrityCheck(old)
    if (problems != listOf("ok")) throw DbCorruptException("the database was not moved to the new file format, because it is damaged: ${problems.first()}")
    val bytes = try {
        PagedEngine.copyOf(old, MemoryPageStore()).snapshotBytes()
    } catch (e: SqlExecutionException) {
        // Something v2 cannot hold: a key that is too long.
        throw DbException("the database cannot be moved to the new file format, and was left as it is: ${e.message}")
    }
    val copy = PagedState.ofFileBytes(bytes)
    (copy.checkStorage().firstOrNull() ?: firstDifference(old, copy))?.let {
        throw DbException("moving the database to the new file format failed, and it was left as it is: $it")
    }

    keepV1(files, Codec.encodeSnapshot(old))
    step("the old file is kept")
    files.replace(files.path, bytes)
    step("the new file is in place")
}

/** Writes [old] beside the DB. An earlier kept file with other contents (an older diary) is never overwritten. */
private fun keepV1(files: LockedFiles, old: ByteArray) {
    var n = 1
    while (true) {
        val target = keptName(files.path, n)
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            files.replace(target, old)
            return
        }
        // Kept by a migration that was interrupted after this.
        if (Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) && Files.readAllBytes(target).contentEquals(old)) return
        n++
    }
}

private fun keptName(path: Path, n: Int): Path = path.resolveSibling("${path.fileName}.v1" + if (n == 1) "" else "-$n")

/** The old files that migrations from storage v1 left beside the DB at [path]: `<path>.v1`, and rarely more. */
fun Database.Companion.keptV1Files(path: String): List<Path> {
    val db = Path.of(path).toAbsolutePath()
    val name = Regex(Regex.escape("${db.fileName}.v1") + "(-\\d+)?")
    return Files.list(db.parent).use { l -> l.filter { name.matches(it.fileName.toString()) }.sorted().toList() }
}

/**
 * Empties a WAL of v1 beside a DB of v2: a crash came just after the new file was put in place, which
 * has the commits of the WAL. If it does not, the files do not belong together.
 */
internal fun dropV1Wal(files: LockedFiles) {
    val magic = Codec.WAL_MAGIC
    val wal = readV1Wal(files.wal) ?: return
    val last = Codec.scanWal(wal, magic.size).records.lastOrNull()?.seq
    if (last != null && last > FileHeader.decode(startOf(files.path, PageGeometry.MAX_PAGE_SIZE)).seq) {
        throw DbCorruptException("${files.walPath} has commits of the old file format that are not in ${files.path}")
    }
    files.wal.truncate(0) // opening it as a new WAL writes the header and syncs
}

/** All of a v1 WAL; null if it is not one. */
private fun readV1Wal(ch: FileChannel): ByteArray? {
    val magic = Codec.WAL_MAGIC
    val start = ByteBuffer.allocate(magic.size)
    while (start.hasRemaining()) if (ch.read(start, start.position().toLong()) < 0) return null
    return if (start.array().contentEquals(magic)) readAll(ch) else null
}
