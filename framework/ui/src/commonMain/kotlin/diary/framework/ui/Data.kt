package diary.framework.ui

/*
 * Data fetching (PLAN.md 2.5): cached queries with explicit invalidation.
 *
 * There is no refetch when the window regains focus, and none in the background at all: a query
 * fetches when a component first needs data it does not have (or has had longer than the cache's
 * fresh time), and again only when it is invalidated. Background refetches of an entry being edited
 * were how the original lost text (AUTOSAVE_CONFLICT_DESIGN, problem A).
 */

/** The state of one query as a component sees it. */
class QueryState<T> internal constructor(
    val data: ReadSignal<T?>,
    val error: ReadSignal<Throwable?>,
    /** True while there is no data yet and a fetch is running. */
    val loading: ReadSignal<Boolean>,
    private val refetchFn: () -> Unit,
) {
    fun refetch() = refetchFn()
}

/**
 * The cache. Keys are lists (`listOf("entries", page)`); [invalidate] takes a prefix, so
 * `invalidate(listOf("entries"))` covers every page.
 */
class QueryClient(private val now: () -> Long, private val freshMillis: Long = 30_000) {
    private inner class Entry<T>(val key: List<Any?>, val fetch: () -> Task<T>) {
        val data = signal<T?>(null)
        val error = signal<Throwable?>(null)
        val fetching = signal(false)
        var fetchedAt = Long.MIN_VALUE
        var inFlight: Task<T>? = null
        var stale = false
        var subscribers = 0

        fun load() {
            if (inFlight != null) return // if it was marked stale meanwhile, it loads again when done
            stale = false
            batch {
                if (data.peek() == null) error.set(null) // trying again: loading, not failed
                fetching.set(true)
            }
            val t = fetch()
            inFlight = t
            t.onDone { r ->
                if (inFlight !== t) return@onDone
                inFlight = null
                batch {
                    r.onSuccess { data.set(it); error.set(null) }
                    r.onFailure { if (it !is CancelledException) error.set(it) }
                    fetching.set(false)
                }
                fetchedAt = now()
                // Invalidated during the fetch: the answer may be from before the change.
                if (stale && subscribers > 0) load()
                // A failure is not fresh: whoever needs this next tries again. Nobody retries by itself.
                else if (r.isFailure) stale = true
            }
        }

        fun needsFetch() = stale || fetchedAt == Long.MIN_VALUE || now() - fetchedAt > freshMillis
    }

    private val entries = HashMap<List<Any?>, Entry<*>>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> entry(key: List<Any?>, fetch: () -> Task<T>): Entry<T> =
        entries.getOrPut(key) { Entry(key, fetch) } as Entry<T>

    /**
     * A query whose key may change (it is read reactively): the component follows the current key's
     * entry, fetching it if needed. Requests for the same key are shared.
     */
    fun <T> query(key: () -> List<Any?>, fetch: (List<Any?>) -> Task<T>): QueryState<T> {
        val current = signal<Entry<T>?>(null)
        effect {
            val k = key()
            val e = untrack { entry(k) { fetch(k) } }
            e.subscribers++
            onCleanup { e.subscribers-- }
            current.set(e)
            untrack { if (e.needsFetch()) e.load() }
        }
        return QueryState(
            data = memo { current()?.data?.invoke() },
            error = memo { current()?.error?.invoke() },
            loading = memo { val e = current(); e != null && e.data() == null && e.fetching() },
            refetchFn = { current.peek()?.let { it.stale = true; it.load() } },
        )
    }

    /** Marks every entry whose key starts with [prefix] stale; those on screen fetch again now. */
    fun invalidate(prefix: List<Any?>) {
        for (e in entries.values.toList()) {
            if (e.key.size >= prefix.size && e.key.subList(0, prefix.size) == prefix) {
                e.stale = true
                if (e.subscribers > 0) e.load()
            }
        }
    }

    /** Forgets [key] (e.g. a deleted entry): the next component that needs it fetches from nothing. */
    fun remove(key: List<Any?>) {
        entries.remove(key)
    }

    /** Puts known data into the cache (e.g. the entry a save returned). */
    fun <T> set(key: List<Any?>, value: T) {
        val e = entries[key] ?: return
        @Suppress("UNCHECKED_CAST")
        (e as Entry<T>).data.set(value)
        e.fetchedAt = now()
        e.stale = false
    }
}

val QUERY_CLIENT = ContextKey<QueryClient>("query client")

fun queryClient(): QueryClient = inject(QUERY_CLIENT)
