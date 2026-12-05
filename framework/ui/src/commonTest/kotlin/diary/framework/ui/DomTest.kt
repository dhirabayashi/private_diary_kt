package diary.framework.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The renderer (PLAN.md 2.5): correct documents, and updates that touch only what changed. The
 * operation counts are the ones the renderer was chosen by (PLAN.md 5.8).
 */
class DomTest {
    data class Item(val id: Int, val text: String)

    private val host = MemoryHost()
    private val root = MemoryHost.Element("body")

    private fun texts() = root.find("li").map { it.text }

    @Test
    fun textAndAttributesFollowSignals() {
        val name = signal("a")
        render(host, root) {
            p(cls("x"), classIf("on") { name() == "b" }, attr("title") { "t-" + name() }) { text { "hello " + name() } }
        }
        val p = root.first("p")
        assertEquals("hello a", p.text)
        assertEquals("t-a", p.attributes["title"])
        host.resetCounts()
        name.set("b")
        assertEquals("hello b", p.text)
        assertTrue("on" in p.classes)
        assertEquals(3, host.operations, "text, class and attribute: one operation each")
    }

    @Test
    fun propertiesAreWrittenOnlyWhenTheElementDiffers() {
        val v = signal("")
        render(host, root) { textarea(prop("value") { v() }, on("input") { e -> v.set(e.targetValue ?: "") }) }
        val ta = root.first("textarea")
        host.resetCounts()
        ta.properties["value"] = "abc" // typed by the user
        ta.dispatch(TestEvent("input", targetValue = "abc"))
        assertEquals(0, host.operations, "the value already matches; writing it would move the caret")
        v.set("reset")
        assertEquals("reset", ta.properties["value"])
    }

    @Test
    fun showRebuildsOnlyWhenTheConditionFlips() {
        val n = signal(0)
        var builds = 0
        val cleaned = ArrayList<Int>()
        render(host, root) {
            show({ n() > 0 }, otherwise = { p { text("none") } }) {
                builds++
                val b = builds
                onCleanup { cleaned += b }
                p { text { "n=" + n() } }
            }
        }
        assertEquals("none", root.text)
        n.set(1); n.set(2); n.set(3)
        assertEquals("n=3", root.text)
        assertEquals(1, builds)
        n.set(0)
        assertEquals("none", root.text)
        assertEquals(listOf(1), cleaned, "the branch's cleanups ran when it left")
    }

    @Test
    fun keyedListsKeepMoveAndDispose() {
        val items = signal((1..5).map { Item(it, "t$it") })
        val disposed = ArrayList<Int>()
        render(host, root) {
            ul {
                each({ items() }, key = { it.id }) { item ->
                    val id = item().id
                    onCleanup { disposed += id }
                    li { text { item().text } }
                }
            }
        }
        val third = root.find("li")[2]
        assertEquals(listOf("t1", "t2", "t3", "t4", "t5"), texts())

        host.resetCounts()
        items.update { l -> l.map { if (it.id == 3) it.copy(text = "changed") else it } }
        assertEquals(1, host.operations, "a changed item updates its text node only")
        assertTrue(third === root.find("li")[2], "the row was kept")

        host.resetCounts()
        items.update { l -> listOf(l[4], l[1], l[2], l[3], l[0]) }
        assertEquals(listOf("t5", "t2", "changed", "t4", "t1"), texts())
        assertEquals(2, host.operations, "a swap moves two rows")

        items.update { l -> l.filter { it.id != 2 } + Item(9, "t9") }
        assertEquals(listOf("t5", "changed", "t4", "t1", "t9"), texts())
        assertEquals(listOf(2), disposed)

        items.set(emptyList())
        assertEquals(emptyList(), texts())
        assertEquals(setOf(1, 2, 3, 4, 5, 9), disposed.toSet())
    }

    @Test
    fun randomListUpdatesMatchAModel() {
        val rnd = kotlin.random.Random(7)
        val items = signal(emptyList<Item>())
        render(host, root) { ul { each({ items() }, key = { it.id }) { item -> li { text { item().text } } } } }
        repeat(300) { step ->
            val next = items.peek().toMutableList()
            repeat(rnd.nextInt(4)) {
                when (rnd.nextInt(4)) {
                    0 -> next.add(rnd.nextInt(next.size + 1), Item(1000 + step * 10 + it, "n$step"))
                    1 -> if (next.isNotEmpty()) next.removeAt(rnd.nextInt(next.size))
                    2 -> if (next.size > 1) { val a = rnd.nextInt(next.size); val b = rnd.nextInt(next.size); val t = next[a]; next[a] = next[b]; next[b] = t }
                    else -> if (next.isNotEmpty()) { val i = rnd.nextInt(next.size); next[i] = next[i].copy(text = "u$step") }
                }
            }
            items.set(next)
            assertEquals(next.map { it.text }, texts(), "step $step")
        }
    }

    @Test
    fun listenersAreRemovedWithTheComponent() {
        var clicks = 0
        val visible = signal(true)
        render(host, root) { show({ visible() }) { button(on("click") { clicks++ }) { text("b") } } }
        val b = root.first("button")
        b.dispatch(TestEvent("click"))
        visible.set(false)
        b.dispatch(TestEvent("click"))
        assertEquals(1, clicks)
    }

    @Test
    fun typingCostsOneOperationPerKeystroke() {
        val body = signal("")
        render(host, root) {
            textarea(prop("value") { body() }, on("input") { e -> body.set(e.targetValue ?: "") })
            p { text { "${body().length} 文字" } }
        }
        val ta = root.first("textarea")
        host.resetCounts()
        var t = ""
        repeat(100) {
            t += "あ"
            ta.properties["value"] = t
            ta.dispatch(TestEvent("input", targetValue = t))
        }
        assertEquals(100, host.operations)
        assertEquals("100 文字", root.first("p").text)
    }
}
