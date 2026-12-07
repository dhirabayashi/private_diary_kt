package diary.framework.web

import diary.lib.http.Headers
import diary.lib.http.HttpRequest
import diary.lib.text.PercentEncoding

/** Typed key for per-call data shared between plugins and handlers. */
class AttributeKey<T : Any>(val name: String) {
    override fun toString() = name
}

class Attributes {
    private val map = HashMap<AttributeKey<*>, Any>()

    @Suppress("UNCHECKED_CAST")
    operator fun <T : Any> get(key: AttributeKey<T>): T? = map[key] as T?
    operator fun <T : Any> set(key: AttributeKey<T>, value: T) { map[key] = value }
    fun remove(key: AttributeKey<*>) { map.remove(key) }
}

/** Per-route settings. */
data class RouteOptions(
    /** Largest request body accepted by `receive*` (PLAN.md S0: every input has a limit). */
    val bodyLimit: Long = 1L shl 20,
)

/** One request being handled. */
class Call internal constructor(
    val request: HttpRequest,
    val attributes: Attributes = Attributes(),
) {
    internal var pathParams: Map<String, String> = emptyMap()
    var options: RouteOptions = RouteOptions()
        internal set

    val method: String get() = request.method
    /** Raw (percent-encoded) path. */
    val path: String get() = request.path
    val headers: Headers get() = request.headers

    /** Decoded path parameter declared as `{name}` in the route. */
    fun pathParam(name: String): String =
        pathParams[name] ?: throw IllegalStateException("route has no path parameter '$name'")

    /** Path parameter converted by [parse]; whatever [parse] throws is handled like any handler error. */
    fun <T> pathParam(name: String, parse: (String) -> T): T = parse(pathParam(name))

    private val queryPairs: List<Pair<String, String>> by lazy { QueryString.parse(request.query) }

    /** First value of a query parameter, like Go's `r.URL.Query().Get` (null instead of ""). */
    fun queryParam(name: String): String? = queryPairs.firstOrNull { it.first == name }?.second

    fun queryParams(name: String): List<String> = queryPairs.filter { it.first == name }.map { it.second }
}

/**
 * `application/x-www-form-urlencoded` query parsing with Go's `url.ParseQuery` rules: pairs split on `&`,
 * `+` is a space, pairs containing `;` or invalid escapes are dropped.
 */
object QueryString {
    fun parse(raw: String?): List<Pair<String, String>> {
        if (raw.isNullOrEmpty()) return emptyList()
        val out = ArrayList<Pair<String, String>>()
        for (part in raw.split('&')) {
            if (part.isEmpty() || ';' in part) continue
            val k = PercentEncoding.decode(part.substringBefore('='), plusAsSpace = true) ?: continue
            val v = PercentEncoding.decode(if ('=' in part) part.substringAfter('=') else "", plusAsSpace = true) ?: continue
            out += k to v
        }
        return out
    }
}
