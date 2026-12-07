package diary.framework.ui

import diary.lib.text.PercentEncoding

/** A path and its query parameters. */
class Location(val path: String, val query: List<Pair<String, String>>) {
    /** The first value of a query parameter, or null. */
    fun param(name: String): String? = query.firstOrNull { it.first == name }?.second

    override fun toString(): String = build(path, query)

    override fun equals(other: Any?) = other is Location && other.path == path && other.query == query
    override fun hashCode() = path.hashCode() * 31 + query.hashCode()

    companion object {
        fun parse(s: String): Location {
            val path = s.substringBefore('?').substringBefore('#')
            val q = if ('?' in s) s.substringAfter('?').substringBefore('#') else ""
            val pairs = q.split('&').filter { it.isNotEmpty() }.mapNotNull { part ->
                val k = PercentEncoding.decode(part.substringBefore('='), plusAsSpace = true) ?: return@mapNotNull null
                val v = PercentEncoding.decode(part.substringAfter('=', ""), plusAsSpace = true) ?: return@mapNotNull null
                k to v
            }
            return Location(path.ifEmpty { "/" }, pairs)
        }

        /** `path?k=v&…`, leaving out empty values. */
        fun build(path: String, query: List<Pair<String, String>>): String {
            val q = query.filter { it.second.isNotEmpty() }
            if (q.isEmpty()) return path
            return path + "?" + q.joinToString("&") { (k, v) -> PercentEncoding.encodeComponent(k) + "=" + PercentEncoding.encodeComponent(v) }
        }
    }
}

/** A screen at a path pattern such as `/:date/edit`; the page gets the decoded path parameters. */
class Route(val pattern: String, val page: Ui.(params: Map<String, String>) -> Unit) {
    internal val segments = pattern.split('/').filter { it.isNotEmpty() }

    internal fun match(path: String): Map<String, String>? {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.size != segments.size) return null
        val params = HashMap<String, String>()
        for ((i, seg) in segments.withIndex()) {
            val part = PercentEncoding.decode(parts[i]) ?: return null
            if (seg.startsWith(":")) params[seg.substring(1)] = part else if (seg != part) return null
        }
        return params
    }
}

/**
 * Client-side routing on the History API (PLAN.md 2.5). The current [location] is a signal: pages
 * read query parameters through it and update in place; a page is rebuilt only when the route or its
 * path parameters change. Leaving can be guarded (unsaved changes): navigation, the back button and
 * closing the tab all ask first.
 */
class Router(
    private val navigation: Navigation,
    private val dialogs: Dialogs,
    private val routes: List<Route>,
) {
    private val current = signal(Location.parse(navigation.location))
    private val guards = ArrayList<() -> String?>()

    val location: ReadSignal<Location> get() = current

    init {
        navigation.onPop { to ->
            if (mayLeave()) {
                current.set(Location.parse(to))
            } else {
                // The browser already moved; put the page we stay on back on top of history.
                navigation.push(current.peek().toString())
            }
        }
        navigation.warnBeforeUnload { guards.any { it() != null } }
    }

    /** A query parameter of the current location; reading it subscribes. */
    fun query(name: String): String? = current().param(name)

    fun navigate(to: String, replace: Boolean = false) {
        val loc = Location.parse(to)
        if (loc == current.peek()) return
        if (!mayLeave()) return
        if (replace) navigation.replace(to) else navigation.push(to)
        current.set(loc)
    }

    fun back() = navigation.back()

    /**
     * While the current component lives, [check] is asked before leaving; a non-null message is shown
     * in a confirmation, and leaving happens only if the user agrees.
     */
    fun guardLeave(check: () -> String?) {
        guards += check
        onCleanup { guards.remove(check) }
    }

    /** Asks the current page's guards (with a confirmation when one objects): may the page go away? */
    fun mayLeave(): Boolean {
        val message = guards.firstNotNullOfOrNull { it() } ?: return true
        return dialogs.confirm(message)
    }

    internal fun match(path: String): Pair<Route, Map<String, String>>? =
        routes.firstNotNullOfOrNull { r -> r.match(path)?.let { r to it } }
}

val ROUTER = ContextKey<Router>("router")

fun router(): Router = inject(ROUTER)

/**
 * Shows the page of the current route, or [notFound]. A page that throws while it is built is
 * replaced by [error] instead of leaving a half-built screen.
 */
fun Ui.routes(router: Router, notFound: Ui.() -> Unit, error: Ui.(Throwable) -> Unit) {
    provide(ROUTER, router)
    switch({ router.location().path.let { p -> router.match(p) } }) { m ->
        errorBoundary(error) { if (m == null) notFound() else m.first.page(this, m.second) }
    }
}

/** Shows [fallback] instead of [content] if building [content] throws. */
fun Ui.errorBoundary(fallback: Ui.(Throwable) -> Unit, content: Ui.() -> Unit) {
    val failure = signal<Throwable?>(null)
    switch({ failure() }) { e ->
        if (e != null) fallback(e) else try {
            content()
        } catch (t: Throwable) {
            failure.set(t)
        }
    }
}

/**
 * An in-app link: a real `<a href>` (so it can be opened in a new tab), handled by the router on a
 * plain click.
 */
fun Ui.link(to: String, vararg mods: Mod, body: Ui.() -> Unit) {
    val r = router()
    el("a", attr("href", to), on("click") { e -> if (!e.modified) { e.preventDefault(); r.navigate(to) } }, *mods, body = body)
}

/** The URL if it is `http:` or `https:` (PLAN.md 2.5: URL attributes allow nothing else), else null. */
fun safeHttpUrl(url: String): String? {
    val lower = url.trim().lowercase()
    return if (lower.startsWith("http://") || lower.startsWith("https://")) url.trim() else null
}

/** A link to another site, opened in a new tab without access to this one. Unsafe URLs become plain text. */
fun Ui.externalLink(url: String, vararg mods: Mod) {
    val safe = safeHttpUrl(url)
    if (safe == null) { text(url); return }
    el("a", attr("href", safe), attr("target", "_blank"), attr("rel", "noopener noreferrer"), *mods) { text(url) }
}
