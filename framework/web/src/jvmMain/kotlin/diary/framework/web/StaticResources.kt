package diary.framework.web

import diary.lib.http.BytesBody
import diary.lib.http.Headers
import diary.lib.http.HttpResponse
import diary.lib.http.HttpStatus
import diary.lib.text.PercentEncoding
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Serves files embedded in the binary from the classpath directory [root] (PLAN.md 2.2), for GET and
 * HEAD requests that no route matched.
 *
 * - Only extensions listed in [MimeTypes] are served. This also keeps directories from being listed
 *   (an exploded classpath directory reads as a file listing).
 * - Segments `..`, `.`, empty ones, and hidden names (`.x`) are refused.
 * - Strong ETag (SHA-256 of the content) with `If-None-Match` → 304; `Cache-Control: no-cache` so the
 *   browser revalidates (file names are not content-hashed).
 * - SPA fallback: a path whose last segment has no extension gets [spaIndex], except under
 *   [excludedPrefixes] (API paths keep their JSON 404).
 */
class StaticResources(
    private val root: String = "static",
    private val classLoader: ClassLoader = StaticResources::class.java.classLoader,
    private val spaIndex: String? = "index.html",
    private val excludedPrefixes: List<String> = listOf("/api/"),
) : Plugin {
    private class Resource(val bytes: ByteArray, val contentType: String, val etag: String)

    // Only hits are cached: caching misses would let random paths grow the map without bound.
    private val cache = ConcurrentHashMap<String, Resource>()

    override fun install(app: WebAppBuilder) {
        app.fallback(::serve)
    }

    private fun serve(call: Call): HttpResponse? {
        if (call.method != "GET" && call.method != "HEAD") return null
        if (excludedPrefixes.any { call.path.startsWith(it) || call.path == it.trimEnd('/') }) return null
        val segments = safeSegments(call.path) ?: return null
        val name = if (segments.isEmpty()) spaIndex ?: return null else segments.joinToString("/")
        val looksLikePage = segments.lastOrNull()?.contains('.') != true
        val res = load(name)
            ?: (if (spaIndex != null && looksLikePage) load(spaIndex) else null)
            ?: return null
        val inm = call.headers["If-None-Match"]
        if (inm != null && inm.split(',').any { it.trim() == res.etag || it.trim() == "*" }) {
            return HttpResponse(HttpStatus.NOT_MODIFIED, Headers.of("ETag" to res.etag, "Cache-Control" to "no-cache"))
        }
        return HttpResponse(
            HttpStatus.OK,
            Headers.of("Content-Type" to res.contentType, "ETag" to res.etag, "Cache-Control" to "no-cache"),
            BytesBody(res.bytes),
        )
    }

    /** Decoded path segments, or null if any is unsafe. "/" gives an empty list. */
    private fun safeSegments(rawPath: String): List<String>? {
        if (rawPath == "/") return emptyList()
        val out = ArrayList<String>()
        for (raw in rawPath.split('/').drop(1)) {
            val s = PercentEncoding.decode(raw) ?: return null
            if (s.isEmpty() || s.startsWith('.') || s.any { it == '/' || it == '\\' || it < ' ' || it == ':' }) return null
            out += s
        }
        return out
    }

    private fun load(name: String): Resource? {
        cache[name]?.let { return it }
        val type = MimeTypes.forName(name) ?: return null
        val bytes = classLoader.getResourceAsStream("$root/$name")?.use { it.readAllBytes() } ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val etag = "\"" + digest.take(16).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') } + "\""
        return Resource(bytes, type, etag).also { cache[name] = it }
    }
}

/** Content types by file extension (lower case). Unknown extensions are not served. */
object MimeTypes {
    private val types = mapOf(
        "html" to "text/html; charset=utf-8",
        "js" to "text/javascript; charset=utf-8",
        "mjs" to "text/javascript; charset=utf-8",
        "css" to "text/css; charset=utf-8",
        "json" to "application/json",
        "map" to "application/json",
        "txt" to "text/plain; charset=utf-8",
        "svg" to "image/svg+xml",
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "gif" to "image/gif",
        "webp" to "image/webp",
        "ico" to "image/x-icon",
        "woff2" to "font/woff2",
        "wasm" to "application/wasm",
    )

    fun forName(name: String): String? {
        val last = name.substringAfterLast('/')
        if ('.' !in last) return null
        return types[last.substringAfterLast('.').lowercase()]
    }
}
