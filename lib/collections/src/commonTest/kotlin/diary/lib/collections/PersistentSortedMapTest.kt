package diary.lib.collections

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PersistentSortedMapTest {
    private fun keys(it: Iterator<Map.Entry<Int, String>>): List<Int> = it.asSequence().map { e -> e.key }.toList()

    @Test
    fun basicOperations() {
        val m0 = PersistentSortedMap.empty<Int, String>()
        val m1 = m0.put(5, "five").put(1, "one").put(9, "nine")
        assertEquals(3, m1.size)
        assertEquals("one", m1[1])
        assertNull(m1[2])
        assertEquals(listOf(1, 5, 9), m1.map { it.key })
        assertEquals(listOf(9, 5, 1), keys(m1.descendingIterator()))
        assertEquals(1, m1.firstEntryOrNull()!!.key)
        assertEquals(9, m1.lastEntryOrNull()!!.key)
        assertTrue(m0.isEmpty())
        assertNull(m0.firstEntryOrNull())
    }

    @Test
    fun oldVersionsStayUnchanged() {
        val m1 = PersistentSortedMap.empty<Int, String>().put(1, "a").put(2, "b")
        val m2 = m1.put(2, "B").remove(1).put(3, "c")
        assertEquals("b", m1[2])
        assertEquals(listOf(1, 2), m1.map { it.key })
        assertEquals(listOf(2, 3), m2.map { it.key })
        assertEquals("B", m2[2])
    }

    @Test
    fun noOpUpdatesReturnTheSameMap() {
        val v = "x"
        val m = PersistentSortedMap.empty<Int, String>().put(1, v)
        assertSame(m, m.put(1, v))
        assertSame(m, m.remove(2))
    }

    @Test
    fun subMapAndRanges() {
        var m = PersistentSortedMap.empty<Int, String>()
        for (i in 0 until 100 step 2) m = m.put(i, "v$i")
        assertEquals(listOf(10, 12, 14), keys(m.subMap(9, 15)))
        assertEquals(listOf(14, 12, 10), keys(m.subMap(9, 15, descending = true)))
        assertEquals(listOf(10, 12, 14), keys(m.subMap(10, 14)))
        assertEquals(listOf(96, 98), keys(m.subMap(95, null)))
        assertEquals(listOf(0, 2), keys(m.subMap(null, 3)))
        assertEquals(emptyList(), keys(m.subMap(11, 11)))
        assertEquals(emptyList(), keys(m.subMap(200, null)))
        assertEquals(emptyList(), keys(m.subMap(null, -1, descending = true)))
    }

    /** Random operations against a plain sorted list; checks contents, ranges and the AVL invariants. */
    @Test
    fun randomOperationsMatchAModel() {
        val rnd = Random(42)
        repeat(20) { round ->
            var m = PersistentSortedMap.empty<Int, String>()
            val model = HashMap<Int, String>()
            val history = ArrayList<Pair<PersistentSortedMap<Int, String>, Map<Int, String>>>()
            repeat(300) {
                val k = rnd.nextInt(0, 200)
                if (rnd.nextInt(3) == 0) {
                    m = m.remove(k); model.remove(k)
                } else {
                    val v = "r$round-$it"
                    m = m.put(k, v); model[k] = v
                }
                if (it % 50 == 0) history += m to HashMap(model)
            }
            m.checkInvariants()
            val sorted = model.keys.sorted()
            assertEquals(sorted, m.map { it.key })
            assertEquals(sorted.map { model[it] }, m.map { it.value })
            assertEquals(model.size, m.size)
            repeat(30) {
                val a = rnd.nextInt(-10, 210)
                val b = rnd.nextInt(-10, 210)
                val expected = sorted.filter { it in a..b }
                assertEquals(expected, keys(m.subMap(a, b)))
                assertEquals(expected.reversed(), keys(m.subMap(a, b, descending = true)))
            }
            // Earlier versions are snapshots.
            for ((old, snapshot) in history) {
                assertEquals(snapshot.keys.sorted(), old.map { it.key })
                old.checkInvariants()
            }
        }
    }

    @Test
    fun sequentialInsertsStayBalanced() {
        var m = PersistentSortedMap.empty<Int, Int>()
        for (i in 0 until 5000) m = m.put(i, i)
        m.checkInvariants()
        for (i in 0 until 5000 step 3) m = m.remove(i)
        m.checkInvariants()
        assertEquals(3333, m.size)
    }
}
