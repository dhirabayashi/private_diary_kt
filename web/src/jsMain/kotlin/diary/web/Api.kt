package diary.web

import diary.framework.ui.HttpClient
import diary.framework.ui.HttpRequest
import diary.framework.ui.HttpResult
import diary.framework.ui.Task
import diary.lib.json.JsonCodec
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.json.JsonWriter
import diary.lib.json.decode
import diary.shared.ApiCodecs
import diary.shared.EntryDto
import diary.shared.EntryPage
import diary.shared.StatsDto

/** An error response of the API: its code and message as the server sent them (PLAN.md 1.5). */
class ApiError(val code: String, override val message: String, val status: Int, val currentVersion: Long? = null) : Exception(message)

/** The entry API (`/api/entries`, and `/api/stats` over all entries), with the shared DTOs and codecs. */
class EntriesApi(private val http: HttpClient) {
    private val entry = ApiCodecs.data(ApiCodecs.ENTRY)
    private val page = ApiCodecs.data(ApiCodecs.PAGE)
    private val entries = ApiCodecs.data(ApiCodecs.ENTRIES)
    private val stats = ApiCodecs.data(ApiCodecs.STATS)

    fun list(page: Int, pageSize: Int, q: String = "", from: String = "", to: String = ""): Task<EntryPage> {
        val query = listOf("page" to page.toString(), "page_size" to pageSize.toString(), "q" to q, "from" to from, "to" to to)
        return send(HttpRequest("GET", diary.framework.ui.Location.build("/api/entries", query)), this.page)
    }

    fun get(date: String): Task<EntryDto> = send(HttpRequest("GET", "/api/entries/" + encode(date)), entry)

    /** The same day in the years before [date], newest first (PLAN.md 2.7). */
    fun past(date: String): Task<List<EntryDto>> = send(HttpRequest("GET", "/api/entries/" + encode(date) + "/past"), entries)

    fun stats(): Task<StatsDto> = send(HttpRequest("GET", "/api/stats"), stats)

    fun create(date: String, body: String): Task<EntryDto> =
        send(HttpRequest("POST", "/api/entries", json { name("date").value(date).name("body").value(body) }), entry)

    fun update(date: String, body: String, version: Long): Task<EntryDto> =
        send(HttpRequest("PUT", "/api/entries/" + encode(date), json { name("body").value(body).name("version").value(version) }), entry)

    fun uploadImage(date: String, file: diary.framework.ui.FileRef): Task<diary.shared.ImageDto> = send(
        HttpRequest("POST", "/api/entries/" + encode(date) + "/images", form = listOf(diary.framework.ui.FormField.File("image", file))),
        ApiCodecs.data(ApiCodecs.IMAGE),
    )

    fun deleteImage(id: Long): Task<Unit> =
        http.send(HttpRequest("DELETE", "/api/images/$id")).map { r -> if (r.status != 204) throw error(r) }

    /** The result of importing one text file: the entry, or null when it exists and needs [overwrite]. */
    fun importText(file: diary.framework.ui.FileRef, overwrite: Boolean): Task<EntryDto?> {
        val form = buildList {
            add(diary.framework.ui.FormField.File("file", file))
            if (overwrite) add(diary.framework.ui.FormField.Text("overwrite", "true"))
        }
        return http.send(HttpRequest("POST", "/api/import", form = form)).map { r ->
            when {
                r.status == 409 && error(r).code == "ALREADY_EXISTS" -> null
                r.status in 200..299 -> ApiCodecs.data(ApiCodecs.ENTRY).decode(JsonParser.parse(r.body), diary.lib.json.JsonDecodeOptions.GO)
                else -> throw error(r)
            }
        }
    }

    class ZipResult(val imported: Long, val skipped: List<String>, val imagesImported: Long, val imagesSkipped: List<Pair<String, String>>)

    fun importZip(file: diary.framework.ui.FileRef): Task<ZipResult> =
        http.send(HttpRequest("POST", "/api/import/zip", form = listOf(diary.framework.ui.FormField.File("file", file)))).map { r ->
            if (r.status !in 200..299) throw error(r)
            val d = (JsonParser.parse(r.body) as JsonObject)["data"] as JsonObject
            fun num(k: String) = (d[k] as? JsonNumber)?.toLongOrNull() ?: 0
            fun objs(k: String) = (d[k] as? diary.lib.json.JsonArray)?.items?.map { it as JsonObject } ?: emptyList()
            ZipResult(
                num("imported"),
                objs("skipped").map { (it["date"] as JsonString).value },
                num("images_imported"),
                objs("images_skipped").map { (it["path"] as JsonString).value to (it["reason"] as JsonString).value },
            )
        }

    fun delete(date: String): Task<Unit> =
        http.send(HttpRequest("DELETE", "/api/entries/" + encode(date))).map { r -> if (r.status != 204) throw error(r) }

    private fun encode(s: String) = diary.lib.text.PercentEncoding.encodeComponent(s)

    private fun json(fill: JsonWriter.() -> Unit): String = JsonWriter().beginObject().apply(fill).endObject().toString()

    private fun <T> send(req: HttpRequest, codec: JsonCodec<T>): Task<T> = http.send(req).map { r ->
        if (r.status !in 200..299) throw error(r)
        codec.decode(JsonParser.parse(r.body), diary.lib.json.JsonDecodeOptions.GO)
    }

    private fun error(r: HttpResult): ApiError = apiError(r)
}

/** An error response as [ApiError]: the server's code and message, or a general one when there is none. */
fun apiError(r: HttpResult): ApiError {
    val e = try {
        (JsonParser.parse(r.body) as? JsonObject)?.get("error") as? JsonObject
    } catch (_: Exception) {
        null
    }
    return ApiError(
        code = (e?.get("code") as? JsonString)?.value ?: "UNKNOWN",
        message = (e?.get("message") as? JsonString)?.value ?: "サーバーでエラーが発生しました（${r.status}）",
        status = r.status,
        currentVersion = (e?.get("current_version") as? JsonNumber)?.toLongOrNull(),
    )
}
