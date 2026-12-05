package diary.framework.web

import diary.lib.http.HttpResponse
import diary.lib.text.PercentEncoding

typealias Handler = Call.() -> HttpResponse

class RouteConflictException(message: String) : Exception(message)

internal class Endpoint(val method: String, val pattern: String, val options: RouteOptions, val handler: Handler)

/** A node of the route tree: one path segment. */
internal class RouteNode {
    val statics = LinkedHashMap<String, RouteNode>()
    var param: Pair<String, RouteNode>? = null
    var wildcard: Pair<String, RouteNode>? = null
    val endpoints = LinkedHashMap<String, Endpoint>()

    fun add(segments: List<String>, endpoint: Endpoint) {
        if (segments.isEmpty()) {
            if (endpoint.method in endpoints) {
                throw RouteConflictException("duplicate route: ${endpoint.method} ${endpoint.pattern}")
            }
            endpoints[endpoint.method] = endpoint
            return
        }
        val seg = segments[0]
        val rest = segments.drop(1)
        when {
            seg.startsWith("{...") || seg == "*" -> {
                if (rest.isNotEmpty()) throw RouteConflictException("wildcard must be the last segment: ${endpoint.pattern}")
                val name = if (seg == "*") "*" else seg.removePrefix("{...").removeSuffix("}")
                val w = wildcard
                if (w != null && w.first != name) throw RouteConflictException("conflicting wildcard names {${w.first}} and {$name} in ${endpoint.pattern}")
                val node = w?.second ?: RouteNode().also { wildcard = name to it }
                node.add(emptyList(), endpoint)
            }
            seg.startsWith("{") && seg.endsWith("}") -> {
                val name = seg.substring(1, seg.length - 1)
                require(name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '_' }) { "bad parameter name in ${endpoint.pattern}" }
                val p = param
                if (p != null && p.first != name) throw RouteConflictException("conflicting parameter names {${p.first}} and {$name} in ${endpoint.pattern}")
                val node = p?.second ?: RouteNode().also { param = name to it }
                node.add(rest, endpoint)
            }
            else -> {
                require('{' !in seg && '}' !in seg) { "bad segment '$seg' in ${endpoint.pattern}" }
                statics.getOrPut(seg) { RouteNode() }.add(rest, endpoint)
            }
        }
    }

    /** Finds the node for [segments] (decoded), filling [params]. Static beats parameter beats wildcard. */
    fun match(segments: List<String>, i: Int, params: MutableMap<String, String>): RouteNode? {
        if (i == segments.size) return if (endpoints.isNotEmpty()) this else null
        val seg = segments[i]
        statics[seg]?.match(segments, i + 1, params)?.let { return it }
        param?.let { (name, node) ->
            if (seg.isNotEmpty()) {
                node.match(segments, i + 1, params)?.let { params[name] = seg; return it }
            }
        }
        wildcard?.let { (name, node) ->
            params[name] = segments.subList(i, segments.size).joinToString("/")
            return node
        }
        return null
    }
}

sealed interface RouteMatch {
    class Found internal constructor(internal val endpoint: Endpoint, val params: Map<String, String>) : RouteMatch
    class MethodNotAllowed(val allowed: List<String>) : RouteMatch
    data object NotFound : RouteMatch
}

/** [autoHead]: a GET route also answers HEAD (the HTTP server sends no body for HEAD). */
class Router internal constructor(private val root: RouteNode, private val autoHead: Boolean = true) {
    /** Matches a raw path. Each segment is percent-decoded on its own, so `%2F` never splits a segment. */
    fun match(method: String, rawPath: String): RouteMatch {
        val raw = rawPath.split('/').drop(1)
        val segments = raw.map { PercentEncoding.decode(it) ?: return RouteMatch.NotFound }
        val params = HashMap<String, String>()
        val node = root.match(segments, 0, params) ?: return RouteMatch.NotFound
        val ep = node.endpoints[method] ?: if (method == "HEAD" && autoHead) node.endpoints["GET"] else null
        if (ep != null) return RouteMatch.Found(ep, params)
        val allowed = node.endpoints.keys.toMutableList()
        if (autoHead && "GET" in allowed && "HEAD" !in allowed) allowed += "HEAD"
        return RouteMatch.MethodNotAllowed(allowed)
    }
}

/** Routing DSL: `route("/api/entries") { get { … }; route("/{date}") { put { … } } }`. */
class RouteBuilder internal constructor(private val prefix: String, private val root: RouteNode, private val defaults: RouteOptions) {
    fun route(path: String, options: RouteOptions = defaults, block: RouteBuilder.() -> Unit) {
        RouteBuilder(join(prefix, path), root, options).block()
    }

    fun handle(method: String, path: String = "", options: RouteOptions = defaults, handler: Handler) {
        val pattern = join(prefix, path).ifEmpty { "/" }
        require(pattern.startsWith("/")) { "route must start with '/': $pattern" }
        root.add(pattern.split('/').drop(1), Endpoint(method, pattern, options, handler))
    }

    fun get(path: String = "", options: RouteOptions = defaults, handler: Handler) = handle("GET", path, options, handler)
    fun post(path: String = "", options: RouteOptions = defaults, handler: Handler) = handle("POST", path, options, handler)
    fun put(path: String = "", options: RouteOptions = defaults, handler: Handler) = handle("PUT", path, options, handler)
    fun patch(path: String = "", options: RouteOptions = defaults, handler: Handler) = handle("PATCH", path, options, handler)
    fun delete(path: String = "", options: RouteOptions = defaults, handler: Handler) = handle("DELETE", path, options, handler)

    private fun join(a: String, b: String): String = when {
        b.isEmpty() -> a
        a.isEmpty() -> b
        else -> a.trimEnd('/') + "/" + b.trimStart('/')
    }
}
