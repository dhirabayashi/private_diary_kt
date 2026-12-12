package diary.server.transfer

import diary.framework.data.DataStore
import diary.framework.data.allOf
import diary.framework.data.asc
import diary.framework.data.desc
import diary.framework.data.eq
import diary.framework.data.greaterEq
import diary.framework.data.lessEq
import diary.framework.data.select
import diary.lib.time.DateTime
import diary.lib.zip.Crc32
import diary.lib.zip.ZipWriter
import diary.server.entries.ApiErrors
import diary.server.entries.Entries
import diary.server.entries.Images
import diary.server.images.ImageStore
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.time.Clock

/** A finished export: the ZIP in a temporary file (the caller sends and then deletes it) and its name. */
class ExportFile(val path: Path, val size: Long, val filename: String, val entries: Int = 0, val images: Int = 0)

/**
 * Exports (PLAN.md 1.5, 2.6). The ZIP is written to a temporary file first and then sent with its
 * length, so it never has to fit in memory and a failure part way still gets a JSON error.
 */
class ExportService(
    private val store: DataStore,
    private val files: ImageStore,
    private val temp: TempFiles,
    private val clock: Clock = Clock.System,
) {
    private class Row(val id: Long, val date: String, val body: String)

    /** `GET /api/entries/{date}/export`: the body as `yyyyMMdd.txt`. */
    fun single(date: String): Pair<String, ByteArray> {
        val body = store.read { first(Entries.select(Entries.body).where(Entries.date eq date)) { it[Entries.body] } } ?: throw ApiErrors.notFound()
        return date.replace("-", "") + ".txt" to body.encodeToByteArray()
    }

    /** `GET /api/export?from&to`: every entry in the range (newest first) with its images. */
    fun zip(from: String, to: String): ExportFile {
        val where = allOf(listOfNotNull(
            from.takeIf { it.isNotEmpty() }?.let { Entries.date greaterEq it },
            to.takeIf { it.isNotEmpty() }?.let { Entries.date lessEq it },
        ))
        // One snapshot for the rows; the image files are immutable once written.
        val (rows, images) = store.read {
            val rows = list(Entries.select(Entries.id, Entries.date, Entries.body).where(where).orderBy(Entries.date.desc())) { Row(it[Entries.id], it[Entries.date], it[Entries.body]) }
            val images = rows.associate { r ->
                r.id to list(Images.select(Images.filename, Images.originalName).where(Images.entryId eq r.id).orderBy(Images.sortOrder.asc(), Images.id.asc())) {
                    it[Images.filename] to it[Images.originalName]
                }
            }
            rows to images
        }
        val now = DateTime.ofInstant(clock.now(), DateTime.JST)
        val today = now.date.toCompactString()
        val fromLabel = from.takeIf { it.isNotEmpty() }?.replace("-", "") ?: rows.lastOrNull()?.date?.replace("-", "") ?: today
        val toLabel = to.takeIf { it.isNotEmpty() }?.replace("-", "") ?: rows.firstOrNull()?.date?.replace("-", "") ?: today
        val name = "diary_export_${fromLabel}_$toLabel.zip"

        val path = temp.create("export-", ".zip")
        try {
            FileChannel.open(path, StandardOpenOption.WRITE).use { ch ->
                val w = ZipWriter({ b, o, l -> val bb = ByteBuffer.wrap(b, o, l); while (bb.hasRemaining()) ch.write(bb) },
                    ZipWriter.dosTime(now.date.year, now.date.month, now.date.day, now.hour, now.minute, now.second))
                val names = HashSet<String>()
                for (r in rows) {
                    val compact = r.date.replace("-", "")
                    w.add(unique("$compact.txt", names), r.body.encodeToByteArray())
                    for ((file, original) in images[r.id].orEmpty()) {
                        val p = files.pathOf(file) ?: throw IOException("bad stored image name $file")
                        val data = Files.readAllBytes(p) // at most one image (20MB) at a time
                        w.add(unique("images/$compact/$original", names), data.size.toLong(), Crc32.of(data)) { it.write(data, 0, data.size) }
                    }
                }
                w.finish()
            }
            return ExportFile(path, Files.size(path), name, rows.size, images.values.sumOf { it.size })
        } catch (e: Throwable) {
            Files.deleteIfExists(path)
            throw e
        }
    }

    /** [name], or with ` (2)`, ` (3)`… before the extension when it is already in the archive (PLAN.md 1.5). */
    private fun unique(name: String, used: MutableSet<String>): String {
        if (used.add(name)) return name
        val slash = name.lastIndexOf('/')
        val dot = name.lastIndexOf('.').takeIf { it > slash + 1 } ?: name.length
        var n = 2
        while (true) {
            val candidate = name.substring(0, dot) + " ($n)" + name.substring(dot)
            if (used.add(candidate)) return candidate
            n++
        }
    }
}
