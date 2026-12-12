package diary.framework.web

import diary.lib.http.HttpResponse
import diary.lib.log.Logger
import kotlin.random.Random

/**
 * Security headers on every response, error responses included (PLAN.md S0). On by design: an app
 * that needs different values passes its own (opt-out, PLAN.md 2.5).
 */
class SecurityHeaders(
    // object-src is stated even though default-src covers it (ASVS 5.0 3.4.3 asks for it by name).
    val contentSecurityPolicy: String = "default-src 'self'; object-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
    val extra: List<Pair<String, String>> = emptyList(),
) : Plugin {
    override fun install(app: WebAppBuilder) {
        val fields = listOf(
            "Content-Security-Policy" to contentSecurityPolicy,
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "X-Frame-Options" to "DENY",
            "Cross-Origin-Opener-Policy" to "same-origin",
            "Cross-Origin-Resource-Policy" to "same-origin",
        ) + extra
        app.transform { _, r -> r.withHeaders(false, *fields.toTypedArray()) }
    }
}

/** Gives each call a random ID (for logs only; it is not sent to the client). */
object RequestId : Plugin {
    val KEY = AttributeKey<String>("requestId")

    override fun install(app: WebAppBuilder) {
        app.intercept { call, next ->
            call.attributes[KEY] = Random.nextLong().toULong().toString(16).padStart(16, '0')
            next()
        }
    }
}

/**
 * One JSON log line per request. Logs the path but not the query string: queries may carry search
 * words from the diary (PLAN.md 2.2: no diary text in logs).
 */
class AccessLog(private val log: Logger) : Plugin {
    override fun install(app: WebAppBuilder) {
        app.observe { call, response, ms ->
            log.info(
                "request",
                "request_id" to call.attributes[RequestId.KEY],
                "method" to call.method,
                "path" to call.path,
                "status" to response.status,
                "duration_ms" to ms,
                "remote" to (call.attributes[CLIENT_ADDRESS] ?: call.request.remoteAddress),
            )
        }
    }
}

/** The client's address when a plugin knows better than the socket's peer (a trusted proxy's word). */
val CLIENT_ADDRESS = AttributeKey<String>("clientAddress")

/** `GET <path>` → 200 `ok` for health checks (PLAN.md 2.5 lifecycle). */
class Health(private val path: String = "/healthz") : Plugin {
    override fun install(app: WebAppBuilder) {
        app.routing { get(path) { HttpResponse.text(200, "ok") } }
    }
}
