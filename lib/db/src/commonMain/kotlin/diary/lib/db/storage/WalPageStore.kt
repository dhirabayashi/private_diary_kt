package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap
import diary.lib.concurrent.Lock
import diary.lib.concurrent.withLock
import diary.lib.db.DbClosedException
import diary.lib.db.DbCorruptException
import diary.lib.db.DbException
import diary.lib.db.DbIoException
import diary.lib.db.btree.FileHeader
import diary.lib.db.btree.Page
import diary.lib.db.btree.PageCodec
import diary.lib.db.btree.PageGeometry
import diary.lib.db.btree.PageSource
import diary.lib.zip.Crc32

/** The few file operations storage v2 needs. All of them throw [DbIoException] on failure. */
interface DbFile {
    fun size(): Long

    /** Fills [into] from [at]; returns the bytes read, fewer than asked only at the end of the file. */
    fun read(at: Long, into: ByteArray): Int

    /** Writes all of [bytes] at [at], extending the file if needed. */
    fun write(at: Long, bytes: ByteArray)

    fun truncate(size: Long)

    /** Returns once everything written (and the file's size) is on stable storage. */
    fun sync()

    fun close()
}

/**
 * The pages of a DB in two files (PLAN.md 2.3, "M8 の設計"), like SQLite's WAL mode.
 *
 * - The DB file is the pages, one after the other; page 0 is the [FileHeader].
 * - The WAL has a header (magic, page size, CRC-32) and frames: page number u32, 1 in the last frame of
 *   a commit and 0 otherwise u32, commit number i64, CRC-32 of those and the page u32, the page. Every
 *   commit has a frame for page 0, so the WAL alone gives the header.
 *
 * A commit appends its frames and fsyncs once. A page is read from its last frame in the WAL (found
 * through a persistent map, one per commit), else from the DB file. A checkpoint copies the last
 * frame of each page to the DB file and empties the WAL.
 *
 * The checkpoint writes page 0 last, after an fsync of the others: a DB file whose header has commit
 * n therefore holds all of commit n, and a WAL that ends at or before n is a leftover and is dropped.
 */
class WalPageStore private constructor(
    private val db: DbFile,
    private val wal: DbFile,
    override val geometry: PageGeometry,
    private val checkpointBytes: Long,
    private val poolPages: Int,
    /** Frees what goes with the files (the lock); called last. */
    private val onClose: () -> Unit,
) : PageStore {
    private val pageSize = geometry.pageSize
    private val frameSize = FRAME_HEADER + pageSize

    /** Guards the pool, the latest source's index against a checkpoint, and [readable]. */
    private val lock = Lock()
    private var readable = true

    /**
     * Decoded pages, least recently used first. The key is the page number for a page of the DB file,
     * and minus the frame's position for one of the WAL, so versions of a page do not mix.
     */
    private val pool = LinkedHashMap<Long, Page>()

    private var latest = Source(PersistentSortedMap.empty())

    /** Where the next frame goes. */
    private var walEnd = WAL_HEADER.toLong()

    /** Set when a failed write could not be undone: the WAL may not match memory, so stop writing. */
    private var broken: DbException? = null

    /** The state as of one commit: [index] has the position of each page's frame. */
    private inner class Source(var index: PersistentSortedMap<Int, Long>) : PageSource {
        override val geometry: PageGeometry get() = this@WalPageStore.geometry

        override fun page(pageNo: Int): Page = lock.withLock {
            if (!readable) throw DbClosedException("the database is closed")
            val at = index[pageNo]
            val key = if (at == null) pageNo.toLong() else -at
            val page = pool.remove(key) ?: PageCodec.decode(if (at == null) readDbPage(pageNo) else readFrame(at, pageNo), pageNo)
            keep(key, page)
            page
        }
    }

    /** Puts [page] in the pool as the most recently used. */
    private fun keep(key: Long, page: Page) {
        pool[key] = page
        while (pool.size > poolPages) pool.remove(pool.keys.first())
    }

    private fun readDbPage(pageNo: Int): ByteArray {
        val b = ByteArray(pageSize)
        if (db.read(pageNo.toLong() * pageSize, b) != pageSize) throw DbCorruptException("page $pageNo is past the end of the database file")
        return b
    }

    /** The page in the frame at [at], which must be sound and of [pageNo]: the WAL was checked when it was read or written. */
    private fun readFrame(at: Long, pageNo: Int): ByteArray {
        val f = ByteArray(frameSize)
        val frame = if (wal.read(at, f) == frameSize) Frame.parse(f) else null
        if (frame == null || frame.pageNo != pageNo) throw DbCorruptException("page $pageNo: damaged in the WAL")
        return f.copyOfRange(FRAME_HEADER, f.size)
    }

    private class Frame(val pageNo: Int, val last: Boolean, val seq: Long) {
        companion object {
            fun encode(pageNo: Int, last: Boolean, seq: Long, page: ByteArray): ByteArray {
                val w = ByteWriter(FRAME_HEADER + page.size)
                w.u32(pageNo.toLong())
                w.u32(if (last) 1 else 0)
                w.i64(seq)
                w.u32(0) // CRC, filled in below
                w.bytes(page)
                val b = w.toByteArray()
                w.putU32At(16, crc(b))
                return w.toByteArray()
            }

            /** The CRC-32 of everything but the CRC itself. */
            private fun crc(frame: ByteArray): Long = Crc32.of(frame.copyOf(16) + frame.copyOfRange(FRAME_HEADER, frame.size))

            /** Null if the frame is not sound. */
            fun parse(frame: ByteArray): Frame? {
                val r = ByteReader(frame)
                val no = r.u32()
                val last = r.u32()
                val seq = r.i64()
                if (r.u32() != crc(frame) || no > Int.MAX_VALUE || last > 1) return null
                return Frame(no.toInt(), last == 1L, seq)
            }
        }
    }

    override fun commit(header: FileHeader, changed: PersistentSortedMap<Int, Page>): PageSource {
        broken?.let { throw DbClosedException("an earlier write failed; reopen the database (${it.message})") }
        var index = latest.index
        var at = walEnd
        val written = ArrayList<Pair<Long, Page>>()
        try {
            for (e in changed) {
                wal.write(at, Frame.encode(e.key, false, header.seq, PageCodec.encode(e.value, pageSize)))
                index = index.put(e.key, at)
                written += -at to e.value
                at += frameSize
            }
            wal.write(at, Frame.encode(0, true, header.seq, header.encode()))
            index = index.put(0, at)
            at += frameSize
            wal.sync()
        } catch (e: DbException) {
            try {
                // Cut the WAL back to the last good commit so that this one cannot be read later.
                wal.truncate(walEnd)
                wal.sync()
            } catch (e2: DbException) {
                e.addSuppressed(e2)
                broken = e
            }
            throw DbIoException("commit failed: ${e.message}", e)
        }
        walEnd = at
        val next = Source(index)
        lock.withLock {
            for ((key, page) in written) keep(key, page)
        }
        latest = next
        return next
    }

    override val checkpointDue: Boolean get() = walEnd >= checkpointBytes

    /** The commits stay in the WAL if this fails, so they are not lost and the caller's commit stands. */
    override fun checkpoint() {
        try {
            fold()
        } catch (_: DbException) {
            // The next checkpoint tries again.
        }
    }

    private fun fold() {
        val index = latest.index
        if (index.isEmpty() || broken != null) return
        // Readers of the latest state find these pages in the WAL, so nobody reads what is overwritten.
        for (e in index) if (e.key != 0) db.write(e.key.toLong() * pageSize, readFrame(e.value, e.key))
        db.sync()
        db.write(0, readFrame(index[0] ?: throw DbCorruptException("the WAL has no header page"), 0))
        db.sync()
        lock.withLock {
            // From here the DB file has everything, whether emptying the WAL works or not.
            latest.index = PersistentSortedMap.empty()
            for (e in index) {
                pool.remove(e.key.toLong())
                pool.remove(-e.value)?.let { pool[e.key.toLong()] = it }
            }
            pool.keys.filter { it < 0 }.forEach { pool.remove(it) }
            try {
                wal.truncate(WAL_HEADER.toLong())
                walEnd = WAL_HEADER.toLong()
            } catch (_: DbException) {
                // The old frames stay; the next commit goes after them and continues their numbers.
                // If the file did get shorter, it must not be written past its end.
                try {
                    if (wal.size() < walEnd) walEnd = WAL_HEADER.toLong()
                } catch (e: DbException) {
                    broken = e
                }
            }
        }
        // Not needed for safety (the next commit's fsync covers it), but the WAL still has deleted text.
        wal.sync()
    }

    override fun close(clean: Boolean) {
        // Before the checkpoint: a result still open on an older state must not see the pages it overwrites.
        lock.withLock { readable = false }
        try {
            if (clean) checkpoint()
        } finally {
            lock.withLock { pool.clear() }
            try {
                db.close()
            } finally {
                try {
                    wal.close()
                } finally {
                    onClose()
                }
            }
        }
    }

    /** Pages in the pool (tests). */
    internal fun pooled(): Int = lock.withLock { pool.size }

    /** An opened store and its last committed state. */
    class Opened(val store: WalPageStore, val header: FileHeader, val source: PageSource)

    companion object {
        val WAL_MAGIC: ByteArray = "PDKTWAL\u0002".encodeToByteArray()

        /** Magic (8), page size u32, CRC-32 of both u32. */
        const val WAL_HEADER = 16

        /** Page number u32, last u32, commit number i64, CRC-32 u32. */
        const val FRAME_HEADER = 20

        private fun walHeader(pageSize: Int): ByteArray {
            val w = ByteWriter(WAL_HEADER)
            w.bytes(WAL_MAGIC)
            w.u32(pageSize.toLong())
            w.u32(w.crc(0))
            return w.toByteArray()
        }

        /** The commits found in a WAL. [end] is where the last whole one ends. */
        private class Scan(val index: PersistentSortedMap<Int, Long>, val header: FileHeader?, val firstSeq: Long, val end: Long)

        /**
         * Reads frames until one is damaged, incomplete or out of sequence. Commits are fsynced one by
         * one, so only what was being written when a crash came can look like that; it was never
         * reported as committed.
         */
        private fun scan(wal: DbFile, pageSize: Int): Scan {
            val frame = ByteArray(FRAME_HEADER + pageSize)
            var index = PersistentSortedMap.empty<Int, Long>()
            var pending = index
            var header: FileHeader? = null
            var firstSeq = 0L
            var seq = -1L
            var end = WAL_HEADER.toLong()
            var at = end
            while (wal.read(at, frame) == frame.size) {
                val f = Frame.parse(frame) ?: break
                if (at == WAL_HEADER.toLong()) { firstSeq = f.seq; seq = f.seq }
                if (f.seq != seq) break
                pending = pending.put(f.pageNo, at)
                at += frame.size
                if (!f.last) continue
                // Sound frames that make no sense are damage, not a crash.
                if (f.pageNo != 0) throw DbCorruptException("WAL commit ${f.seq} does not end with the header page")
                val h = FileHeader.decode(frame.copyOfRange(FRAME_HEADER, frame.size))
                if (h.seq != f.seq || h.pageSize != pageSize) throw DbCorruptException("WAL commit ${f.seq} has the header of another commit")
                header = h
                index = pending
                end = at
                seq++
            }
            return Scan(index, header, firstSeq, end)
        }

        /** What the start of [db] says, or null if page 0 is damaged (a crash while it was written). */
        private fun dbHeader(db: DbFile): FileHeader? {
            val start = ByteArray(PageGeometry.MAX_PAGE_SIZE)
            val n = db.read(0, start)
            val bytes = start.copyOf(n)
            if (n < FileHeader.MAGIC.size || !bytes.copyOf(FileHeader.MAGIC.size).contentEquals(FileHeader.MAGIC)) throw DbCorruptException("not a database file of this format")
            return try { FileHeader.decode(bytes) } catch (_: DbCorruptException) { null }
        }

        /**
         * Opens the DB in [db], which must exist, with its [wal], which may be empty or cut off within
         * its header (just created). Takes over both files; if this fails they stay open.
         */
        fun open(db: DbFile, wal: DbFile, checkpointBytes: Long, poolPages: Int, onClose: () -> Unit = {}): Opened {
            require(poolPages > 0) { "the buffer pool must hold at least one page" }
            val stored = dbHeader(db)
            val head = ByteArray(WAL_HEADER).let { it.copyOf(wal.read(0, it)) }
            val walPageSize = if (head.size < WAL_HEADER) null else ByteReader(head, WAL_MAGIC.size).u32().toInt()
            var fresh = false
            val scan = if (walPageSize != null && walPageSize in PageGeometry.SIZES && head.contentEquals(walHeader(walPageSize))) {
                scan(wal, walPageSize)
            } else {
                // The header is written once, before any commit. If it is not whole, the WAL was just made.
                val pageSize = stored?.pageSize ?: throw DbCorruptException("page 0: damaged, and there is no WAL to restore it from")
                if (wal.size() > WAL_HEADER || !walHeader(pageSize).let { h -> head.size < WAL_HEADER && head.contentEquals(h.copyOf(head.size)) || tornHeader(head, h) }) {
                    throw DbCorruptException("the WAL is not a file of this format")
                }
                fresh = true
                null
            }
            // A WAL that does not go past the DB file's commit was folded into it already.
            val commits = scan?.takeIf { it.header != null && (stored == null || it.header.seq > stored.seq) }
            val header = commits?.header ?: stored ?: throw DbCorruptException("page 0: damaged, and there is no WAL to restore it from")
            if (stored != null && commits != null && (commits.firstSeq > stored.seq + 1 || stored.pageSize != header.pageSize)) {
                throw DbCorruptException("the WAL does not belong to this database file")
            }
            if (scan != null && walPageSize != header.pageSize) throw DbCorruptException("the WAL does not belong to this database file")

            val index = commits?.index ?: PersistentSortedMap.empty()
            index.lastEntryOrNull()?.let { if (it.key >= header.pageCount) throw DbCorruptException("the WAL has page ${it.key}, past the end") }
            val dbPages = db.size() / header.pageSize
            if (dbPages < header.pageCount) {
                for (no in dbPages.toInt() until header.pageCount) if (!index.containsKey(no)) throw DbCorruptException("page $no is missing from the database file")
            }

            // Only now, with everything checked, change anything.
            val end = commits?.end ?: WAL_HEADER.toLong()
            if (fresh) {
                wal.truncate(0)
                wal.write(0, walHeader(header.pageSize))
            } else if (wal.size() > end) {
                wal.truncate(end)
            }
            // Also makes durable what a process that died had written but not fsynced, before anyone reads it.
            wal.sync()
            val store = WalPageStore(db, wal, PageGeometry(header.pageSize), checkpointBytes, poolPages, onClose)
            store.walEnd = end
            store.latest = store.Source(index)
            return Opened(store, header, store.latest)
        }

        /** Whether [head] is [want] with whole parts not yet written (zeros), as a crash can leave a new file. */
        private fun tornHeader(head: ByteArray, want: ByteArray): Boolean =
            head.size == want.size && head.indices.all { head[it] == want[it] || head[it] == 0.toByte() }
    }
}
