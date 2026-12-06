package diary.framework.ui

/**
 * An in-memory document for tests (PLAN.md 2.5: render and operate components without a DOM). It
 * also counts operations, which the renderer prototypes were compared by.
 */
class MemoryHost : Host {
    /** Nodes are linked like the DOM's, so sibling operations cost O(1) as they do in a browser. */
    sealed class Node {
        var parent: Element? = null
        internal var prev: Node? = null
        internal var next: Node? = null
    }

    class Text(var text: String) : Node()
    class Marker : Node()

    class Element(val tag: String) : Node() {
        internal var firstChild: Node? = null
        internal var lastChild: Node? = null

        /** The child nodes in order (a copy). */
        val children: List<Node>
            get() = buildList { var c = firstChild; while (c != null) { add(c); c = c.next } }
        val attributes = LinkedHashMap<String, String>()
        val properties = HashMap<String, Any?>()
        val classes = LinkedHashSet<String>()
        val styles = LinkedHashMap<String, String>()
        internal val listeners = HashMap<String, MutableList<(Event) -> Unit>>()

        /** Text content of the subtree, as `textContent` would give. */
        val text: String get() = buildString { appendText(this@Element, this) }

        private fun appendText(n: Node, sb: StringBuilder) {
            when (n) {
                is Text -> sb.append(n.text)
                is Element -> n.children.forEach { appendText(it, sb) }
                is Marker -> Unit
            }
        }

        /** Elements of the subtree (this one included) in document order. */
        fun all(): List<Element> = buildList {
            fun walk(e: Element) { add(e); e.children.filterIsInstance<Element>().forEach { walk(it) } }
            walk(this@Element)
        }

        /** Very small selector: `tag`, `.class`, `#id`, `[attr=value]`, or `tag.class`. */
        fun find(selector: String): List<Element> = all().filter { it.matches(selector) }

        fun first(selector: String): Element = find(selector).firstOrNull() ?: throw AssertionError("no element matches '$selector' in:\n${dump()}")

        fun matches(selector: String): Boolean {
            var rest = selector
            val open = rest.indexOf('[')
            if (open >= 0) {
                val close = rest.indexOf(']', open)
                val inner = rest.substring(open + 1, close)
                val name = inner.substringBefore('=')
                val value = inner.substringAfter('=', "")
                if (attributes[name] != value) return false
                rest = rest.removeRange(open, close + 1)
            }
            // Split "tag.a.b#id" into "tag", ".a", ".b", "#id".
            val parts = ArrayList<String>()
            var start = 0
            for (i in 1..rest.length) {
                if (i == rest.length || rest[i] == '.' || rest[i] == '#') {
                    if (i > start) parts += rest.substring(start, i)
                    start = i
                }
            }
            return parts.all { p ->
                when {
                    p.startsWith(".") -> p.substring(1) in classes
                    p.startsWith("#") -> attributes["id"] == p.substring(1)
                    else -> tag == p
                }
            }
        }

        /** Dispatches an event to this element's listeners and those of its ancestors (bubbling). */
        fun dispatch(e: Event) {
            var n: Element? = this
            while (n != null) {
                n.listeners[e.type]?.toList()?.forEach { it(e) }
                n = n.parent
            }
        }

        fun dump(indent: String = ""): String = buildString {
            append(indent).append('<').append(tag)
            for ((k, v) in attributes) append(' ').append(k).append("=\"").append(v).append('"')
            if (classes.isNotEmpty()) append(" class=\"").append(classes.joinToString(" ")).append('"')
            append(">\n")
            for (c in children) when (c) {
                is Text -> append(indent).append("  \"").append(c.text).append("\"\n")
                is Element -> append(c.dump("$indent  "))
                is Marker -> Unit
            }
        }
    }

    /** Operation counts (for comparing renderers and asserting that updates stay small). */
    var operations = 0
        private set

    fun resetCounts() { operations = 0 }

    override fun createElement(tag: String): Any { operations++; return Element(tag) }
    override fun createText(text: String): Any { operations++; return Text(text) }
    override fun createMarker(): Any { operations++; return Marker() }

    override fun setText(node: Any, text: String) { operations++; (node as Text).text = text }

    override fun setAttribute(node: Any, name: String, value: String?) {
        operations++
        val e = node as Element
        if (value == null) e.attributes.remove(name) else e.attributes[name] = value
    }

    override fun setProperty(node: Any, name: String, value: Any?) { operations++; (node as Element).properties[name] = value }
    override fun getProperty(node: Any, name: String): Any? = (node as Element).properties[name]

    override fun toggleClass(node: Any, name: String, on: Boolean) {
        operations++
        val e = node as Element
        if (on) e.classes += name else e.classes -= name
    }

    override fun setStyleProperty(node: Any, name: String, value: String?) {
        operations++
        val e = node as Element
        if (value == null) e.styles.remove(name) else e.styles[name] = value
    }

    private fun unlink(n: Node) {
        val p = n.parent ?: return
        if (n.prev == null) p.firstChild = n.next else n.prev!!.next = n.next
        if (n.next == null) p.lastChild = n.prev else n.next!!.prev = n.prev
        n.prev = null
        n.next = null
        n.parent = null
    }

    override fun insertBefore(parent: Any, node: Any, before: Any?) {
        operations++
        val p = parent as Element
        val n = node as Node
        val b = before as Node?
        require(b == null || b.parent === p) { "reference node is not a child" }
        if (n === b) return
        unlink(n)
        n.parent = p
        if (b == null) {
            n.prev = p.lastChild
            if (p.lastChild == null) p.firstChild = n else p.lastChild!!.next = n
            p.lastChild = n
        } else {
            n.next = b
            n.prev = b.prev
            if (b.prev == null) p.firstChild = n else b.prev!!.next = n
            b.prev = n
        }
    }

    override fun remove(node: Any) {
        operations++
        unlink(node as Node)
    }

    override fun parent(node: Any): Any? = (node as Node).parent

    override fun nextSibling(node: Any): Any? = (node as Node).next

    override fun listen(node: Any, event: String, handler: (Event) -> Unit): () -> Unit {
        val list = (node as Element).listeners.getOrPut(event) { ArrayList() }
        list += handler
        return { list.remove(handler) }
    }
}

/** An event for tests. */
class TestEvent(
    override val type: String,
    override val targetValue: String? = null,
    override val key: String? = null,
    override val files: List<FileRef> = emptyList(),
) : Event {
    var defaultPrevented = false
        private set

    override fun preventDefault() { defaultPrevented = true }
}
