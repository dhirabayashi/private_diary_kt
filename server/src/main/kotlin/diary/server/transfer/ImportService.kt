package diary.server.transfer

import diary.framework.data.DataStore
import diary.framework.data.Session
import diary.framework.data.eq
import diary.framework.data.select
import diary.framework.web.ApiException
import diary.lib.image.ImageCleaner
import diary.lib.image.ImageFormat
import diary.lib.image.InvalidImageException
import diary.lib.time.DateTime
import diary.lib.zip.ZipEntry
import diary.lib.zip.ZipException
import diary.lib.zip.ZipLimits
import diary.lib.zip.ZipReader
import diary.server.entries.ApiErrors
import diary.server.entries.Entries
import diary.server.entries.Images
import diary.server.entries.Messages
import diary.server.images.ImageStore
import diary.shared.EntryDate
import diary.shared.EntryDto
import diary.shared.GoText
import kotlin.time.Clock

/** The result of a ZIP import: the original's fields, then the image fields this version adds (PLAN.md 2.6). */
class ZipImportResult(
    val imported: Int,
    val skipped: List<Pair<String, String>>,
    val imagesImported: Int,
    val imagesSkipped: List<Pair<String, String>>,
)

/**
 * Importing text files and ZIP archives (PLAN.md 1.5, 2.6). Text follows the original exactly; the
 * images of an export (`images/yyyyMMdd/<name>`) are imported too, with the entry they belong to.
 */
class ImportService(
    private val store: DataStore,
    private val files: ImageStore,
    private val clock: Clock = Clock.System,
    private val maxImageBytes: Long = 20L * 1024 * 1024,
    private val maxTextBytes: Long = 10L * 1024 * 1024,
    private val zipLimits: ZipLimits = ZipLimits(),
    /** Free bytes where the images go. */
    private val imageSpace: () -> Long = { Long.MAX_VALUE },
) {
    private fun now() = DateTime.ofInstant(clock.now(), DateTime.JST)

    companion object {
        /** The original's `ParseImportFilename`: `yyyyMMdd.txt` (a valid date, year 0000 included) → `yyyy-MM-dd`. */
        fun dateOfFilename(name: String): String? {
            if (!name.endsWith(".txt")) return null
            val base = name.removeSuffix(".txt")
            if (base.length != 8) return null
            val date = base.substring(0, 4) + "-" + base.substring(4, 6) + "-" + base.substring(6, 8)
            return if (EntryDate.isValid(date)) date else null
        }

        /** Go's `path.Base`. */
        fun pathBase(p: String): String {
            if (p.isEmpty()) return "."
            val t = p.trimEnd('/')
            if (t.isEmpty()) return "/"
            return t.substringAfterLast('/')
        }

        private const val MAX_NAME = 255

        /**
         * An image name from the archive, as `original_name`: no control characters, at most 255 code
         * points. A longer one is cut before its extension, which says what format the image is.
         */
        fun cleanName(name: String): String {
            val s = withoutControls(name)
            if (GoText.runeCount(s) <= MAX_NAME) return s
            val ext = s.substring(s.lastIndexOf('.').coerceAtLeast(0))
            val room = MAX_NAME - GoText.runeCount(ext)
            return if (room > 0) GoText.takeRunes(s, room) + ext else GoText.takeRunes(s, MAX_NAME)
        }

        private fun withoutControls(name: String): String {
            val sb = StringBuilder()
            var i = 0
            while (i < name.length) {
                val c = name[i]
                val cp = if (c.isHighSurrogate() && i + 1 < name.length) 0x10000 + ((c.code - 0xD800) shl 10) + (name[i + 1].code - 0xDC00) else c.code
                val n = if (cp >= 0x10000) 2 else 1
                if (!(cp < 0x20 || cp in 0x7F..0x9F)) { sb.append(name, i, i + n) }
                i += n
            }
            return sb.toString()
        }

        private const val ALREADY_EXISTS = "その日付にはすでに日記が存在します。上書きしますか？"
    }

    private fun Session.findByDate(date: String) =
        first(Entries.select(Entries.id, Entries.version, Entries.createdAt).where(Entries.date eq date)) { Triple(it[Entries.id], it[Entries.version], it[Entries.createdAt]) }

    // --- one text file (POST /api/import) ---

    /**
     * The original's text import: [filename] must be `yyyyMMdd.txt`; an existing entry is replaced
     * only with [overwrite] (else 409 ALREADY_EXISTS), through the version check.
     */
    fun importText(filename: String, bytes: ByteArray, overwrite: Boolean): EntryDto {
        val date = dateOfFilename(filename) ?: throw ApiException(400, "INVALID_FILE", "不正なファイル名です")
        // Go keeps the bytes as they are; invalid UTF-8 shows as U+FFFD in its JSON. Text here is Unicode.
        val body = bytes.decodeToString()
        val now = now()
        return store.transaction {
            val existing = findByDate(date)
            if (existing != null && !overwrite) throw ApiException(409, "ALREADY_EXISTS", ALREADY_EXISTS)
            if (existing != null) {
                val (id, version, createdAt) = existing
                val ok = updateVersioned(Entries, Entries.version, version, Entries.date eq date) {
                    it[Entries.body] = body
                    it[Entries.updatedAt] = now.formatRfc3339()
                }
                if (!ok) {
                    val current = findByDate(date) ?: throw ApiErrors.notFound()
                    throw ApiErrors.versionConflict(current.second)
                }
                EntryDto(id, date, body, version + 1, "", emptyList(), stored(createdAt), now.formatRfc3339Nano())
            } else {
                val stamp = now.formatRfc3339()
                val id = insert(Entries) {
                    it[Entries.date] = date
                    it[Entries.body] = body
                    it[Entries.version] = 1
                    it[Entries.createdAt] = stamp
                    it[Entries.updatedAt] = stamp
                }
                EntryDto(id, date, body, 1, "", emptyList(), now.formatRfc3339Nano(), now.formatRfc3339Nano())
            }
        }
    }

    private fun stored(s: String) = (DateTime.parseRfc3339OrNull(s) ?: error("bad stored time $s")).formatRfc3339Nano()

    // --- a ZIP archive (POST /api/import/zip) ---

    private class ImageCandidate(val index: Int, val entry: ZipEntry, val date: String, val name: String)

    /**
     * Imports a ZIP archive already on disk. Texts as the original: by file name anywhere except under
     * `images/`; an existing date is skipped (`already_exists`); any other error stops the import with
     * what came before committed. Images go with the entry created from the same archive, both in one
     * transaction; problems with an image are reported and do not stop the import.
     */
    fun importZip(archive: diary.lib.zip.RandomAccess): ZipImportResult {
        val zip = try {
            ZipReader(archive, zipLimits)
        } catch (_: ZipException) {
            throw ApiException(400, "INVALID_ZIP", "ZIPファイルが読み込めません")
        }
        val texts = ArrayList<Pair<String, ZipEntry>>()
        val images = ArrayList<ImageCandidate>()
        val imageProblems = ArrayList<Pair<Int, Pair<String, String>>>()
        for ((i, e) in zip.entries.withIndex()) {
            if (e.isDirectory) continue
            val segs = e.name.split('/')
            val underImages = segs.firstOrNull() == "images" || (segs.size >= 2 && segs[1] == "images")
            if (!underImages) {
                dateOfFilename(pathBase(e.name))?.let { texts += it to e }
                continue
            }
            val rest = if (segs[0] == "images") segs.drop(1) else segs.drop(2)
            // The image's own name may have ':' and '\' (an export writes it as it is): it is only kept as
            // original_name, never used as a path.
            val unsafe = segs[0].isEmpty() || segs.dropLast(1).any { '\\' in it || ':' in it } || segs.any { it == ".." || it == "." }
            val date = rest.getOrNull(0)?.let { dateOfFilename("$it.txt") }
            val name = rest.getOrNull(1)?.let { cleanName(it) }
            if (unsafe || rest.size != 2 || date == null || name.isNullOrEmpty()) {
                imageProblems += i to (e.name to "invalid_path")
                continue
            }
            images += ImageCandidate(i, e, date, name)
        }
        // Checked before anything is imported: text sizes, and room for the images.
        texts.firstOrNull { it.second.size > maxTextBytes }?.let {
            throw ApiException(413, "FILE_TOO_LARGE", "ファイルサイズが大きすぎます（上限${maxTextBytes / (1024 * 1024)}MB）")
        }
        val imageBytes = images.filter { it.entry.size <= maxImageBytes }.sumOf { it.entry.size }
        if (imageBytes > imageSpace()) throw ApiException(507, "INSUFFICIENT_STORAGE", Messages.INSUFFICIENT_STORAGE)

        val imagesByDate = images.groupBy { it.date }
        val textDates = texts.map { it.first }.toSet()
        for (c in images) if (c.date !in textDates) imageProblems += c.index to (c.entry.name to "no_entry")
        val used = HashSet<String>()
        var imported = 0
        var imagesImported = 0
        val skipped = ArrayList<Pair<String, String>>()
        for ((date, entry) in texts) {
            val exists = store.read { findByDate(date) != null }
            if (exists) {
                skipped += date to "already_exists"
                if (used.add(date)) for (c in imagesByDate[date].orEmpty()) imageProblems += c.index to (c.entry.name to "entry_skipped")
                continue
            }
            val body = zip.readBytes(entry, maxTextBytes).decodeToString()
            // The images of this date go with the first text of the date that is imported.
            val mine = if (used.add(date)) imagesByDate[date].orEmpty() else emptyList()
            val written = ArrayList<Pair<String, String>>() // file name, original name
            try {
                for (c in mine) {
                    val problem = imageProblem(c)
                    if (problem != null) { imageProblems += c.index to (c.entry.name to problem); continue }
                    val format = ImageFormat.byExtension(extension(c.name).removePrefix("."))!!
                    val clean = try {
                        val data = zip.readBytes(c.entry, maxImageBytes)
                        if (ImageFormat.detect(data) != format) null else ImageCleaner.clean(format, data)
                    } catch (_: InvalidImageException) {
                        null
                    } catch (_: ZipException) { // damaged data, or a compression method we cannot read
                        imageProblems += c.index to (c.entry.name to "unreadable")
                        continue
                    }
                    if (clean == null) { imageProblems += c.index to (c.entry.name to "unsupported_format"); continue }
                    written += files.save(clean, extension(c.name)) to c.name
                }
                val now = now()
                store.transaction {
                    val stamp = now.formatRfc3339()
                    val id = insert(Entries) {
                        it[Entries.date] = date
                        it[Entries.body] = body
                        it[Entries.version] = 1
                        it[Entries.createdAt] = stamp
                        it[Entries.updatedAt] = stamp
                    }
                    // In archive order: the export writes images in display order, so a round trip keeps it.
                    for ((file, original) in written) {
                        insert(Images) {
                            it[Images.entryId] = id
                            it[Images.filename] = file
                            it[Images.originalName] = original
                            it[Images.sortOrder] = 0
                            it[Images.createdAt] = stamp
                        }
                    }
                }
            } catch (e: Throwable) {
                for ((file, _) in written) files.delete(file)
                throw e
            }
            imported++
            imagesImported += written.size
        }
        return ZipImportResult(imported, skipped, imagesImported, imageProblems.sortedBy { it.first }.map { it.second })
    }

    private fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot < 0) "" else name.substring(dot).lowercase()
    }

    private fun imageProblem(c: ImageCandidate): String? = when {
        ImageFormat.byExtension(extension(c.name).removePrefix(".")) == null -> "unsupported_format"
        c.entry.size > maxImageBytes -> "too_large"
        else -> null
    }

}
