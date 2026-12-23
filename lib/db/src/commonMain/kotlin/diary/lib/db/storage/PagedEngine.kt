package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap
import diary.lib.concurrent.AtomicRef
import diary.lib.concurrent.Lock
import diary.lib.concurrent.withLock
import diary.lib.db.DbClosedException
import diary.lib.db.DbCorruptException
import diary.lib.db.SqlExecutionException
import diary.lib.db.SqlValue
import diary.lib.db.btree.BTree
import diary.lib.db.btree.EmptyPage
import diary.lib.db.btree.FileHeader
import diary.lib.db.btree.FreeListPage
import diary.lib.db.btree.Page
import diary.lib.db.btree.PageCodec
import diary.lib.db.btree.PageGeometry
import diary.lib.db.btree.PageSink
import diary.lib.db.btree.PageSource

/*
 * Storage v2 (PLAN.md 2.3, "M8 の設計"): every tree is a B+ tree of pages. The trees are found through
 * the directory, itself a B+ tree: tree id -> (root page, counter, direction of each key column).
 * Where the pages live is behind [PageStore].
 */

/** Holds the committed pages. Used by one engine; [commit] is only called under its write lock. */
interface PageStore {
    val geometry: PageGeometry

    /**
     * Makes [changed] (page number -> new page) and [header] the next committed state, and returns the
     * pages as of that state. Sources returned earlier keep reading their own state. On failure
     * nothing was committed.
     */
    fun commit(header: FileHeader, changed: PersistentSortedMap<Int, Page>): PageSource

    /** True when enough was committed since the last [checkpoint] that it should run. */
    val checkpointDue: Boolean

    /**
     * Folds the commits into the main file. Called under the write lock, and only while no source but
     * the one the last [commit] returned (or the one opened with) is in use: that one stays valid, the
     * older ones do not. A failure loses nothing, and a later checkpoint tries again.
     */
    fun checkpoint()

    /** Called once. [clean] is false when a writer could not be waited for: then only release resources. */
    fun close(clean: Boolean)
}

/**
 * Pages in memory. A state is a persistent map, so old snapshots simply keep theirs. Pages are kept
 * as objects; with [encode] as bytes, checksum and all, so that tests also run the page format.
 */
class MemoryPageStore(pageSize: Int = PageGeometry.DEFAULT_PAGE_SIZE, private val encode: Boolean = false) : PageStore {
    override val geometry = PageGeometry(pageSize)
    private var pages = PersistentSortedMap.empty<Int, Any>()

    override fun commit(header: FileHeader, changed: PersistentSortedMap<Int, Page>): PageSource {
        var next = pages
        for (e in changed) next = next.put(e.key, if (encode) PageCodec.encode(e.value, geometry.pageSize) else e.value)
        pages = next
        return Source(geometry, next)
    }

    override val checkpointDue: Boolean get() = false

    override fun checkpoint() = Unit

    override fun close(clean: Boolean) = Unit

    private class Source(override val geometry: PageGeometry, private val pages: PersistentSortedMap<Int, Any>) : PageSource {
        override fun page(pageNo: Int): Page = when (val p = pages[pageNo] ?: throw DbCorruptException("page $pageNo does not exist")) {
            is ByteArray -> PageCodec.decode(p, pageNo)
            else -> p as Page
        }
    }
}

/** What the directory says about one tree. */
private class TreeInfo(val root: Int, val counter: Long, val descending: List<Boolean>) {
    val btree get() = BTree(root, KeyComparator(descending.toBooleanArray()))

    fun toRow(): Row = listOf(SqlValue.Int(root.toLong()), SqlValue.Int(counter)) + descending.map { SqlValue.of(it) }

    companion object {
        fun of(id: Int, row: Row): TreeInfo {
            val root = (row.getOrNull(0) as? SqlValue.Int)?.value
            val counter = (row.getOrNull(1) as? SqlValue.Int)?.value
            if (root == null || root !in 1..Int.MAX_VALUE.toLong() || counter == null) throw DbCorruptException("bad directory entry of tree $id")
            return TreeInfo(root.toInt(), counter, row.drop(2).map { (it as? SqlValue.Bool)?.value ?: throw DbCorruptException("bad directory entry of tree $id") })
        }
    }
}

private fun idKey(id: Int): Key = listOf(SqlValue.Int(id.toLong()))

private fun idOf(key: Key): Int {
    val v = (key.singleOrNull() as? SqlValue.Int)?.value
    if (v == null || v !in 1..Int.MAX_VALUE.toLong()) throw DbCorruptException("bad key in the tree directory")
    return v.toInt()
}

private val DIRECTORY_ORDER = KeyComparator(BooleanArray(0))

/** One immutable state of the DB: a commit, or a transaction's changes frozen at some point. */
class PagedState internal constructor(
    internal val pages: PageSource,
    internal val header: FileHeader,
    /** The version of each tree changed since the DB was opened (see [TreeReader.version]). */
    internal val versions: PersistentSortedMap<Int, Any>,
) : Snapshot {
    override val seq: Long get() = header.seq

    private val directory get() = BTree(header.directory, DIRECTORY_ORDER)

    override fun tree(id: Int): TreeReader {
        val row = directory[pages, idKey(id)] ?: error("tree $id does not exist")
        return PagedTree(id, pages, TreeInfo.of(id, row), versions[id] ?: UNCHANGED)
    }

    override fun treeIds(): Set<Int> = directory.range(pages, null, false).asSequence().map { idOf(it.key) }.toSet()

    /** Every page but the header must be used exactly once: by a tree, an overflow chain or the free list. */
    override fun checkStorage(): List<String> {
        val problems = ArrayList<String>()
        val users = HashMap<Int, String>()
        fun use(no: Int, by: String): Boolean {
            if (no !in 1 until header.pageCount) { problems += "page $no ($by) is past the end"; return false }
            val other = users.put(no, by) ?: return true
            if (other != by) problems += "page $no is used by $other and $by"
            return false
        }
        fun checkTree(root: Int, order: Comparator<Key>, name: String): Boolean {
            val r = BTree.check(pages, root, order)
            r.problems.mapTo(problems) { "$name: $it" }
            for (no in r.pages) use(no, name)
            return r.problems.isEmpty()
        }
        if (checkTree(header.directory, DIRECTORY_ORDER, "the tree directory")) {
            for (e in directory.range(pages, null, false)) {
                try {
                    val id = idOf(e.key)
                    val info = TreeInfo.of(id, e.value)
                    checkTree(info.root, KeyComparator(info.descending.toBooleanArray()), "tree $id")
                } catch (e: DbCorruptException) {
                    problems += e.message ?: "bad directory entry"
                }
            }
        }
        var no = header.freeList
        while (no != 0) {
            if (!use(no, "the free list")) { problems += "the free list is broken at page $no"; break }
            val p = try { pages.page(no) } catch (e: DbCorruptException) { problems += e.message ?: "page $no: corrupt"; break }
            if (p !is FreeListPage) { problems += "page $no: not a page of the free list"; break }
            for (f in p.pages) {
                if (!use(f, "the free list")) { problems += "page $f is in the free list twice or in error"; continue }
                val e = try { pages.page(f) } catch (e: DbCorruptException) { problems += e.message ?: "page $f: corrupt"; continue }
                if (e !== EmptyPage) problems += "page $f is free but not empty"
            }
            no = p.next
        }
        // Lost pages only mean something if everything else could be followed.
        if (problems.isEmpty()) {
            for (i in 1 until header.pageCount) if (i !in users) problems += "page $i is not used by anything"
        }
        return problems
    }

    /** This state as a DB file. */
    internal fun toFileBytes(): ByteArray {
        val size = pages.geometry.pageSize
        val total = header.pageCount.toLong() * size
        if (total > Int.MAX_VALUE) throw SqlExecutionException("the database is too large to copy into memory: $total bytes")
        val out = ByteArray(total.toInt())
        header.encode().copyInto(out)
        for (i in 1 until header.pageCount) PageCodec.encode(pages.page(i), size).copyInto(out, i * size)
        return out
    }

    internal companion object {
        /** The version of trees that did not change since the DB was opened. */
        private val UNCHANGED = Any()

        /** The state in [bytes], a whole DB file as [toFileBytes] makes it. */
        fun ofFileBytes(bytes: ByteArray): PagedState {
            val header = FileHeader.decode(bytes)
            val size = header.pageSize
            if (bytes.size.toLong() != header.pageCount.toLong() * size) throw DbCorruptException("the file does not have ${header.pageCount} pages")
            val decoded = HashMap<Int, Page>()
            val pages = object : PageSource {
                override val geometry = PageGeometry(size)
                override fun page(pageNo: Int): Page = decoded.getOrPut(pageNo) {
                    if (pageNo !in 1 until header.pageCount) throw DbCorruptException("page $pageNo does not exist")
                    PageCodec.decode(bytes.copyOfRange(pageNo * size, (pageNo + 1) * size), pageNo)
                }
            }
            return PagedState(pages, header, PersistentSortedMap.empty())
        }
    }
}

private class PagedTree(override val id: Int, private val pages: PageSource, info: TreeInfo, override val version: Any) : TreeReader {
    private val btree = info.btree
    override val descending: List<Boolean> = info.descending
    override val counter: Long = info.counter

    override fun get(key: Key): Row? = btree[pages, key]
    override fun containsKey(key: Key): Boolean = btree.containsKey(pages, key)
    override fun lastEntryOrNull(): Map.Entry<Key, Row>? = btree.lastEntryOrNull(pages)
    override fun range(locate: ((Key) -> Int)?, descending: Boolean): Iterator<Map.Entry<Key, Row>> = btree.range(pages, locate, descending)
    override fun count(): Long = btree.count(pages)
    override fun iterator(): Iterator<Map.Entry<Key, Row>> = range(null, false)
}

/** [own] on top of [base]. */
private class OverlayPages(val base: PageSource, val own: PersistentSortedMap<Int, Page>) : PageSource {
    override val geometry: PageGeometry get() = base.geometry
    override fun page(pageNo: Int): Page = own[pageNo] ?: base.page(pageNo)
}

/**
 * The write side of one transaction (v2). Changed pages stay in a persistent map of its own until the
 * commit. The free list is made of pages too, so freezing ([view], [mark]) and rolling back only keep
 * or restore the map and three numbers.
 */
class PagedWriter internal constructor(override val base: PagedState) : WriteTransaction, PageSink {
    internal var own = PersistentSortedMap.empty<Int, Page>()
        private set
    private var pageCount = base.header.pageCount
    private var freeList = base.header.freeList
    private var versions = base.versions
    private var frozen: PagedState? = base

    private val directory = BTree(base.header.directory, DIRECTORY_ORDER)

    // --- pages ---

    override val geometry: PageGeometry get() = base.pages.geometry

    override fun page(pageNo: Int): Page = own[pageNo] ?: base.pages.page(pageNo)

    override fun write(pageNo: Int, page: Page) {
        own = own.put(pageNo, page)
        frozen = null
    }

    private fun freeListPage(no: Int): FreeListPage = page(no) as? FreeListPage ?: throw DbCorruptException("page $no: not a page of the free list")

    override fun allocate(): Int {
        frozen = null
        if (freeList == 0) {
            if (pageCount == Int.MAX_VALUE) throw SqlExecutionException("the database has no more pages")
            return pageCount++
        }
        val no = freeList
        val head = freeListPage(no)
        if (head.pages.isEmpty()) {
            freeList = head.next
            return no
        }
        write(no, FreeListPage(head.next, head.pages.subList(0, head.pages.size - 1).toList()))
        return head.pages.last()
    }

    override fun free(pageNo: Int) {
        val head = if (freeList == 0) null else freeListPage(freeList)
        if (head != null && head.pages.size < geometry.freeListCapacity) {
            // Not just forgotten: the text of a deleted entry must not stay in the file.
            write(pageNo, EmptyPage)
            write(freeList, FreeListPage(head.next, head.pages + pageNo))
        } else {
            write(pageNo, FreeListPage(freeList, emptyList()))
            freeList = pageNo
        }
    }

    // --- trees ---

    override fun view(): PagedState = frozen ?: PagedState(
        OverlayPages(base.pages, own),
        FileHeader(geometry.pageSize, pageCount, freeList, directory.root, base.seq),
        versions,
    ).also { frozen = it }

    override val isEmpty: Boolean get() = own.isEmpty()

    override fun tree(id: Int): TreeReader = view().tree(id)
    override fun treeIds(): Set<Int> = view().treeIds()
    override fun checkStorage(): List<String> = view().checkStorage()

    override fun hasTree(id: Int): Boolean = directory.containsKey(this, idKey(id))

    override fun nextTreeId(): Int = (directory.lastEntryOrNull(this)?.let { idOf(it.key) } ?: 0) + 1

    private fun info(id: Int): TreeInfo = TreeInfo.of(id, directory[this, idKey(id)] ?: error("tree $id does not exist"))

    /** Tree [id] has new contents. Set last: a reader made before must not share the new version. */
    private fun changed(id: Int) {
        versions = versions.put(id, Version())
        frozen = null
    }

    override fun createTree(id: Int, descending: List<Boolean>) {
        check(!hasTree(id)) { "tree $id already exists" }
        val root = BTree.create(this, KeyComparator(descending.toBooleanArray())).root
        directory.put(this, idKey(id), TreeInfo(root, 0, descending).toRow())
        changed(id)
    }

    override fun dropTree(id: Int) {
        BTree.drop(this, info(id).root)
        directory.delete(this, idKey(id))
        versions = versions.remove(id)
        frozen = null
    }

    override fun put(tree: Int, key: Key, row: Row) {
        info(tree).btree.put(this, key, row)
        changed(tree)
    }

    override fun delete(tree: Int, key: Key) {
        if (info(tree).btree.delete(this, key)) changed(tree)
    }

    override fun setCounter(tree: Int, value: Long) {
        val t = info(tree)
        if (t.counter != value) directory.put(this, idKey(tree), TreeInfo(t.root, value, t.descending).toRow())
    }

    private class Version

    private class V2Mark(val owner: PagedWriter, val own: PersistentSortedMap<Int, Page>, val state: PagedState) : WriteTransaction.Mark

    override fun mark(): WriteTransaction.Mark = V2Mark(this, own, view())

    override fun rollbackTo(m: WriteTransaction.Mark) {
        check(m is V2Mark && m.owner === this) { "mark of another transaction" }
        own = m.own
        pageCount = m.state.header.pageCount
        freeList = m.state.header.freeList
        versions = m.state.versions
        frozen = m.state
    }
}

/** Storage v2's engine: the current state, the writer lock and the pages' store. */
class PagedEngine private constructor(private val pages: PageStore, initial: PagedState) : StorageEngine {
    private val current = AtomicRef(initial)

    /** Set under [writeLock] (or when waiting for it timed out); read by other threads, hence atomic. */
    private val closed = AtomicRef(false)

    override val writeLock = Lock()

    /** Guards [holders], and changes of [current] against new holders of the old state. Held only briefly. */
    private val holdersLock = Lock()

    /** How often each state is acquired. */
    private val holders = HashMap<Snapshot, Int>()

    private fun hold(s: Snapshot) {
        holders[s] = (holders[s] ?: 0) + 1
    }

    private fun checkOpen() {
        if (closed.get()) throw DbClosedException("the database is closed")
    }

    override fun acquire(): PagedState {
        checkOpen()
        return holdersLock.withLock { current.get().also { hold(it) } }
    }

    override fun retain(s: Snapshot) = holdersLock.withLock { hold(s) }

    override fun release(s: Snapshot) {
        holdersLock.withLock {
            val n = checkNotNull(holders[s]) { "the snapshot is not acquired" }
            if (n == 1) holders.remove(s) else holders[s] = n - 1
        }
    }

    override fun openSnapshots(): Int = holdersLock.withLock { holders.values.sum() }

    override fun currentSeq(): Long = current.get().seq

    override fun begin(base: Snapshot): PagedWriter {
        check(base === current.get()) { "writer is not based on the current state" }
        return PagedWriter(base as PagedState)
    }

    override fun commit(w: WriteTransaction) {
        checkOpen()
        val writer = w as PagedWriter
        check(writer.base === current.get()) { "writer is not based on the current state" }
        if (writer.isEmpty) return
        val next = store(pages, writer, writer.base.seq + 1)
        // Older states still read may need pages a checkpoint overwrites: then a later commit does it.
        // The committing transaction itself holds its base once more, but does not read it again.
        val onlyLatest = holdersLock.withLock {
            current.set(next)
            holders.all { (s, n) -> s === next || (s === writer.base && n == 1) }
        }
        if (onlyLatest && pages.checkpointDue) pages.checkpoint()
    }

    override fun snapshotBytes(): ByteArray {
        checkOpen()
        val s = acquire()
        try {
            return s.toFileBytes()
        } finally {
            release(s)
        }
    }

    override fun close(timeoutMillis: Long) {
        val idle = writeLock.tryLock(timeoutMillis)
        try {
            if (closed.get()) return
            closed.set(true)
            pages.close(clean = idle)
        } finally {
            if (idle) writeLock.unlock()
        }
    }

    companion object {
        private const val DIRECTORY_PAGE = 1

        /** The DB that [pages] already holds: [header] and [source] are its last committed state. */
        fun open(pages: PageStore, header: FileHeader, source: PageSource): PagedEngine =
            PagedEngine(pages, PagedState(source, header, PersistentSortedMap.empty()))

        /** Makes a new DB in the empty [pages]: the directory, and the schema tree in it. */
        fun create(pages: PageStore): PagedEngine = create(pages, 0) { it.createTree(StorageEngine.SCHEMA_TREE, emptyList()) }

        /** Makes a DB in the empty [pages] with the trees and the commit number of [from] (the migration from v1). */
        fun copyOf(from: Snapshot, pages: PageStore): PagedEngine = create(pages, from.seq) { w ->
            for (id in from.treeIds().sorted()) {
                val t = from.tree(id)
                w.createTree(id, t.descending)
                for (e in t) w.put(id, e.key, e.value)
                w.setCounter(id, t.counter)
            }
        }

        private fun create(pages: PageStore, seq: Long, fill: (PagedWriter) -> Unit): PagedEngine {
            val nothing = object : PageSource {
                override val geometry = pages.geometry
                override fun page(pageNo: Int): Page = throw DbCorruptException("page $pageNo does not exist")
            }
            val header = FileHeader(pages.geometry.pageSize, 1, 0, DIRECTORY_PAGE, 0)
            val w = PagedWriter(PagedState(nothing, header, PersistentSortedMap.empty()))
            check(BTree.create(w, DIRECTORY_ORDER).root == DIRECTORY_PAGE)
            fill(w)
            return PagedEngine(pages, store(pages, w, seq))
        }

        private fun store(pages: PageStore, w: PagedWriter, seq: Long): PagedState {
            val v = w.view()
            val header = FileHeader(v.header.pageSize, v.header.pageCount, v.header.freeList, v.header.directory, seq)
            return PagedState(pages.commit(header, w.own), header, v.versions)
        }
    }
}
