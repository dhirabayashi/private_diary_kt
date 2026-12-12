package diary.framework.web

import diary.lib.http.HttpResponse
import diary.lib.http.HttpStatus
import diary.lib.json.JsonString
import diary.lib.json.JsonValue
import diary.lib.json.JsonWriter

/**
 * An error the client should see, rendered in the unified format (PLAN.md 2.5):
 * `{"error":{"code":"…","message":"…", <extra members>}}`.
 */
open class ApiException(
    val status: Int,
    val code: String,
    override val message: String,
    val extra: List<Pair<String, JsonValue>> = emptyList(),
) : Exception(message) {
    fun toResponse(): HttpResponse = Responses.json(status, renderError(code, message, extra))
}

/** Members are sorted by key, as Go's `encoding/json` writes the map the original server uses. */
internal fun renderError(code: String, message: String, extra: List<Pair<String, JsonValue>>): String {
    val members = (listOf("code" to JsonString(code), "message" to JsonString(message)) + extra).sortedBy { it.first }
    val w = JsonWriter()
    w.beginObject().name("error").beginObject()
    for ((k, v) in members) w.name(k).value(v)
    w.endObject().endObject()
    return w.toString()
}

/** The request body was not acceptable JSON; [cause] is a JsonSyntaxException or JsonDecodeException. */
class InvalidJsonException(cause: Throwable) : Exception(cause.message, cause)

/**
 * Responses the framework itself produces. The app replaces them to match its API (PLAN.md 1.5: the
 * Go-compatible messages live in the server, not here). Defaults keep internal details out of responses.
 */
open class WebErrors {
    open fun notFound(call: Call): HttpResponse = HttpResponse.text(HttpStatus.NOT_FOUND, "404 page not found")
    open fun methodNotAllowed(call: Call, allowed: List<String>): HttpResponse =
        HttpResponse(HttpStatus.METHOD_NOT_ALLOWED, diary.lib.http.Headers.of("Allow" to allowed.joinToString(", ")))
    open fun payloadTooLarge(call: Call, limit: Long): HttpResponse =
        ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE", "request body too large").toResponse()
    open fun invalidJson(call: Call, e: InvalidJsonException): HttpResponse =
        ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "invalid JSON").toResponse()
    /**
     * The request body ended before its Content-Length (the client stopped sending). The connection
     * is closed after this answer, which the client has usually stopped waiting for.
     */
    open fun incompleteBody(call: Call): HttpResponse =
        HttpResponse.text(HttpStatus.BAD_REQUEST, "400 Bad Request: the request body ended early", close = true)
    /** Unhandled exception: details go to the log only (PLAN.md S0). */
    open fun internal(call: Call, e: Throwable): HttpResponse =
        ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "internal error").toResponse()
}
