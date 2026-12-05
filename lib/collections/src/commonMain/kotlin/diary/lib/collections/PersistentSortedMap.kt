package diary.lib.collections

/**
 * An immutable sorted map (PLAN.md 2.3). Every update returns a new map that shares all untouched
 * nodes with the old one, so holding on to a map is a consistent snapshot: the DB's readers keep the
 * root they started with while a writer builds the next version.
 *
 * The tree is an AVL tree (height difference of at most one), so lookups and updates are O(log n).
 * Kotlin's common stdlib has no sorted map, and the JDK's TreeMap is mutable (PLAN.md 0.2).
 */
class PersistentSortedMap<K, V> private constructor(
    private val root: Node<K, V>?,
    val comparator: Comparator<in K>,
) : Iterable<Map.Entry<K, V>> {

    val size: Int get() = root?.size ?: 0

    fun isEmpty(): Boolean = root == null

    operator fun get(key: K): V? {
        var n = root
        while (n != null) {
            val c = comparator.compare(key, n.key)
            n = when {
                c < 0 -> n.left
                c > 0 -> n.right
                else -> return n.value
            }
        }
        return null
    }

    fun containsKey(key: K): Boolean {
        var n = root
        while (n != null) {
            val c = comparator.compare(key, n.key)
            n = when {
                c < 0 -> n.left
                c > 0 -> n.right
                else -> return true
            }
        }
        return false
    }

    /** Returns a map with [key] bound to [value]. Returns this map if nothing changes. */
    fun put(key: K, value: V): PersistentSortedMap<K, V> {
        val r = insert(root, key, value)
        return if (r === root) this else PersistentSortedMap(r, comparator)
    }

    /** Returns a map without [key]. Returns this map if the key is absent. */
    fun remove(key: K): PersistentSortedMap<K, V> {
        val r = delete(root, key)
        return if (r === root) this else PersistentSortedMap(r, comparator)
    }

    fun firstEntryOrNull(): Map.Entry<K, V>? {
        var n = root ?: return null
        while (true) n = n.left ?: return n
    }

    fun lastEntryOrNull(): Map.Entry<K, V>? {
        var n = root ?: return null
        while (true) n = n.right ?: return n
    }

    /** All entries in ascending key order. */
    override fun iterator(): Iterator<Map.Entry<K, V>> = range(null, descending = false)

    fun descendingIterator(): Iterator<Map.Entry<K, V>> = range(null, descending = true)

    /**
     * Entries in one contiguous key range. [locate] tells where a key lies relative to the range:
     * negative if it sorts before the range, zero if it is inside, positive if it sorts after. It must
     * be consistent with [comparator] (the keys inside the range must be contiguous). `null` means
     * every key.
     *
     * Iteration walks down to the start of the range once, then moves through the tree with a stack,
     * so stopping early (LIMIT) costs nothing for the rest of the range.
     */
    fun range(locate: ((K) -> Int)?, descending: Boolean): Iterator<Map.Entry<K, V>> =
        RangeIterator(root, locate, descending)

    /** Entries with `from <= key <= to` (either side open when null), using [comparator]. */
    fun subMap(from: K?, to: K?, descending: Boolean = false): Iterator<Map.Entry<K, V>> =
        range({ k ->
            when {
                from != null && comparator.compare(k, from) < 0 -> -1
                to != null && comparator.compare(k, to) > 0 -> 1
                else -> 0
            }
        }, descending)

    /** Checks the AVL and ordering invariants; for tests. */
    fun checkInvariants() {
        fun walk(n: Node<K, V>?, lo: K?, hi: K?): Int {
            if (n == null) return 0
            check(lo == null || comparator.compare(lo, n.key) < 0) { "order violated at ${n.key}" }
            check(hi == null || comparator.compare(n.key, hi) < 0) { "order violated at ${n.key}" }
            val lh = walk(n.left, lo, n.key)
            val rh = walk(n.right, n.key, hi)
            check(kotlin.math.abs(lh - rh) <= 1) { "unbalanced at ${n.key}" }
            check(n.height == maxOf(lh, rh) + 1) { "wrong height at ${n.key}" }
            check(n.size == 1 + (n.left?.size ?: 0) + (n.right?.size ?: 0)) { "wrong size at ${n.key}" }
            return n.height
        }
        walk(root, null, null)
    }

    override fun toString(): String = joinToString(", ", "{", "}") { "${it.key}=${it.value}" }

    private class Node<K, V>(
        override val key: K,
        override val value: V,
        val left: Node<K, V>?,
        val right: Node<K, V>?,
    ) : Map.Entry<K, V> {
        val height: Int = maxOf(left.h, right.h) + 1
        val size: Int = 1 + (left?.size ?: 0) + (right?.size ?: 0)
        override fun toString(): String = "$key=$value"
    }

    private fun insert(n: Node<K, V>?, key: K, value: V): Node<K, V> {
        if (n == null) return Node(key, value, null, null)
        val c = comparator.compare(key, n.key)
        return when {
            c < 0 -> {
                val l = insert(n.left, key, value)
                if (l === n.left) n else balance(n.key, n.value, l, n.right)
            }
            c > 0 -> {
                val r = insert(n.right, key, value)
                if (r === n.right) n else balance(n.key, n.value, n.left, r)
            }
            // Keep the stored key (equal by the comparator); replace the value unless it is the same object.
            value === n.value -> n
            else -> Node(n.key, value, n.left, n.right)
        }
    }

    private fun delete(n: Node<K, V>?, key: K): Node<K, V>? {
        if (n == null) return null
        val c = comparator.compare(key, n.key)
        return when {
            c < 0 -> {
                val l = delete(n.left, key)
                if (l === n.left) n else balance(n.key, n.value, l, n.right)
            }
            c > 0 -> {
                val r = delete(n.right, key)
                if (r === n.right) n else balance(n.key, n.value, n.left, r)
            }
            n.left == null -> n.right
            n.right == null -> n.left
            else -> {
                var m: Node<K, V> = n.right
                while (true) m = m.left ?: break
                balance(m.key, m.value, n.left, removeMin(n.right))
            }
        }
    }

    private fun removeMin(n: Node<K, V>): Node<K, V>? {
        val l = n.left ?: return n.right
        return balance(n.key, n.value, removeMin(l), n.right)
    }

    private class RangeIterator<K, V>(
        root: Node<K, V>?,
        private val locate: ((K) -> Int)?,
        private val descending: Boolean,
    ) : Iterator<Map.Entry<K, V>> {
        // Nodes still to visit, nearest on top. A node on the stack has its "behind" subtree already handled.
        private val stack = ArrayList<Node<K, V>>()
        private var nextNode: Node<K, V>? = null

        init {
            // Walk down to the first node in range, pushing every node that is in range or after it.
            var n = root
            while (n != null) {
                val pos = locate?.invoke(n.key) ?: 0
                val before = if (descending) pos > 0 else pos < 0
                n = if (before) {
                    if (descending) n.left else n.right
                } else {
                    stack.add(n)
                    if (descending) n.right else n.left
                }
            }
            advance()
        }

        private fun advance() {
            if (stack.isEmpty()) { nextNode = null; return }
            val n = stack.removeAt(stack.lastIndex)
            val pos = locate?.invoke(n.key) ?: 0
            val inRange = pos == 0
            if (!inRange) { stack.clear(); nextNode = null; return }
            var c = if (descending) n.left else n.right
            while (c != null) {
                stack.add(c)
                c = if (descending) c.right else c.left
            }
            nextNode = n
        }

        override fun hasNext(): Boolean = nextNode != null

        override fun next(): Map.Entry<K, V> {
            val n = nextNode ?: throw NoSuchElementException()
            advance()
            return n
        }
    }

    companion object {
        fun <K, V> empty(comparator: Comparator<in K>): PersistentSortedMap<K, V> = PersistentSortedMap(null, comparator)

        fun <K : Comparable<K>, V> empty(): PersistentSortedMap<K, V> = PersistentSortedMap(null, naturalOrder<K>())

        private val Node<*, *>?.h: Int get() = this?.height ?: 0

        private fun <K, V> balance(key: K, value: V, l: Node<K, V>?, r: Node<K, V>?): Node<K, V> {
            val lh = l.h
            val rh = r.h
            if (lh > rh + 1) {
                l!!
                return if (l.left.h >= l.right.h) {
                    Node(l.key, l.value, l.left, Node(key, value, l.right, r))
                } else {
                    val lr = l.right!!
                    Node(lr.key, lr.value, Node(l.key, l.value, l.left, lr.left), Node(key, value, lr.right, r))
                }
            }
            if (rh > lh + 1) {
                r!!
                return if (r.right.h >= r.left.h) {
                    Node(r.key, r.value, Node(key, value, l, r.left), r.right)
                } else {
                    val rl = r.left!!
                    Node(rl.key, rl.value, Node(key, value, l, rl.left), Node(r.key, r.value, rl.right, r.right))
                }
            }
            return Node(key, value, l, r)
        }
    }
}
