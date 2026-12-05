package diary.framework.ui

/*
 * Rendering by fine-grained updates (PLAN.md 2.5, decided in M3 after prototyping both this and a
 * virtual DOM; the comparison is in PLAN.md 5.8). A component is a function that runs once and
 * builds nodes; every value that can change is a function, and an effect keeps exactly the node,
 * attribute or class it feeds up to date. Lists are reconciled by key.
 */

/** Where the next node goes: under [parent], before [before] (null = at the end). */
class Ui internal constructor(
    val host: Host,
    internal val parent: Any,
    internal val before: Any?,
    /** When set, records the top-level nodes this builder adds (a list row's extent). */
    private val collect: MutableList<Any>? = null,
) {
    internal fun add(node: Any) {
        host.insertBefore(parent, node, before)
        collect?.add(node)
    }
}

/** Something applied to an element right after it is created: a class, an attribute, a listener… */
fun interface Mod {
    fun apply(ui: Ui, node: Any)
}

/** Renders [app] into [container]; dispose the returned owner to take it all down again. */
fun render(host: Host, container: Any, app: Ui.() -> Unit): Owner = createRoot { root ->
    Ui(host, container, null).app()
    root
}

// --- elements and text ---

fun Ui.el(tag: String, vararg mods: Mod, body: Ui.() -> Unit = {}): Any {
    val node = host.createElement(tag)
    for (m in mods) m.apply(this, node)
    Ui(host, node, null).body()
    add(node)
    return node
}

/** Static text. Always text, never markup (PLAN.md 2.5). */
fun Ui.text(s: String) {
    add(host.createText(s))
}

/** Text that follows [f]. */
fun Ui.text(f: () -> String) {
    var node: Any? = null
    var last = ""
    effect {
        val v = f()
        val n = node
        if (n == null) node = host.createText(v) else if (v != last) host.setText(n, v)
        last = v
    }
    add(node!!)
}

// --- modifiers ---

fun cls(vararg names: String) = Mod { ui, n -> for (c in names) ui.host.toggleClass(n, c, true) }

/** The class [name] while [on] is true. */
fun classIf(name: String, on: () -> Boolean) = Mod { ui, n -> effect { ui.host.toggleClass(n, name, on()) } }

fun attr(name: String, value: String?) = Mod { ui, n -> ui.host.setAttribute(n, name, value) }

fun attr(name: String, value: () -> String?) = Mod { ui, n ->
    var last: String? = null
    var first = true
    effect {
        val v = value()
        if (first || v != last) { ui.host.setAttribute(n, name, v); last = v; first = false }
    }
}

/**
 * A DOM property that follows [value]. It is written only when the element's current value differs,
 * so binding an input's `value` to the signal its input event sets does not reset the caret.
 */
fun prop(name: String, value: () -> Any?) = Mod { ui, n ->
    effect {
        val v = value()
        if (ui.host.getProperty(n, name) != v) ui.host.setProperty(n, name, v)
    }
}

/** A CSS property through CSSOM, never a `style` string (PLAN.md 2.5: CSP). */
fun style(name: String, value: () -> String?) = Mod { ui, n -> effect { ui.host.setStyleProperty(n, name, value()) } }

/** An event listener, removed with the component. */
fun on(event: String, handler: (Event) -> Unit) = Mod { ui, n ->
    val off = ui.host.listen(n, event, handler)
    onCleanup(off)
}

/** Lets the caller keep the element (focus, measurements). */
fun ref(receive: (Any) -> Unit) = Mod { _, n -> receive(n) }

// --- control flow ---

/**
 * A region between two markers, rebuilt by [build] whenever [selector]'s value changes (by `==`).
 * Only [selector] is tracked: what the content reads while it is built does not rebuild the region.
 * The previous content and everything it owned (effects, listeners, timers) are disposed first.
 */
fun <K> Ui.switch(selector: () -> K, build: Ui.(K) -> Unit) {
    val start = host.createMarker()
    val end = host.createMarker()
    add(start)
    add(end)
    val key = memo(selector)
    effect {
        val k = key()
        clear(host, start, end)
        // Content created here is owned by this effect, so the next run disposes it.
        untrack { Ui(host, host.parent(end)!!, end).build(k) }
    }
}

private fun clear(host: Host, start: Any, end: Any) {
    var n = host.nextSibling(start)
    while (n != null && n !== end) {
        val next = host.nextSibling(n)
        host.remove(n)
        n = next
    }
}

/** [then] while [cond] is true, else [otherwise]. Rebuilt only when the condition flips. */
fun Ui.show(cond: () -> Boolean, otherwise: (Ui.() -> Unit)? = null, then: Ui.() -> Unit) =
    switch(cond) { if (it) then() else otherwise?.invoke(this) }

/**
 * A keyed list. Each item's content is built once per key and kept while the key stays; it reads its
 * item through the function it is given, so a changed item with the same key updates in place.
 * Reordering moves only the rows that must move ([stayingInPlace]); a row is the range from its first
 * to its last top-level node, so it needs no marker nodes of its own.
 */
fun <T> Ui.each(items: () -> List<T>, key: (T) -> Any, build: Ui.(item: () -> T) -> Unit) {
    class Row(val owner: Owner, val item: Signal<T>, var first: Any? = null, var last: Any? = null)

    val start = host.createMarker()
    val end = host.createMarker()
    add(start)
    add(end)
    val owner = currentOwner()
    var keys: List<Any> = emptyList()
    var rows = HashMap<Any, Row>()

    fun forEachNode(r: Row, f: (Any) -> Unit) {
        var n: Any? = r.first
        while (n != null) {
            val next = host.nextSibling(n)
            f(n)
            if (n === r.last) break
            n = next
        }
    }

    effect {
        val list = items()
        untrack {
            val parent = host.parent(end)!!
            val oldIndex = HashMap<Any, Int>(keys.size * 2)
            keys.forEachIndexed { i, k -> oldIndex[k] = i }
            val newKeys = ArrayList<Any>(list.size)
            val next = HashMap<Any, Row>(list.size * 2)
            for (item in list) {
                val k = key(item)
                require(k !in next) { "duplicate key $k in list" }
                newKeys += k
                val existing = rows[k]
                if (existing != null) existing.item.set(item)
                next[k] = existing ?: Row(Owner(owner), signal(item))
            }
            for ((k, r) in rows) {
                if (k !in next) {
                    r.owner.dispose()
                    forEachNode(r) { host.remove(it) }
                }
            }
            val keep = stayingInPlace(IntArray(newKeys.size) { oldIndex[newKeys[it]] ?: -1 })
            var anchor: Any = end
            for (i in newKeys.indices.reversed()) {
                val r = next.getValue(newKeys[i])
                if (r.first == null) {
                    val added = ArrayList<Any>(1)
                    runWithOwner(r.owner) {
                        val sig = r.item
                        Ui(host, parent, anchor, added).build { sig() }
                    }
                    if (added.isEmpty()) host.createMarker().also { host.insertBefore(parent, it, anchor); added += it }
                    r.first = added.first()
                    r.last = added.last()
                } else if (!keep[i]) {
                    val a = anchor
                    forEachNode(r) { host.insertBefore(parent, it, a) }
                }
                anchor = r.first!!
            }
            keys = newKeys
            rows = next
        }
    }
}

// --- common elements ---

fun Ui.div(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("div", *mods, body = body)
fun Ui.span(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("span", *mods, body = body)
fun Ui.p(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("p", *mods, body = body)
fun Ui.h1(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("h1", *mods, body = body)
fun Ui.h2(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("h2", *mods, body = body)
fun Ui.button(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("button", attr("type", "button"), *mods, body = body)
fun Ui.label(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("label", *mods, body = body)
fun Ui.input(vararg mods: Mod) = el("input", *mods)
fun Ui.textarea(vararg mods: Mod) = el("textarea", *mods)
fun Ui.ul(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("ul", *mods, body = body)
fun Ui.li(vararg mods: Mod, body: Ui.() -> Unit = {}) = el("li", *mods, body = body)
