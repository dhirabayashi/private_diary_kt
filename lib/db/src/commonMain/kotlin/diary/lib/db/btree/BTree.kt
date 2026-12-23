package diary.lib.db.btree

import diary.lib.db.DbCorruptException
import diary.lib.db.SqlExecutionException
import diary.lib.db.storage.ByteReader
import diary.lib.db.storage.Codec
import diary.lib.db.storage.Key
import diary.lib.db.storage.Row

/**
 * A B+ tree of pages (PLAN.md 2.3, "M8 の設計"): keys and rows in the leaves, separator keys in the
 * interior pages. Leaves have no sibling links; a scan walks with the stack of its parents.
 *
 * The root page never moves while the tree exists, so the page number identifies the tree: when the
 * root splits, its contents move to two new pages and the root keeps only the references to them;
 * when it is left with a single child, the child's contents move up into it.
 *
 * Every page except the root holds at least one key. Pages are immutable objects: changing one means
 * writing a new object for its page number to the [PageSink].
 */
class BTree(val root: Int, private val comparator: Comparator<Key>) {

    private class Entry(override val key: Key, override val value: Row) : Map.Entry<Key, Row> {
        override fun toString() = "$key=$value"
    }

    // --- reading ---

    operator fun get(src: PageSource, key: Key): Row? {
        val leaf = leafFor(src, key)
        val i = search(leaf.cells, key)
        return if (i >= 0) readRow(src, leaf.cells[i].payload) else null
    }

    fun containsKey(src: PageSource, key: Key): Boolean = search(leafFor(src, key).cells, key) >= 0

    fun lastEntryOrNull(src: PageSource): Map.Entry<Key, Row>? {
        var p = src.page(root)
        var depth = 0
        while (p is InteriorPage) {
            if (++depth > MAX_DEPTH) corrupt(root, "tree too deep")
            p = src.page(p.children.last())
        }
        val leaf = p as? LeafPage ?: corrupt(root, "not a tree page")
        val c = leaf.cells.lastOrNull() ?: return null
        return Entry(c.key, readRow(src, c.payload))
    }

    fun count(src: PageSource): Long = Cursor(src, null, false).countRest()

    /** Entries for which [locate] is 0, in key order or reversed (see [diary.lib.db.storage.TreeReader.range]). */
    fun range(src: PageSource, locate: ((Key) -> Int)?, descending: Boolean): Iterator<Map.Entry<Key, Row>> =
        Cursor(src, locate, descending)

    private fun leafFor(src: PageSource, key: Key): LeafPage {
        var no = root
        var depth = 0
        while (true) {
            if (++depth > MAX_DEPTH) corrupt(root, "tree too deep")
            when (val p = src.page(no)) {
                is LeafPage -> return p
                is InteriorPage -> no = p.children[childIndex(p, key)]
                is OverflowPage, is FreeListPage, EmptyPage -> corrupt(no, "not a tree page")
            }
        }
    }

    /** The child of [p] whose range holds [key]: the number of separators <= key. */
    private fun childIndex(p: InteriorPage, key: Key): Int = firstIndex(p.keys.size) { comparator.compare(key, p.keys[it]) < 0 }

    /** Index of [key] in [cells], or -(insertion point) - 1. */
    private fun search(cells: List<LeafCell>, key: Key): Int {
        var lo = 0
        var hi = cells.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val c = comparator.compare(cells[mid].key, key)
            when {
                c < 0 -> lo = mid + 1
                c > 0 -> hi = mid - 1
                else -> return mid
            }
        }
        return -(lo + 1)
    }

    private inner class Cursor(
        private val src: PageSource,
        private val locate: ((Key) -> Int)?,
        private val descending: Boolean,
    ) : Iterator<Map.Entry<Key, Row>> {
        /** The interior pages above [leaf], each with the index of the child taken. */
        private val stack = ArrayList<Pair<InteriorPage, Int>>()
        private lateinit var leaf: LeafPage
        private var pos = 0
        private var nextEntry: Map.Entry<Key, Row>? = null
        private var finished = false

        private fun loc(k: Key) = locate?.invoke(k) ?: 0

        init {
            var no = root
            while (true) {
                val p = src.page(no)
                if (p is InteriorPage) {
                    // Ascending: the first child that can hold a key in the range; descending: the last.
                    val j = if (descending) firstIndex(p.keys.size) { loc(p.keys[it]) > 0 } else firstIndex(p.keys.size) { loc(p.keys[it]) >= 0 }
                    push(p, j)
                    no = p.children[j]
                    continue
                }
                leaf = p as? LeafPage ?: corrupt(no, "not a tree page")
                pos = if (descending) firstIndex(leaf.cells.size) { loc(leaf.cells[it].key) > 0 } - 1 else firstIndex(leaf.cells.size) { loc(leaf.cells[it].key) >= 0 }
                break
            }
        }

        private fun push(p: InteriorPage, child: Int) {
            if (stack.size >= MAX_DEPTH) corrupt(root, "tree too deep")
            stack += p to child
        }

        /** The entries from here on (of a scan of everything). */
        fun countRest(): Long {
            var n = leaf.cells.size.toLong()
            while (nextLeaf()) n += leaf.cells.size
            return n
        }

        /**
         * Moves to the next leaf in scan order; false at the end of the tree. The keys must go on from
         * leaf to leaf: in a damaged file whose pages refer to each other in a circle, a scan would
         * otherwise never end.
         */
        private fun nextLeaf(): Boolean {
            while (stack.isNotEmpty()) {
                val (p, j) = stack.removeAt(stack.lastIndex)
                val k = if (descending) j - 1 else j + 1
                if (k < 0 || k >= p.children.size) continue
                push(p, k)
                var no = p.children[k]
                while (true) {
                    val q = src.page(no)
                    if (q is InteriorPage) {
                        val c = if (descending) q.children.size - 1 else 0
                        push(q, c)
                        no = q.children[c]
                    } else {
                        val next = q as? LeafPage ?: corrupt(no, "not a tree page")
                        if (next.cells.isEmpty() || leaf.cells.isEmpty()) corrupt(no, "empty leaf")
                        val (before, after) = if (descending) next to leaf else leaf to next
                        if (comparator.compare(before.cells.last().key, after.cells.first().key) >= 0) corrupt(no, "keys out of order")
                        leaf = next
                        pos = if (descending) leaf.cells.size - 1 else 0
                        return true
                    }
                }
            }
            return false
        }

        private fun advance() {
            while (!finished && nextEntry == null) {
                if (pos < 0 || pos >= leaf.cells.size) {
                    if (!nextLeaf()) finished = true
                    continue
                }
                val c = leaf.cells[pos]
                val l = loc(c.key)
                if (if (descending) l < 0 else l > 0) { finished = true; break }
                pos += if (descending) -1 else 1
                if (l == 0) nextEntry = Entry(c.key, readRow(src, c.payload))
            }
        }

        override fun hasNext(): Boolean {
            advance()
            return nextEntry != null
        }

        override fun next(): Map.Entry<Key, Row> {
            advance()
            val e = nextEntry ?: throw NoSuchElementException()
            nextEntry = null
            return e
        }
    }

    // --- writing ---

    /** Inserts [key] or replaces its row. */
    fun put(sink: PageSink, key: Key, row: Row) {
        val cell = makeCell(sink, key, row)
        insert(sink, root, cell)?.let { splitRoot(sink, it) }
    }

    /** The root split: its left half (now written to the root page) moves to a new page. */
    private fun splitRoot(sink: PageSink, split: Split) {
        val left = sink.allocate()
        sink.write(left, sink.page(root))
        sink.write(root, InteriorPage(listOf(split.sep), listOf(split.sepBytes), listOf(left, split.right)))
    }

    /** Removes [key]; false if it was not there. */
    fun delete(sink: PageSink, key: Key): Boolean {
        val removed = remove(sink, root, key) ?: return false
        // A longer separator after refilling a page can split the pages above it, the root too.
        removed.split?.let { splitRoot(sink, it) }
        val r = sink.page(root)
        if (r is InteriorPage && r.keys.isEmpty()) {
            val only = r.children[0]
            sink.write(root, sink.page(only))
            sink.free(only)
        }
        return true
    }

    private class Split(val sep: Key, val sepBytes: ByteArray, val right: Int)

    /** A key was removed; [split] is set if the page it was removed under had to split. */
    private class Removed(val split: Split?)

    private fun makeCell(sink: PageSink, key: Key, row: Row): LeafCell {
        val g = sink.geometry
        val keyBytes = encodeValues(key)
        if (keyBytes.size > g.maxKeyBytes) {
            throw SqlExecutionException("key too large: ${keyBytes.size} bytes (an index or primary key value may take at most ${g.maxKeyBytes})")
        }
        val rowBytes = encodeValues(row)
        val payload = if (rowBytes.size <= g.maxInlineRowBytes) Payload.Inline(row, rowBytes) else Payload.Overflow(rowBytes.size, writeOverflow(sink, rowBytes))
        return LeafCell(key, keyBytes, payload)
    }

    private fun insert(sink: PageSink, pageNo: Int, cell: LeafCell): Split? = when (val p = sink.page(pageNo)) {
        is LeafPage -> {
            val cells = p.cells.toMutableList()
            val i = search(cells, cell.key)
            if (i >= 0) {
                freePayload(sink, cells[i].payload)
                cells[i] = cell
            } else {
                cells.add(-i - 1, cell)
            }
            writeLeaf(sink, pageNo, cells)
        }
        is InteriorPage -> {
            val ci = childIndex(p, cell.key)
            insert(sink, p.children[ci], cell)?.let { s ->
                val keys = p.keys.toMutableList().apply { add(ci, s.sep) }
                val keyBytes = p.keyBytes.toMutableList().apply { add(ci, s.sepBytes) }
                val children = p.children.toMutableList().apply { add(ci + 1, s.right) }
                writeInterior(sink, pageNo, keys, keyBytes, children)
            }
        }
        is OverflowPage, is FreeListPage, EmptyPage -> corrupt(pageNo, "not a tree page")
    }

    /** Writes [cells] to [pageNo], splitting into a new right sibling if they do not fit. */
    private fun writeLeaf(sink: PageSink, pageNo: Int, cells: List<LeafCell>): Split? {
        val page = LeafPage(cells)
        val size = sink.geometry.pageSize
        if (page.encodedSize <= size) {
            sink.write(pageNo, page)
            return null
        }
        val k = balancedSplit(cells.map { it.encodedSize }, PageGeometry.LEAF_HEADER, size, promote = false)
        val right = sink.allocate()
        sink.write(pageNo, LeafPage(cells.subList(0, k).toList()))
        sink.write(right, LeafPage(cells.subList(k, cells.size).toList()))
        return Split(cells[k].key, cells[k].keyBytes, right)
    }

    private fun writeInterior(sink: PageSink, pageNo: Int, keys: List<Key>, keyBytes: List<ByteArray>, children: List<Int>): Split? {
        val page = InteriorPage(keys, keyBytes, children)
        val size = sink.geometry.pageSize
        if (page.encodedSize <= size) {
            sink.write(pageNo, page)
            return null
        }
        val k = balancedSplit(keyBytes.map { it.size + 4 }, PageGeometry.INTERIOR_HEADER, size, promote = true)
        val right = sink.allocate()
        sink.write(pageNo, InteriorPage(keys.subList(0, k).toList(), keyBytes.subList(0, k).toList(), children.subList(0, k + 1).toList()))
        sink.write(right, InteriorPage(keys.subList(k + 1, keys.size).toList(), keyBytes.subList(k + 1, keys.size).toList(), children.subList(k + 1, children.size).toList()))
        return Split(keys[k], keyBytes[k], right)
    }

    /**
     * Where to cut items of [sizes] into two pages that both fit, as evenly as possible by bytes.
     * For leaves the result is the first item of the right page. With [promote] (interior pages) it is
     * the item that moves up to the parent, and both sides keep at least one item.
     */
    private fun balancedSplit(sizes: List<Int>, header: Int, pageSize: Int, promote: Boolean): Int {
        val total = sizes.sum()
        var best = -1
        var bestDiff = Int.MAX_VALUE
        var before = 0
        val range = if (promote) 1..sizes.size - 2 else 1..sizes.size - 1
        for (k in 0 until sizes.size) {
            if (k in range) {
                val left = header + before
                val right = header + total - before - if (promote) sizes[k] else 0
                if (left <= pageSize && right <= pageSize) {
                    val d = kotlin.math.abs(left - right)
                    if (d < bestDiff) { bestDiff = d; best = k }
                }
            }
            before += sizes[k]
        }
        check(best >= 0) { "no way to split ${sizes.size} items of $total bytes" }
        return best
    }

    /** Removes [key] from the subtree at [pageNo]; null if it was not there. */
    private fun remove(sink: PageSink, pageNo: Int, key: Key): Removed? = when (val p = sink.page(pageNo)) {
        is LeafPage -> {
            val i = search(p.cells, key)
            if (i < 0) {
                null
            } else {
                freePayload(sink, p.cells[i].payload)
                sink.write(pageNo, LeafPage(p.cells.toMutableList().apply { removeAt(i) }))
                Removed(null)
            }
        }
        is InteriorPage -> {
            val ci = childIndex(p, key)
            remove(sink, p.children[ci], key)?.let { r ->
                val s = r.split
                if (s == null) {
                    Removed(rebalance(sink, pageNo, p, ci))
                } else {
                    val keys = p.keys.toMutableList().apply { add(ci, s.sep) }
                    val keyBytes = p.keyBytes.toMutableList().apply { add(ci, s.sepBytes) }
                    val children = p.children.toMutableList().apply { add(ci + 1, s.right) }
                    Removed(writeInterior(sink, pageNo, keys, keyBytes, children))
                }
            }
        }
        is OverflowPage, is FreeListPage, EmptyPage -> corrupt(pageNo, "not a tree page")
    }

    /**
     * After a delete in child [ci] of [parent]: merges the child with a sibling, or refills it from one,
     * if it got small. Refilling changes the separator in [parent], which can make [parent] split.
     */
    private fun rebalance(sink: PageSink, parentNo: Int, parent: InteriorPage, ci: Int): Split? {
        val g = sink.geometry
        val child = sink.page(parent.children[ci])
        val empty = (child is LeafPage && child.cells.isEmpty()) || (child is InteriorPage && child.keys.isEmpty())
        if (!empty && child.encodedSize >= g.underflowBytes) return null
        val li = if (ci > 0) ci - 1 else ci
        val leftNo = parent.children[li]
        val rightNo = parent.children[li + 1]
        val left = sink.page(leftNo)
        val right = sink.page(rightNo)
        val keys = parent.keys.toMutableList()
        val keyBytes = parent.keyBytes.toMutableList()
        val children = parent.children.toMutableList()
        fun dropSeparator() {
            keys.removeAt(li)
            keyBytes.removeAt(li)
            children.removeAt(li + 1)
            sink.free(rightNo)
        }
        when {
            left is LeafPage && right is LeafPage -> {
                val cells = left.cells + right.cells
                if (LeafPage(cells).encodedSize <= g.pageSize) {
                    sink.write(leftNo, LeafPage(cells))
                    dropSeparator()
                } else {
                    val k = balancedSplit(cells.map { it.encodedSize }, PageGeometry.LEAF_HEADER, g.pageSize, promote = false)
                    sink.write(leftNo, LeafPage(cells.subList(0, k).toList()))
                    sink.write(rightNo, LeafPage(cells.subList(k, cells.size).toList()))
                    keys[li] = cells[k].key
                    keyBytes[li] = cells[k].keyBytes
                }
            }
            left is InteriorPage && right is InteriorPage -> {
                val ks: List<Key> = ArrayList<Key>(left.keys).apply { add(parent.keys[li]); addAll(right.keys) }
                val kb: List<ByteArray> = ArrayList<ByteArray>(left.keyBytes).apply { add(parent.keyBytes[li]); addAll(right.keyBytes) }
                val cs = left.children + right.children
                val merged = InteriorPage(ks, kb, cs)
                if (merged.encodedSize <= g.pageSize) {
                    sink.write(leftNo, merged)
                    dropSeparator()
                } else {
                    val k = balancedSplit(kb.map { it.size + 4 }, PageGeometry.INTERIOR_HEADER, g.pageSize, promote = true)
                    sink.write(leftNo, InteriorPage(ks.subList(0, k).toList(), kb.subList(0, k).toList(), cs.subList(0, k + 1).toList()))
                    sink.write(rightNo, InteriorPage(ks.subList(k + 1, ks.size).toList(), kb.subList(k + 1, kb.size).toList(), cs.subList(k + 1, cs.size).toList()))
                    keys[li] = ks[k]
                    keyBytes[li] = kb[k]
                }
            }
            else -> corrupt(parentNo, "children of different kinds")
        }
        return writeInterior(sink, parentNo, keys, keyBytes, children)
    }

    companion object {
        /** Far deeper than any tree of 2^31 pages: more means pages that refer to each other in a circle. */
        private const val MAX_DEPTH = 64

        /** Creates an empty tree in a new page. */
        fun create(sink: PageSink, comparator: Comparator<Key>): BTree {
            val root = sink.allocate()
            sink.write(root, LeafPage(emptyList()))
            return BTree(root, comparator)
        }

        /** Frees every page of the tree rooted at [root], its overflow pages included. */
        fun drop(sink: PageSink, root: Int) {
            fun walk(no: Int) {
                when (val p = sink.page(no)) {
                    is LeafPage -> for (c in p.cells) freePayload(sink, c.payload)
                    is InteriorPage -> for (c in p.children) walk(c)
                    is OverflowPage, is FreeListPage, EmptyPage -> corrupt(no, "not a tree page")
                }
                sink.free(no)
            }
            walk(root)
        }

        private fun corrupt(pageNo: Int, why: String): Nothing = throw DbCorruptException("page $pageNo: $why")

        /** The smallest i in 0..n with pred(i), for a predicate false then true; n if none. */
        private inline fun firstIndex(n: Int, pred: (Int) -> Boolean): Int {
            var lo = 0
            var hi = n
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (pred(mid)) hi = mid else lo = mid + 1
            }
            return lo
        }

        private fun writeOverflow(sink: PageSink, bytes: ByteArray): Int {
            val cap = sink.geometry.overflowCapacity
            val n = (bytes.size + cap - 1) / cap
            val pages = IntArray(n) { sink.allocate() }
            for (i in 0 until n) {
                val from = i * cap
                val data = bytes.copyOfRange(from, minOf(bytes.size, from + cap))
                sink.write(pages[i], OverflowPage(if (i + 1 < n) pages[i + 1] else 0, data))
            }
            return pages[0]
        }

        private fun freePayload(sink: PageSink, p: Payload) {
            if (p !is Payload.Overflow) return
            var no = p.firstPage
            while (no != 0) {
                val o = sink.page(no) as? OverflowPage ?: corrupt(no, "not an overflow page")
                sink.free(no)
                no = o.next
            }
        }

        /** The row of [p], read from the overflow pages if it is not in the cell. */
        fun readRow(src: PageSource, p: Payload): Row = when (p) {
            is Payload.Inline -> p.row
            is Payload.Overflow -> {
                val bytes = ByteArray(p.length)
                var at = 0
                var no = p.firstPage
                var pages = 0
                val maxPages = (p.length + src.geometry.overflowCapacity - 1) / src.geometry.overflowCapacity
                while (no != 0) {
                    if (++pages > maxPages) corrupt(no, "overflow chain longer than its row")
                    val o = src.page(no) as? OverflowPage ?: corrupt(no, "not an overflow page")
                    if (at + o.data.size > bytes.size) corrupt(no, "overflow chain longer than its row")
                    o.data.copyInto(bytes, at)
                    at += o.data.size
                    no = o.next
                }
                if (at != bytes.size) corrupt(p.firstPage, "overflow chain shorter than its row")
                val r = ByteReader(bytes)
                val row = Codec.readValues(r)
                if (r.remaining != 0) corrupt(p.firstPage, "trailing bytes in an overflowed row")
                row
            }
        }

        /** What [check] found: problems (empty if none), the pages the tree uses, and its entries. */
        class CheckResult(val problems: List<String>, val pages: List<Int>, val entries: Long)

        /**
         * Checks the tree rooted at [root]: key order within pages and against the separators above,
         * leaves all at one depth, no empty page but the root, page sizes, key sizes, and overflow
         * chains that hold exactly their row. A page used twice is reported.
         */
        fun check(src: PageSource, root: Int, comparator: Comparator<Key>): CheckResult {
            val problems = ArrayList<String>()
            val pages = ArrayList<Int>()
            val seen = HashSet<Int>()
            var leafDepth = -1
            var entries = 0L
            val g = src.geometry
            fun use(no: Int): Boolean {
                pages += no
                if (!seen.add(no)) { problems += "page $no is used twice"; return false }
                return true
            }
            fun inBounds(k: Key, lo: Key?, hi: Key?) = (lo == null || comparator.compare(k, lo) >= 0) && (hi == null || comparator.compare(k, hi) < 0)
            fun walk(no: Int, depth: Int, lo: Key?, hi: Key?) {
                if (!use(no)) return
                val p = try { src.page(no) } catch (e: DbCorruptException) { problems += e.message ?: "page $no: corrupt"; return }
                if (p.encodedSize > g.pageSize) problems += "page $no: ${p.encodedSize} bytes"
                when (p) {
                    is LeafPage -> {
                        if (leafDepth < 0) leafDepth = depth else if (leafDepth != depth) problems += "page $no: leaf at depth $depth, others at $leafDepth"
                        if (p.cells.isEmpty() && no != root) problems += "page $no: empty leaf"
                        for ((i, c) in p.cells.withIndex()) {
                            if (c.keyBytes.size > g.maxKeyBytes) problems += "page $no: key of ${c.keyBytes.size} bytes"
                            if (i > 0 && comparator.compare(p.cells[i - 1].key, c.key) >= 0) problems += "page $no: keys out of order at $i"
                            if (!inBounds(c.key, lo, hi)) problems += "page $no: key outside its separators at $i"
                            val pl = c.payload
                            if (pl is Payload.Overflow) {
                                var o = pl.firstPage
                                var ok = true
                                while (o != 0 && ok) {
                                    ok = use(o)
                                    o = if (ok) ((try { src.page(o) } catch (_: DbCorruptException) { null }) as? OverflowPage)?.next ?: 0 else 0
                                }
                                try { readRow(src, pl) } catch (e: DbCorruptException) { problems += e.message ?: "page $no: bad overflow" }
                            }
                        }
                        entries += p.cells.size
                    }
                    is InteriorPage -> {
                        if (p.keys.isEmpty()) problems += "page $no: interior page without keys"
                        for (i in p.keys.indices) {
                            if (i > 0 && comparator.compare(p.keys[i - 1], p.keys[i]) >= 0) problems += "page $no: separators out of order at $i"
                            if (!inBounds(p.keys[i], lo, hi)) problems += "page $no: separator outside its range at $i"
                        }
                        for ((i, c) in p.children.withIndex()) {
                            walk(c, depth + 1, if (i == 0) lo else p.keys[i - 1], if (i == p.keys.size) hi else p.keys[i])
                        }
                    }
                    is OverflowPage, is FreeListPage, EmptyPage -> problems += "page $no: not a tree page"
                }
            }
            walk(root, 0, null, null)
            return CheckResult(problems, pages, entries)
        }
    }
}
