package diary.framework.ui

/**
 * For keyed list updates: given, for each item of the new order, its index in the old order (or -1
 * for a new item), marks the items that can stay where they are — a longest increasing subsequence
 * of the old indexes. Every other item is moved or created, so a swap costs two moves, not a pass
 * over everything in between. O(n log n).
 */
internal fun stayingInPlace(oldIndex: IntArray): BooleanArray {
    val n = oldIndex.size
    val keep = BooleanArray(n)
    // tails[k] = position (in oldIndex) of the smallest tail of an increasing run of length k+1.
    val tails = IntArray(n)
    val prev = IntArray(n) { -1 }
    var len = 0
    for (i in 0 until n) {
        val v = oldIndex[i]
        if (v < 0) continue
        var lo = 0
        var hi = len
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (oldIndex[tails[mid]] < v) lo = mid + 1 else hi = mid
        }
        if (lo > 0) prev[i] = tails[lo - 1]
        tails[lo] = i
        if (lo == len) len++
    }
    var k = if (len > 0) tails[len - 1] else -1
    while (k >= 0) { keep[k] = true; k = prev[k] }
    return keep
}
