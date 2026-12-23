package diary.lib.db.btree

import diary.lib.collections.PersistentSortedMap
import diary.lib.db.DbCorruptException
import diary.lib.db.SqlExecutionException
import diary.lib.db.SqlValue
import diary.lib.db.storage.Key
import diary.lib.db.storage.KeyComparator
import diary.lib.db.storage.Row
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The B+ tree against the in-memory sorted map of storage v1 as the model (PLAN.md 2.3, "M8 の設計"). */
class BTreeTest {

    private fun int(v: Long) = SqlValue.Int(v)
    private fun text(s: String) = SqlValue.Text(s)

    private fun row(rnd: Random): Row = when (rnd.nextInt(20)) {
        0 -> emptyList()
        in 1..11 -> listOf(int(rnd.nextLong()), text("x".repeat(rnd.nextInt(40))))
        in 12..17 -> listOf(text("本文".repeat(rnd.nextInt(20, 300))), SqlValue.Null)
        else -> listOf(text("長い本文。".repeat(rnd.nextInt(300, 1500))), SqlValue.Blob(rnd.nextBytes(rnd.nextInt(0, 2000))))
    }

    private class Setup(val pageSize: Int, val descending: List<Boolean>, val key: (Random) -> Key)

    private val setups = listOf(
        // A table: rowid keys.
        Setup(512, emptyList()) { r -> listOf(SqlValue.Int(r.nextLong(0, 3000))) },
        Setup(4096, emptyList()) { r -> listOf(SqlValue.Int(r.nextLong(0, 3000))) },
        // An index: (text DESC, rowid), with NULLs and keys of many lengths.
        Setup(512, listOf(true)) { r ->
            val v = if (r.nextInt(20) == 0) SqlValue.Null else SqlValue.Text("k" + "あ".repeat(r.nextInt(0, 25)) + r.nextInt(50))
            listOf(v, SqlValue.Int(r.nextLong(0, 200)))
        },
        Setup(4096, listOf(false, true)) { r ->
            listOf(SqlValue.Text("2026-" + r.nextInt(100, 999) + "x".repeat(r.nextInt(0, 300))), SqlValue.Int(r.nextLong(0, 100)))
        },
    )

    private fun entries(it: Iterator<Map.Entry<Key, Row>>) = it.asSequence().map { it.key to it.value }.toList()

    private fun assertMatches(tree: BTree, pages: MemoryPages, model: PersistentSortedMap<Key, Row>, cmp: Comparator<Key>, firstDescending: Boolean, rnd: Random, keyOf: (Random) -> Key) {
        val check = BTree.check(pages, tree.root, cmp)
        assertEquals(emptyList(), check.problems)
        // Every page in use belongs to the tree: nothing leaks.
        assertEquals(pages.used, check.pages.toSet())
        assertEquals(model.size.toLong(), check.entries)
        assertEquals(model.size.toLong(), tree.count(pages))
        assertEquals(entries(model.iterator()), entries(tree.range(pages, null, false)))
        assertEquals(entries(model.descendingIterator()), entries(tree.range(pages, null, true)))
        assertEquals(model.lastEntryOrNull()?.let { it.key to it.value }, tree.lastEntryOrNull(pages)?.let { it.key to it.value })
        repeat(8) {
            val k = keyOf(rnd)
            assertEquals(model[k], tree[pages, k])
            assertEquals(model.containsKey(k), tree.containsKey(pages, k))
            // A range between two keys, and a range on the first column only (how the executor looks up an index).
            val other = keyOf(rnd)
            val (lo, hi) = if (cmp.compare(k, other) <= 0) k to other else other to k
            val between: (Key) -> Int = { x -> if (cmp.compare(x, lo) < 0) -1 else if (cmp.compare(x, hi) > 0) 1 else 0 }
            val first = k[0]
            val dir = if (firstDescending) -1 else 1
            val prefix: (Key) -> Int = { x -> dir * x[0].compareTo(first) }
            for (locate in listOf(between, prefix)) {
                for (desc in listOf(false, true)) {
                    val want = (if (desc) model.descendingIterator() else model.iterator()).asSequence().filter { locate(it.key) == 0 }.map { it.key to it.value }.toList()
                    assertEquals(want, entries(tree.range(pages, locate, desc)))
                }
            }
        }
    }

    // One test per setup: together they come close to the time limit of a test on Node.
    @Test
    fun matchesTheModelWithRowidKeysOnSmallPages() = matchesTheModel(0)

    @Test
    fun matchesTheModelWithRowidKeys() = matchesTheModel(1)

    @Test
    fun matchesTheModelWithIndexKeysOnSmallPages() = matchesTheModel(2)

    @Test
    fun matchesTheModelWithIndexKeys() = matchesTheModel(3)

    /** Random writes and deletes. */
    private fun matchesTheModel(n: Int) {
        val s = setups[n]
        val rnd = Random(1000 + n)
        val pages = MemoryPages(s.pageSize)
        val cmp = KeyComparator(s.descending.toBooleanArray())
        val tree = BTree.create(pages, cmp)
        var model = PersistentSortedMap.empty<Key, Row>(cmp)
        for (step in 1..2500) {
            // Grow first, then shrink, so that splits and then merges happen at every level.
            val deleting = rnd.nextInt(100) < if (step < 1500) 25 else 75
            if (deleting) {
                val k = if (model.isEmpty() || rnd.nextInt(5) == 0) s.key(rnd) else model.asSequence().drop(rnd.nextInt(model.size)).first().key
                assertEquals(model.containsKey(k), tree.delete(pages, k), "delete at step $step")
                model = model.remove(k)
            } else {
                val k = s.key(rnd)
                val r = row(rnd)
                tree.put(pages, k, r)
                model = model.put(k, r)
            }
            if (step % 250 == 0) assertMatches(tree, pages, model, cmp, s.descending.firstOrNull() ?: false, rnd, s.key)
        }
        // Delete everything that is left: only the root remains, an empty leaf.
        for (e in model.toList()) assertTrue(tree.delete(pages, e.key))
        model = PersistentSortedMap.empty(cmp)
        assertMatches(tree, pages, model, cmp, s.descending.firstOrNull() ?: false, rnd, s.key)
        assertEquals(setOf(tree.root), pages.used)
    }

    @Test
    fun theTreeGrowsAndShrinksAroundAFixedRoot() {
        val pages = MemoryPages(512)
        val cmp = KeyComparator(BooleanArray(0))
        val tree = BTree.create(pages, cmp)
        for (i in 1..2000L) tree.put(pages, listOf(int(i)), listOf(text("row $i")))
        val deep = BTree.check(pages, tree.root, cmp)
        assertEquals(emptyList(), deep.problems)
        assertTrue(pages.page(tree.root) is InteriorPage)
        assertTrue(deep.pages.size > 50)
        for (i in 1..2000L) assertTrue(tree.delete(pages, listOf(int(i))))
        assertTrue(pages.page(tree.root) is LeafPage)
        assertEquals(setOf(tree.root), pages.used)
        assertFalse(tree.delete(pages, listOf(int(1))))
        assertNull(tree.lastEntryOrNull(pages))
    }

    @Test
    fun longRowsGoToOverflowPagesAndComeBack() {
        val pages = MemoryPages()
        val cmp = KeyComparator(BooleanArray(0))
        val tree = BTree.create(pages, cmp)
        val body = "日記の本文。".repeat(20_000)
        val blob = Random(7).nextBytes(50_000)
        tree.put(pages, listOf(int(1)), listOf(text(body), SqlValue.Blob(blob)))
        val back = tree[pages, listOf(int(1))]!!
        assertEquals(body, (back[0] as SqlValue.Text).value)
        assertContentEquals(blob, (back[1] as SqlValue.Blob).bytes())
        val used = pages.used.size
        assertTrue(used > 100, "the row should span many overflow pages, got $used")
        // Replacing and deleting the row free its overflow pages.
        tree.put(pages, listOf(int(1)), listOf(text("short")))
        assertEquals(setOf(tree.root), pages.used)
        tree.put(pages, listOf(int(1)), listOf(text(body)))
        tree.delete(pages, listOf(int(1)))
        assertEquals(setOf(tree.root), pages.used)
    }

    @Test
    fun dropFreesEveryPage() {
        val pages = MemoryPages(512)
        val cmp = KeyComparator(BooleanArray(0))
        val keep = BTree.create(pages, cmp)
        keep.put(pages, listOf(int(1)), listOf(text("kept")))
        val tree = BTree.create(pages, cmp)
        val rnd = Random(3)
        for (i in 1..500L) tree.put(pages, listOf(int(i)), row(rnd))
        BTree.drop(pages, tree.root)
        assertEquals(setOf(keep.root), pages.used)
        assertEquals(listOf(text("kept")), keep[pages, listOf(int(1))])
    }

    @Test
    fun keysHaveALimit() {
        val pages = MemoryPages()
        assertEquals(1000, pages.geometry.maxKeyBytes)
        val cmp = KeyComparator(BooleanArray(1))
        val tree = BTree.create(pages, cmp)
        // A key is encoded as: count (1), tag (1), length (2 for 996), bytes.
        val fits = listOf(text("a".repeat(996)))
        tree.put(pages, fits, emptyList())
        val tooLong = listOf(text("a".repeat(997)))
        val e = assertFailsWith<SqlExecutionException> { tree.put(pages, tooLong, emptyList()) }
        assertTrue("1001 bytes" in e.message!!, e.message)
        assertEquals(1, tree.count(pages))
        // Keys at the limit still split and merge.
        for (i in 0 until 40) tree.put(pages, listOf(text(i.toString().padStart(3, '0') + "b".repeat(993))), listOf(text("v".repeat(1000))))
        assertEquals(emptyList(), BTree.check(pages, tree.root, cmp).problems)
        for (i in 0 until 40) assertTrue(tree.delete(pages, listOf(text(i.toString().padStart(3, '0') + "b".repeat(993)))))
        assertEquals(emptyList(), BTree.check(pages, tree.root, cmp).problems)
    }

    @Test
    fun damagedPagesAreReportedAsCorruption() {
        val pages = MemoryPages(512)
        val cmp = KeyComparator(BooleanArray(0))
        val tree = BTree.create(pages, cmp)
        for (i in 1..300L) tree.put(pages, listOf(int(i)), listOf(text("row $i")))
        val victim = pages.used.first { it != tree.root }
        val raw = pages.rawBytes(victim)
        for (bit in listOf(4 * 8, 100 * 8 + 3, raw.size * 8 - 1)) {
            raw[bit / 8] = (raw[bit / 8].toInt() xor (1 shl (bit % 8))).toByte()
            assertFailsWith<DbCorruptException> { pages.page(victim) }
            raw[bit / 8] = (raw[bit / 8].toInt() xor (1 shl (bit % 8))).toByte()
        }
        raw[200] = (raw[200].toInt() xor 1).toByte()
        val found = BTree.check(pages, tree.root, cmp).problems
        assertTrue(found.any { "page $victim" in it && "checksum" in it }, found.toString())
        assertFailsWith<DbCorruptException> { entries(tree.range(pages, null, false)) }
    }

    /** Pages with right checksums that refer to each other in a circle: reading must fail, not go on for ever. */
    @Test
    fun aCircleOfPagesIsCorruption() {
        for (last in listOf(false, true)) {
            val pages = MemoryPages(512)
            val cmp = KeyComparator(BooleanArray(0))
            val tree = BTree.create(pages, cmp)
            for (i in 1..2000L) tree.put(pages, listOf(int(i)), listOf(text("row $i")))
            val root = pages.page(tree.root) as InteriorPage
            val childNo = if (last) root.children.last() else root.children.first()
            val child = pages.page(childNo) as InteriorPage
            val children = child.children.toMutableList().also { it[if (last) it.lastIndex else 0] = tree.root }
            pages.write(childNo, InteriorPage(child.keys, child.keyBytes, children))
            assertFailsWith<DbCorruptException> { entries(tree.range(pages, null, false)) }
            assertFailsWith<DbCorruptException> { entries(tree.range(pages, null, true)) }
            assertFailsWith<DbCorruptException> { tree.count(pages) }
            assertFailsWith<DbCorruptException> { tree[pages, listOf(int(if (last) 5000 else 0))] }
            if (last) assertFailsWith<DbCorruptException> { tree.lastEntryOrNull(pages) }
            assertTrue(BTree.check(pages, tree.root, cmp).problems.isNotEmpty())
        }
    }

    @Test
    fun pagesSurviveEncoding() {
        val g = PageGeometry(4096)
        val cells = listOf(
            LeafCell(listOf(int(-5)), encodeValues(listOf(int(-5))), Payload.Inline(listOf(SqlValue.TRUE, SqlValue.Null), encodeValues(listOf(SqlValue.TRUE, SqlValue.Null)))),
            LeafCell(listOf(text("é")), encodeValues(listOf(text("é"))), Payload.Overflow(123_456, 77)),
        )
        val leaf = PageCodec.decode(PageCodec.encode(LeafPage(cells), g.pageSize), 9) as LeafPage
        assertEquals(cells.map { it.key }, leaf.cells.map { it.key })
        assertEquals(listOf(SqlValue.TRUE, SqlValue.Null), (leaf.cells[0].payload as Payload.Inline).row)
        val o = leaf.cells[1].payload as Payload.Overflow
        assertEquals(123_456 to 77, o.length to o.firstPage)
        val interior = InteriorPage(listOf(listOf(int(10))), listOf(encodeValues(listOf(int(10)))), listOf(3, 4))
        val back = PageCodec.decode(PageCodec.encode(interior, g.pageSize), 2) as InteriorPage
        assertEquals(listOf(3, 4), back.children)
        assertEquals(listOf(listOf<SqlValue>(int(10))), back.keys)
        // Page 0 is the file header and can never be a child.
        val bad = PageCodec.encode(InteriorPage(listOf(listOf(int(10))), listOf(encodeValues(listOf(int(10)))), listOf(3, 4)), 512)
        bad[7] = 0; bad[8] = 0; bad[9] = 0; bad[10] = 0
        bad[0] = 0; bad[1] = 0; bad[2] = 0; bad[3] = 0
        val crc = diary.lib.zip.Crc32.of(bad, 4, bad.size - 4)
        for (i in 0 until 4) bad[i] = (crc ushr (24 - 8 * i)).toByte()
        assertFailsWith<DbCorruptException> { PageCodec.decode(bad, 2) }
    }
}
