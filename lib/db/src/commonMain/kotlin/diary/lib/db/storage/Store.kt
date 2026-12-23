package diary.lib.db.storage

import diary.lib.collections.PersistentSortedMap

/*
 * Storage v1 (PLAN.md 2.3), as far as reading its files needs it (the migration to v2, and old
 * backups): the whole DB is a set of in-memory "trees" (sorted maps from a key to a row). A table is
 * a tree keyed by [rowid]; an index is a tree keyed by [indexed values…, rowid] with empty rows. The
 * file is an image of a state, and its WAL the operations of the commits after it.
 */

class Tree(
    override val id: Int,
    override val descending: List<Boolean>,
    val data: PersistentSortedMap<Key, Row>,
    override val counter: Long,
) : TreeReader {
    override val version: Any get() = data

    override fun get(key: Key): Row? = data[key]
    override fun containsKey(key: Key): Boolean = data.containsKey(key)
    override fun lastEntryOrNull(): Map.Entry<Key, Row>? = data.lastEntryOrNull()
    override fun range(locate: ((Key) -> Int)?, descending: Boolean): Iterator<Map.Entry<Key, Row>> = data.range(locate, descending)
    override fun count(): Long = data.size.toLong()
    override fun iterator(): Iterator<Map.Entry<Key, Row>> = data.iterator()

    companion object {
        fun empty(id: Int, descending: List<Boolean>) =
            Tree(id, descending, PersistentSortedMap.empty(KeyComparator(descending.toBooleanArray())), 0)
    }
}

/** One committed version of the whole DB. [seq] counts commits since the DB was created. */
class StoreState(val trees: Map<Int, Tree>, override val seq: Long) : Snapshot {
    override fun tree(id: Int): Tree = trees[id] ?: error("tree $id does not exist")

    override fun treeIds(): Set<Int> = trees.keys

    /** The trees are maps in memory: there are no pages to check. */
    override fun checkStorage(): List<String> = emptyList()

    companion object {
        /** Tree 1 always exists: the schema table (the catalog). */
        const val SCHEMA_TREE = StorageEngine.SCHEMA_TREE

        fun initial(): StoreState = StoreState(mapOf(SCHEMA_TREE to Tree.empty(SCHEMA_TREE, emptyList())), 0)
    }
}

/** The logged unit of change. Replaying a commit's operations on the previous state gives the new one. */
sealed class Op {
    data class CreateTree(val tree: Int, val descending: List<Boolean>) : Op()
    data class DropTree(val tree: Int) : Op()
    data class Put(val tree: Int, val key: Key, val row: Row) : Op()
    data class Delete(val tree: Int, val key: Key) : Op()
    data class SetCounter(val tree: Int, val value: Long) : Op()
}

/** Applies operations to a state (WAL replay). */
class StateBuilder(base: StoreState) {
    private val trees = HashMap(base.trees)
    private var seq = base.seq

    fun tree(id: Int): Tree = trees[id] ?: error("tree $id does not exist")

    fun hasTree(id: Int) = id in trees

    fun treeIds(): Set<Int> = trees.keys

    fun apply(op: Op) {
        when (op) {
            is Op.CreateTree -> {
                check(op.tree !in trees) { "tree ${op.tree} already exists" }
                trees[op.tree] = Tree.empty(op.tree, op.descending)
            }
            is Op.DropTree -> checkNotNull(trees.remove(op.tree)) { "tree ${op.tree} does not exist" }
            is Op.Put -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data.put(op.key, op.row), t.counter)
            }
            is Op.Delete -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data.remove(op.key), t.counter)
            }
            is Op.SetCounter -> {
                val t = tree(op.tree)
                trees[op.tree] = Tree(t.id, t.descending, t.data, op.value)
            }
        }
    }

    fun build(newSeq: Long = seq): StoreState = StoreState(HashMap(trees), newSeq)

    /** Restores a state captured by [build] (statement-level rollback). */
    fun reset(state: StoreState) {
        trees.clear()
        trees.putAll(state.trees)
        seq = state.seq
    }
}
