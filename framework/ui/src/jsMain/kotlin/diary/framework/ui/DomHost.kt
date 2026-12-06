package diary.framework.ui

import kotlinx.browser.document
import org.w3c.dom.Element
import org.w3c.dom.HTMLElement
import org.w3c.dom.Node
import org.w3c.dom.events.KeyboardEvent
import org.w3c.dom.events.MouseEvent

/**
 * The browser document as a [Host] (PLAN.md 1.2: the DOM API directly). Text is set as text and
 * styles through CSSOM only; there is no path to `innerHTML` or a `style` attribute string.
 */
object DomHost : Host {
    override fun createElement(tag: String): Any = document.createElement(tag)
    override fun createText(text: String): Any = document.createTextNode(text)
    override fun createMarker(): Any = document.createComment("")
    override fun setText(node: Any, text: String) { (node as Node).nodeValue = text }

    override fun setAttribute(node: Any, name: String, value: String?) {
        require(name.lowercase() != "style" && !name.lowercase().startsWith("on")) { "use style(…) and on(…), not the '$name' attribute" }
        val e = node as Element
        if (value == null) e.removeAttribute(name) else e.setAttribute(name, value)
    }

    override fun setProperty(node: Any, name: String, value: Any?) {
        require(name != "innerHTML" && name != "outerHTML") { "HTML is never set from code (PLAN.md 2.5)" }
        node.asDynamic()[name] = value
    }

    override fun getProperty(node: Any, name: String): Any? = node.asDynamic()[name]

    override fun toggleClass(node: Any, name: String, on: Boolean) {
        (node as Element).classList.toggle(name, on)
    }

    override fun setStyleProperty(node: Any, name: String, value: String?) {
        val style = (node as HTMLElement).style
        if (value == null) style.removeProperty(name) else style.setProperty(name, value)
    }

    override fun insertBefore(parent: Any, node: Any, before: Any?) {
        (parent as Node).insertBefore(node as Node, before as Node?)
    }

    override fun remove(node: Any) {
        val n = node as Node
        n.parentNode?.removeChild(n)
    }

    override fun parent(node: Any): Any? = (node as Node).parentNode
    override fun nextSibling(node: Any): Any? = (node as Node).nextSibling

    override fun listen(node: Any, event: String, handler: (Event) -> Unit): () -> Unit {
        val listener: (org.w3c.dom.events.Event) -> Unit = { e -> handler(BrowserEvent(e)) }
        (node as Node).addEventListener(event, listener)
        return { node.removeEventListener(event, listener) }
    }

    private class BrowserEvent(private val e: org.w3c.dom.events.Event) : Event {
        override val type: String get() = e.type
        override fun preventDefault() = e.preventDefault()
        override val targetValue: String? get() = e.target?.asDynamic()?.value as String?
        override val key: String? get() = (e as? KeyboardEvent)?.key
        override val modified: Boolean
            get() = (e as? MouseEvent)?.let { it.ctrlKey || it.metaKey || it.shiftKey || it.altKey || it.button.toInt() != 0 } ?: false
        override val files: List<FileRef>
            get() {
                val list = e.asDynamic().dataTransfer?.files ?: e.target?.asDynamic()?.files ?: return emptyList()
                val n = (list.length as Int?) ?: 0
                return (0 until n).map { i ->
                    val f = list.item(i)
                    FileRef(f.name as String, (f.size as Number).toLong(), f.type as String, f)
                }
            }
    }
}
