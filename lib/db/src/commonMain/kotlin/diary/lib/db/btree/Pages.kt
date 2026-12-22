package diary.lib.db.btree

import diary.lib.db.DbCorruptException

/** Reads pages as of one state (a snapshot, or a transaction with its own changes). */
interface PageSource {
    val geometry: PageGeometry

    /** The page [pageNo]; [DbCorruptException] if it cannot be read as a page. */
    fun page(pageNo: Int): Page
}

/** A transaction's pages: reads see its own writes. */
interface PageSink : PageSource {
    /** A page number free for a new page (reused from freed pages, or past the end). */
    fun allocate(): Int

    fun write(pageNo: Int, page: Page)

    /** [pageNo] is no longer used; it may be handed out again by [allocate]. */
    fun free(pageNo: Int)
}

/**
 * Pages in memory, for tests of the B+ tree. With [encode], every write is encoded and every read
 * decoded again, so the tests also run the page format.
 */
class MemoryPages(pageSize: Int = PageGeometry.DEFAULT_PAGE_SIZE, private val encode: Boolean = true) : PageSink {
    override val geometry = PageGeometry(pageSize)
    private val pages = HashMap<Int, Any>()
    private val freed = ArrayList<Int>()
    private var next = 1

    /** Pages in use (written and not freed). */
    val used: Set<Int> get() = pages.keys

    override fun page(pageNo: Int): Page = when (val p = pages[pageNo] ?: throw DbCorruptException("page $pageNo does not exist")) {
        is ByteArray -> PageCodec.decode(p, pageNo)
        else -> p as Page
    }

    override fun allocate(): Int = if (freed.isNotEmpty()) freed.removeAt(freed.lastIndex) else next++

    override fun write(pageNo: Int, page: Page) {
        pages[pageNo] = if (encode) PageCodec.encode(page, geometry.pageSize) else page
    }

    override fun free(pageNo: Int) {
        check(pages.remove(pageNo) != null) { "page $pageNo freed twice" }
        freed += pageNo
    }

    /** Test hook: the stored bytes of [pageNo] (only with [encode]). */
    fun rawBytes(pageNo: Int): ByteArray = pages[pageNo] as ByteArray
}
