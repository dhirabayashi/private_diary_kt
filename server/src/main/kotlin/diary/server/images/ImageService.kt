package diary.server.images

import diary.framework.data.DataStore
import diary.framework.data.Session
import diary.framework.data.asc
import diary.framework.data.eq
import diary.framework.data.select
import diary.framework.web.ApiException
import diary.lib.image.ImageCleaner
import diary.lib.image.ImageFormat
import diary.lib.image.InvalidImageException
import diary.lib.time.DateTime
import diary.server.entries.ApiErrors
import diary.server.entries.Entries
import diary.server.entries.Images
import diary.shared.ImageDto
import kotlin.time.Clock

/**
 * Adding and removing images (PLAN.md 1.5, 2.2). As in the original, the extension decides which
 * formats are allowed; in addition the content must be that format (magic bytes, then a full walk
 * of its structure), and location and other metadata are removed before the file is stored.
 */
class ImageService(
    private val store: DataStore,
    private val files: ImageStore,
    private val clock: Clock = Clock.System,
    val maxBytes: Long = 20L * 1024 * 1024,
) {
    private fun now() = DateTime.ofInstant(clock.now(), DateTime.JST)

    /** Go's `strings.ToLower(filepath.Ext(name))`: from the last dot of the last path element. */
    private fun extension(name: String): String {
        val base = name.substringAfterLast('/')
        val dot = base.lastIndexOf('.')
        return if (dot < 0) "" else base.substring(dot).lowercase()
    }

    fun tooLarge() = ApiException(413, "FILE_TOO_LARGE", "ファイルサイズが大きすぎます（上限${maxBytes / (1024 * 1024)}MB）")

    fun add(date: String, originalName: String, data: ByteArray): ImageDto {
        val ext = extension(originalName)
        val format = ImageFormat.byExtension(ext.removePrefix(".")) ?: throw invalidImage()
        if (data.size > maxBytes) throw tooLarge()
        if (ImageFormat.detect(data) != format) throw invalidImage()
        val clean = try {
            ImageCleaner.clean(format, data)
        } catch (_: InvalidImageException) {
            throw invalidImage()
        }
        val filename = files.save(clean, ext)
        val now = now()
        try {
            val (id, entryId) = store.transaction {
                val entryId = first(Entries.select(Entries.id).where(Entries.date eq date)) { it[Entries.id] } ?: throw ApiErrors.notFound()
                insert(Images) {
                    it[Images.entryId] = entryId
                    it[Images.filename] = filename
                    it[Images.originalName] = originalName
                    it[Images.sortOrder] = 0
                    it[Images.createdAt] = now.formatRfc3339()
                } to entryId
            }
            return ImageDto(id, entryId, filename, originalName, 0, now.formatRfc3339Nano())
        } catch (e: Throwable) {
            files.delete(filename) // the row was not written: do not leave the file behind
            throw e
        }
    }

    /** Removes the row, then the file (a crash in between leaves only an unreferenced file). */
    fun delete(id: Long) {
        val filename = store.transaction {
            val name = first(Images.select(Images.filename).where(Images.id eq id)) { it[Images.filename] } ?: throw ApiErrors.notFound()
            delete(Images, Images.id eq id)
            name
        }
        files.delete(filename)
    }

    /** The files of an entry's images, for removing them after the entry. */
    fun Session.filesOf(entryId: Long): List<String> =
        list(Images.select(Images.filename).where(Images.entryId eq entryId).orderBy(Images.id.asc())) { it[Images.filename] }

    private fun invalidImage() = ApiException(400, "INVALID_IMAGE", "対応していない画像形式です")
}
