package diary.framework.ui

/**
 * What the renderer needs from a document (PLAN.md 2.5). The browser implementation wraps the DOM;
 * [MemoryHost] is an in-memory tree for tests. Nodes are opaque to the framework.
 *
 * There is deliberately no way to set HTML or a `style` string (PLAN.md 2.5, safety): text goes in as
 * text, and styles change through classes or single CSS properties.
 */
interface Host {
    fun createElement(tag: String): Any
    fun createText(text: String): Any
    /** An invisible placeholder that marks a position (where a conditional or list part starts or ends). */
    fun createMarker(): Any
    fun setText(node: Any, text: String)
    fun setAttribute(node: Any, name: String, value: String?)
    /** DOM properties that attributes do not cover after user input: `value`, `checked`, `disabled`… */
    fun setProperty(node: Any, name: String, value: Any?)
    fun getProperty(node: Any, name: String): Any?
    fun toggleClass(node: Any, name: String, on: Boolean)
    fun setStyleProperty(node: Any, name: String, value: String?)
    fun insertBefore(parent: Any, node: Any, before: Any?)
    fun remove(node: Any)
    fun parent(node: Any): Any?
    fun nextSibling(node: Any): Any?
    /** Returns a function that removes the listener. */
    fun listen(node: Any, event: String, handler: (Event) -> Unit): () -> Unit
}

/** The part of a DOM event the framework passes on. */
interface Event {
    val type: String
    fun preventDefault()
    /** The `value` of the event's target (inputs). */
    val targetValue: String?
    /** Keyboard events: the key, else null. */
    val key: String?
        get() = null
    /** Mouse events: whether a modifier key or a non-primary button was involved (let the browser open a new tab). */
    val modified: Boolean
        get() = false
    /** Files chosen in a file input (`change`) or dropped (`drop`). */
    val files: List<FileRef>
        get() = emptyList()
}

/** A file the user chose; [native] is the browser's `File` (opaque to common code). */
class FileRef(val name: String, val size: Long, val type: String, val native: Any?)
