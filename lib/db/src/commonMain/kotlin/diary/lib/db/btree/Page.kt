package diary.lib.db.btree

import diary.lib.db.DbCorruptException
import diary.lib.db.storage.ByteReader
import diary.lib.db.storage.ByteWriter
import diary.lib.db.storage.Codec
import diary.lib.db.storage.Key
import diary.lib.db.storage.Row
import diary.lib.zip.Crc32

/*
 * Pages of storage v2 (PLAN.md 2.3, "M8 の設計"). A page is kept decoded (keys and rows as values)
 * and is immutable: a writer replaces a page with a new object. Each page knows its encoded size, so
 * the B+ tree can split before a page would no longer fit.
 *
 * Layout (big-endian). Every page: CRC-32 of the rest of the page (4), type (1). Then
 * - leaf:     cell count u16, cells: key (values), payload tag, payload
 *             (tag 0: the row's values; tag 1: row length varint, first overflow page u32)
 * - interior: key count u16, first child u32, then (key, child u32) per key
 * - overflow: next page u32 (0 = last), length u16, bytes
 * - free list: next page u32 (0 = last), count u16, free page numbers u32
 * - empty (a free page): nothing
 * The rest of the page is zero.
 */

/** Sizes that follow from the page size. Small page sizes are for tests (more splits per row). */
class PageGeometry(val pageSize: Int) {
    init {
        require(pageSize in SIZES) { "page size must be a power of two in 512..$MAX_PAGE_SIZE" }
    }

    /** The largest key, encoded. 1,000 bytes for 4 KiB pages (PLAN.md 5 章 25). */
    val maxKeyBytes: Int = (pageSize - 96) / 4

    /** Rows longer than this, encoded, go to overflow pages. */
    val maxInlineRowBytes: Int = maxKeyBytes

    /** Bytes of row data one overflow page holds. */
    val overflowCapacity: Int = pageSize - OVERFLOW_HEADER

    /** Free page numbers one page of the free list holds. */
    val freeListCapacity: Int = (pageSize - FREE_LIST_HEADER) / 4

    /** A non-root page smaller than this is merged with or refilled from a sibling. */
    val underflowBytes: Int = pageSize / 3

    companion object {
        const val DEFAULT_PAGE_SIZE = 4096
        const val MAX_PAGE_SIZE = 65536
        val SIZES: List<Int> = List(8) { 512 shl it }
        const val LEAF_HEADER = 4 + 1 + 2
        const val INTERIOR_HEADER = 4 + 1 + 2 + 4
        const val OVERFLOW_HEADER = 4 + 1 + 4 + 2
        const val FREE_LIST_HEADER = 4 + 1 + 4 + 2
    }
}

/** Where a leaf cell's row is: in the cell, or in a chain of overflow pages. */
sealed class Payload {
    abstract val encodedSize: Int

    class Inline(val row: Row, val bytes: ByteArray) : Payload() {
        override val encodedSize: Int get() = 1 + bytes.size
    }

    class Overflow(val length: Int, val firstPage: Int) : Payload() {
        override val encodedSize: Int get() = 1 + varintSize(length.toLong()) + 4
    }
}

class LeafCell(val key: Key, val keyBytes: ByteArray, val payload: Payload) {
    val encodedSize: Int get() = keyBytes.size + payload.encodedSize
}

sealed class Page {
    abstract val encodedSize: Int
}

class LeafPage(val cells: List<LeafCell>) : Page() {
    override val encodedSize: Int = PageGeometry.LEAF_HEADER + cells.sumOf { it.encodedSize }
}

/** [children] has one more element than [keys]: child i holds the keys k with keys[i-1] <= k < keys[i]. */
class InteriorPage(val keys: List<Key>, val keyBytes: List<ByteArray>, val children: List<Int>) : Page() {
    init {
        require(children.size == keys.size + 1 && keyBytes.size == keys.size) { "interior page shape" }
    }

    override val encodedSize: Int = PageGeometry.INTERIOR_HEADER + keyBytes.sumOf { it.size + 4 }
}

class OverflowPage(val next: Int, val data: ByteArray) : Page() {
    override val encodedSize: Int get() = PageGeometry.OVERFLOW_HEADER + data.size
}

/** One page of the free list: [pages] are free, and so is this page itself once [pages] is empty. */
class FreeListPage(val next: Int, val pages: List<Int>) : Page() {
    override val encodedSize: Int get() = PageGeometry.FREE_LIST_HEADER + pages.size * 4
}

/** A free page. Writing it over the old contents makes sure deleted text does not stay in the file. */
object EmptyPage : Page() {
    override val encodedSize: Int get() = 4 + 1
}

internal fun varintSize(v: Long): Int {
    var n = 1
    var x = v ushr 7
    while (x != 0L) { n++; x = x ushr 7 }
    return n
}

internal fun encodeValues(vs: List<diary.lib.db.SqlValue>): ByteArray {
    val w = ByteWriter(32)
    Codec.writeValues(w, vs)
    return w.toByteArray()
}

object PageCodec {
    private const val T_LEAF = 1
    private const val T_INTERIOR = 2
    private const val T_OVERFLOW = 3
    private const val T_FREE_LIST = 4
    private const val T_EMPTY = 5
    private const val P_INLINE = 0
    private const val P_OVERFLOW = 1

    fun encode(page: Page, pageSize: Int): ByteArray {
        check(page.encodedSize <= pageSize) { "page of ${page.encodedSize} bytes does not fit in $pageSize" }
        val w = ByteWriter(pageSize)
        w.u32(0) // CRC, filled in below
        when (page) {
            is LeafPage -> {
                w.byte(T_LEAF)
                u16(w, page.cells.size)
                for (c in page.cells) {
                    w.bytes(c.keyBytes)
                    when (val p = c.payload) {
                        is Payload.Inline -> { w.byte(P_INLINE); w.bytes(p.bytes) }
                        is Payload.Overflow -> { w.byte(P_OVERFLOW); w.varint(p.length.toLong()); w.u32(p.firstPage.toLong()) }
                    }
                }
            }
            is InteriorPage -> {
                w.byte(T_INTERIOR)
                u16(w, page.keys.size)
                w.u32(page.children[0].toLong())
                for (i in page.keys.indices) {
                    w.bytes(page.keyBytes[i])
                    w.u32(page.children[i + 1].toLong())
                }
            }
            is OverflowPage -> {
                w.byte(T_OVERFLOW)
                w.u32(page.next.toLong())
                u16(w, page.data.size)
                w.bytes(page.data)
            }
            is FreeListPage -> {
                w.byte(T_FREE_LIST)
                w.u32(page.next.toLong())
                u16(w, page.pages.size)
                for (p in page.pages) w.u32(p.toLong())
            }
            EmptyPage -> w.byte(T_EMPTY)
        }
        check(w.size == page.encodedSize) { "encoded ${w.size} bytes, expected ${page.encodedSize}" }
        while (w.size < pageSize) w.byte(0)
        w.putU32At(0, w.crc(4))
        return w.toByteArray()
    }

    /** Decodes [bytes] (one whole page); a wrong checksum or an impossible structure is corruption. */
    fun decode(bytes: ByteArray, pageNo: Int): Page {
        fun bad(why: String): Nothing = throw DbCorruptException("page $pageNo: $why")
        val stored = ByteReader(bytes, 0, 4).u32()
        if (Crc32.of(bytes, 4, bytes.size - 4) != stored) bad("checksum mismatch")
        val r = ByteReader(bytes, 4)
        try {
            return when (r.byte()) {
                T_LEAF -> {
                    val n = u16(r)
                    LeafPage(
                        List(n) {
                            val ks = r.pos
                            val key = Codec.readValues(r)
                            val keyBytes = bytes.copyOfRange(ks, r.pos)
                            val payload = when (r.byte()) {
                                P_INLINE -> {
                                    val rs = r.pos
                                    val row = Codec.readValues(r)
                                    Payload.Inline(row, bytes.copyOfRange(rs, r.pos))
                                }
                                P_OVERFLOW -> {
                                    val len = r.varint()
                                    if (len <= 0 || len > Int.MAX_VALUE) bad("bad overflow length")
                                    Payload.Overflow(len.toInt(), pageNumber(r.u32()) ?: bad("bad overflow page"))
                                }
                                else -> bad("bad payload tag")
                            }
                            LeafCell(key, keyBytes, payload)
                        },
                    )
                }
                T_INTERIOR -> {
                    val n = u16(r)
                    val children = ArrayList<Int>(n + 1)
                    children += pageNumber(r.u32()) ?: bad("bad child page")
                    val keys = ArrayList<Key>(n)
                    val keyBytes = ArrayList<ByteArray>(n)
                    repeat(n) {
                        val ks = r.pos
                        keys += Codec.readValues(r)
                        keyBytes += bytes.copyOfRange(ks, r.pos)
                        children += pageNumber(r.u32()) ?: bad("bad child page")
                    }
                    InteriorPage(keys, keyBytes, children)
                }
                T_OVERFLOW -> {
                    val next = r.u32()
                    val len = u16(r)
                    if (len > bytes.size - PageGeometry.OVERFLOW_HEADER) bad("bad overflow length")
                    OverflowPage(if (next == 0L) 0 else pageNumber(next) ?: bad("bad next page"), r.bytes(len))
                }
                T_FREE_LIST -> {
                    val next = r.u32()
                    val n = u16(r)
                    FreeListPage(if (next == 0L) 0 else pageNumber(next) ?: bad("bad next page"), List(n) { pageNumber(r.u32()) ?: bad("bad free page") })
                }
                T_EMPTY -> EmptyPage
                else -> bad("unknown page type")
            }
        } catch (e: DbCorruptException) {
            if (e.message?.startsWith("page ") == true) throw e
            bad(e.message ?: "corrupt")
        }
    }

    /** Page 0 is the file header, never a child or an overflow page. */
    private fun pageNumber(v: Long): Int? = if (v in 1..Int.MAX_VALUE.toLong()) v.toInt() else null

    private fun u16(w: ByteWriter, v: Int) {
        w.byte(v ushr 8)
        w.byte(v and 0xFF)
    }

    private fun u16(r: ByteReader): Int = (r.byte() shl 8) or r.byte()
}

/**
 * Page 0 of a DB file. Layout: magic (8), CRC-32 of the rest of the page (4), page size u32, page
 * count u32, first page of the free list u32 (0 = none), root of the tree directory u32, seq i64.
 * The magic comes first, so that a file's format shows in its first 8 bytes in every version.
 */
class FileHeader(val pageSize: Int, val pageCount: Int, val freeList: Int, val directory: Int, val seq: Long) {
    fun encode(): ByteArray {
        val w = ByteWriter(pageSize)
        w.bytes(MAGIC)
        w.u32(0) // CRC, filled in below
        w.u32(pageSize.toLong())
        w.u32(pageCount.toLong())
        w.u32(freeList.toLong())
        w.u32(directory.toLong())
        w.i64(seq)
        while (w.size < pageSize) w.byte(0)
        w.putU32At(MAGIC.size, w.crc(MAGIC.size + 4))
        return w.toByteArray()
    }

    companion object {
        val MAGIC: ByteArray = "PDKTDB\u0000\u0002".encodeToByteArray()

        /** Reads the header from the start of [bytes], which may be the header page or the whole file. */
        fun decode(bytes: ByteArray): FileHeader {
            fun bad(why: String): Nothing = throw DbCorruptException("page 0: $why")
            if (bytes.size < MAGIC.size + 8 || !bytes.copyOf(MAGIC.size).contentEquals(MAGIC)) throw DbCorruptException("not a database file of this format")
            val r = ByteReader(bytes, MAGIC.size)
            val stored = r.u32()
            val pageSize = r.u32()
            if (pageSize !in 512..65536 || pageSize and (pageSize - 1) != 0L || pageSize > bytes.size) bad("bad page size")
            if (Crc32.of(bytes, MAGIC.size + 4, pageSize.toInt() - MAGIC.size - 4) != stored) bad("checksum mismatch")
            val count = r.u32()
            val free = r.u32()
            val directory = r.u32()
            val seq = r.i64()
            if (count !in 2..Int.MAX_VALUE.toLong()) bad("bad page count")
            if (free >= count) bad("bad free list")
            if (directory !in 1 until count) bad("bad tree directory")
            if (seq < 0) bad("bad commit number")
            return FileHeader(pageSize.toInt(), count.toInt(), free.toInt(), directory.toInt(), seq)
        }
    }
}
