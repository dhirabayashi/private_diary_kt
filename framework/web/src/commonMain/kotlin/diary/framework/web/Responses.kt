package diary.framework.web

import diary.lib.http.BytesBody
import diary.lib.http.Headers
import diary.lib.http.HeadersBuilder
import diary.lib.http.HttpResponse
import diary.lib.http.HttpStatus
import diary.lib.http.PayloadTooLargeException
import diary.lib.json.JsonCodec
import diary.lib.json.JsonDecodeException
import diary.lib.json.JsonDecodeOptions
import diary.lib.json.JsonParser
import diary.lib.json.JsonSyntaxException
import diary.lib.json.JsonWriter

object Responses {
    const val JSON = "application/json"

    /** JSON text plus a trailing newline, as Go's `json.Encoder.Encode` writes. */
    fun json(status: Int, json: String, headers: Headers = Headers.EMPTY): HttpResponse {
        val h = HeadersBuilder()
        for ((k, v) in headers) h.add(k, v)
        h.setIfAbsent("Content-Type", JSON)
        return HttpResponse(status, h.build(), BytesBody((json + "\n").encodeToByteArray()))
    }

    fun <T> json(status: Int, codec: JsonCodec<T>, value: T): HttpResponse =
        json(status, JsonWriter().also { codec.write(it, value) }.toString())

    fun noContent(): HttpResponse = HttpResponse(HttpStatus.NO_CONTENT)
}

/** Returns a copy with extra headers; existing ones win unless [override]. */
fun HttpResponse.withHeaders(override: Boolean = false, vararg fields: Pair<String, String>): HttpResponse {
    val h = HeadersBuilder()
    for ((k, v) in headers) h.add(k, v)
    for ((k, v) in fields) if (override) h.set(k, v) else h.setIfAbsent(k, v)
    return HttpResponse(status, h.build(), body, closeConnection)
}

/** How a JSON request body is read. */
enum class JsonReadMode {
    /** The whole body must be one value; strict member rules. */
    STRICT,
    /** Go's `json.NewDecoder(r.Body).Decode` (PLAN.md 1.5): first value only, Go member rules. */
    GO,
}

/** Reads the request body (within the route's body limit) and decodes it with [codec]. */
fun <T> Call.receiveJson(codec: JsonCodec<T>, mode: JsonReadMode = JsonReadMode.STRICT): T {
    val bytes = receiveBytes()
    try {
        return when (mode) {
            JsonReadMode.STRICT -> codec.read(JsonParser.parse(bytes), diary.lib.json.JsonPath.ROOT, JsonDecodeOptions.STRICT)
            JsonReadMode.GO -> codec.read(JsonParser.parseFirst(bytes).first, diary.lib.json.JsonPath.ROOT, JsonDecodeOptions.GO)
        }
    } catch (e: JsonSyntaxException) {
        throw InvalidJsonException(e)
    } catch (e: JsonDecodeException) {
        throw InvalidJsonException(e)
    }
}

/** Reads the whole body within [RouteOptions.bodyLimit]. */
fun Call.receiveBytes(): ByteArray = try {
    request.body.readAll(options.bodyLimit)
} catch (e: PayloadTooLargeException) {
    throw BodyTooLargeException(e.limit)
}

class BodyTooLargeException(val limit: Long) : Exception("request body larger than $limit bytes")
