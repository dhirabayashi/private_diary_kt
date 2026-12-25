package diary.server.entries

import diary.framework.data.DataStore
import diary.framework.data.ResultRow
import diary.framework.data.Session
import diary.framework.data.allOf
import diary.framework.data.and
import diary.framework.data.asc
import diary.framework.data.desc
import diary.framework.data.eq
import diary.framework.data.greaterEq
import diary.framework.data.lessEq
import diary.framework.data.like
import diary.framework.data.select
import diary.lib.db.ConstraintException
import diary.lib.db.ConstraintKind
import diary.lib.time.DateTime
import diary.shared.EntryDate
import diary.shared.EntryDto
import diary.shared.EntryPage
import diary.shared.ImageDto
import diary.shared.Preview
import diary.server.images.ImageStore
import kotlin.time.Clock

/**
 * The entry API's logic (PLAN.md 1.5), step for step as the original's service and handlers, with
 * the reads and writes of one request in one snapshot or one transaction.
 *
 * Timestamps: stored as RFC 3339 without a fraction, in JST. A response shows a timestamp made
 * during the request with its fraction (Go's `time.Now()`), and stored ones as stored.
 */
class EntryService(private val store: DataStore, private val files: ImageStore, private val clock: Clock = Clock.System) {
    private class EntryRow(val id: Long, val date: String, val body: String, val version: Long, val createdAt: String, val updatedAt: String)

    private val entryColumns = Entries.select(Entries.id, Entries.date, Entries.body, Entries.version, Entries.createdAt, Entries.updatedAt)
    private val imageColumns = Images.select(Images.id, Images.entryId, Images.filename, Images.originalName, Images.sortOrder, Images.createdAt)

    private fun entry(r: ResultRow) = EntryRow(r[Entries.id], r[Entries.date], r[Entries.body], r[Entries.version], r[Entries.createdAt], r[Entries.updatedAt])

    private fun Session.findByDate(date: String): EntryRow? = first(entryColumns.where(Entries.date eq date), ::entry)

    /** In upload order (PLAN.md 1.5: the original sorted by sort_order only, which is always 0). */
    private fun Session.images(entryId: Long): List<ImageDto> =
        list(imageColumns.where(Images.entryId eq entryId).orderBy(Images.sortOrder.asc(), Images.id.asc())) { r ->
            ImageDto(r[Images.id], r[Images.entryId], r[Images.filename], r[Images.originalName], r[Images.sortOrder], stored(r[Images.createdAt]))
        }

    private fun now(): DateTime = DateTime.ofInstant(clock.now(), DateTime.JST)

    /** A stored timestamp as Go re-formats it after `time.Parse(time.RFC3339, s)`. */
    private fun stored(s: String): String =
        (DateTime.parseRfc3339OrNull(s) ?: throw IllegalStateException("stored timestamp is not RFC 3339: $s")).formatRfc3339Nano()

    private fun EntryRow.toDto(preview: String = "", images: List<ImageDto>, updatedAt: String = stored(this.updatedAt), body: String = this.body, version: Long = this.version) =
        EntryDto(id, date, body, version, preview, images, stored(createdAt), updatedAt)

    fun create(date: String, body: String): EntryDto {
        val now = now()
        when (EntryDate.check(date, now.date.toIsoString())) {
            EntryDate.Check.FUTURE -> throw ApiErrors.futureDate()
            EntryDate.Check.INVALID -> throw ApiErrors.invalidDate()
            EntryDate.Check.OK -> Unit
        }
        val stamp = now.formatRfc3339()
        val id = try {
            store.transaction {
                if (findByDate(date) != null) throw ApiErrors.duplicateDate()
                insert(Entries) {
                    it[Entries.date] = date
                    it[Entries.body] = body
                    it[Entries.version] = 1
                    it[Entries.createdAt] = stamp
                    it[Entries.updatedAt] = stamp
                }
            }
        } catch (e: ConstraintException) {
            if (e.kind == ConstraintKind.UNIQUE) throw ApiErrors.duplicateDate()
            throw e
        }
        val shown = now.formatRfc3339Nano()
        return EntryDto(id, date, body, 1, "", emptyList(), shown, shown)
    }

    fun get(date: String): EntryDto = store.read {
        val e = findByDate(date) ?: throw ApiErrors.notFound()
        e.toDto(images = images(e.id))
    }

    /**
     * The entries of the same month and day in the years before [date], newest first (PLAN.md 2.7).
     * [date] itself needs no entry. Each step finds the newest entry up to the wanted day by the date
     * index and skips the years without entries, so the other entries are not read.
     */
    fun past(date: String): List<EntryDto> {
        if (!EntryDate.isValid(date)) throw ApiErrors.invalidDate()
        val monthDay = date.substring(4)
        return store.read {
            val found = ArrayList<EntryDto>()
            var year = date.substring(0, 4).toInt() - 1
            while (year >= 0) {
                val wanted = year.toString().padStart(4, '0') + monthDay
                val nearest = first(Entries.select(Entries.date).where(Entries.date lessEq wanted).orderBy(Entries.date.desc()).limit(1)) { it[Entries.date] } ?: break
                if (nearest == wanted) findByDate(wanted)?.let { found += it.toListDto(this) }
                year = minOf(year - 1, nearest.substring(0, 4).toInt())
            }
            found
        }
    }

    /** As lists show an entry: with its preview. */
    private fun EntryRow.toListDto(session: Session) = toDto(preview = Preview.of(body), images = session.images(id))

    /**
     * Optimistic locking (PLAN.md 1.5): writes only if the stored version is [expectedVersion]. When
     * it is not, the entry is read again to tell a conflict (with the current version) from a delete.
     */
    fun update(date: String, body: String, expectedVersion: Long): EntryDto = store.transaction {
        val e = findByDate(date) ?: throw ApiErrors.notFound()
        val now = now()
        val ok = updateVersioned(Entries, Entries.version, expectedVersion, Entries.date eq date) {
            it[Entries.body] = body
            it[Entries.updatedAt] = now.formatRfc3339()
        }
        if (!ok) {
            val current = findByDate(date) ?: throw ApiErrors.notFound()
            throw ApiErrors.versionConflict(current.version)
        }
        e.toDto(images = images(e.id), updatedAt = now.formatRfc3339Nano(), body = body, version = expectedVersion + 1)
    }

    /**
     * Deletes the entry; its image rows go with it (ON DELETE CASCADE), then their files. The original
     * removed the files first; removing the rows first means a failure or crash in between leaves only
     * unreferenced files, never an entry whose images are gone. Returns how many images went with it.
     */
    fun delete(date: String): Int {
        val names = store.transaction {
            val e = findByDate(date) ?: throw ApiErrors.notFound()
            val names = list(Images.select(Images.filename).where(Images.entryId eq e.id)) { it[Images.filename] }
            delete(Entries, Entries.date eq date)
            names
        }
        for (n in names) files.delete(n)
        return names.size
    }

    /** Whether an entry exists for [date] (the image upload checks this first, as the original did). */
    fun exists(date: String): Boolean = store.read { findByDate(date) != null }

    /**
     * The list (PLAN.md 1.5). [page] and [pageSize] are the raw query values: read like Go's
     * `strconv.Atoi` with the error ignored, and replaced by 1 and 10 when not positive. The
     * offset is computed with Go's wrapping 64-bit arithmetic, and a negative offset means none.
     * [query] is used as a LIKE pattern without escaping `%` and `_`, as the original does.
     */
    fun list(page: String, pageSize: String, query: String, from: String, to: String): EntryPage {
        val p = GoStrconv.atoiIgnoringError(page).let { if (it <= 0) 1 else it }
        val size = GoStrconv.atoiIgnoringError(pageSize).let { if (it <= 0) 10 else it }
        val where = allOf(
            listOfNotNull(
                query.takeIf { it.isNotEmpty() }?.let { Entries.body.like("%$it%") },
                from.takeIf { it.isNotEmpty() }?.let { Entries.date greaterEq it },
                to.takeIf { it.isNotEmpty() }?.let { Entries.date lessEq it },
            ),
        )
        val offset = (p - 1) * size
        return store.read {
            val total = count(Entries, where)
            val rows = list(entryColumns.where(where).orderBy(Entries.date.desc()).limit(size, offset), ::entry)
            EntryPage(rows.map { it.toListDto(this) }, p, size, total)
        }
    }
}
