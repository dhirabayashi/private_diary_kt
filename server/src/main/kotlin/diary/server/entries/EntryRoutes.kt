package diary.server.entries

import diary.framework.web.Call
import diary.framework.web.Handler
import diary.framework.web.Responses
import diary.framework.web.RouteBuilder
import diary.framework.web.receiveBytes
import diary.server.Audit
import diary.shared.ApiCodecs

private val ENTRY = ApiCodecs.data(ApiCodecs.ENTRY)
private val PAGE = ApiCodecs.data(ApiCodecs.PAGE)
private val ENTRIES = ApiCodecs.data(ApiCodecs.ENTRIES)

/** Reads a request body as the original's handler did; Go's error text becomes INVALID_REQUEST. */
private fun Call.decode(s: GoStruct): GoStruct.Values = try {
    s.decode(receiveBytes())
} catch (e: GoJsonException) {
    throw ApiErrors.invalidRequest(e.message!!)
}

/** `/api/entries` (PLAN.md 1.5). Like the original's router, the collection answers with and without a trailing slash. */
fun RouteBuilder.entryRoutes(service: EntryService, audit: Audit) {
    route("/api/entries") {
        val list: Handler = {
            val page = service.list(
                page = queryParam("page") ?: "",
                pageSize = queryParam("page_size") ?: "",
                query = queryParam("q") ?: "",
                from = queryParam("from") ?: "",
                to = queryParam("to") ?: "",
            )
            Responses.json(200, PAGE, page)
        }
        val create: Handler = {
            val req = decode(GoStruct.CREATE)
            Responses.json(201, ENTRY, service.create(req.string("date"), req.string("body")))
        }
        get(handler = list)
        get("/", handler = list)
        post(handler = create)
        post("/", handler = create)
        get("/{date}") { Responses.json(200, ENTRY, service.get(pathParam("date"))) }
        // New in this version (PLAN.md 2.7).
        get("/{date}/past") { Responses.json(200, ENTRIES, service.past(pathParam("date"))) }
        put("/{date}") {
            val req = decode(GoStruct.UPDATE)
            Responses.json(200, ENTRY, service.update(pathParam("date"), req.string("body"), req.long("version")))
        }
        delete("/{date}") {
            val date = pathParam("date")
            val images = service.delete(date)
            audit.info(this, "entry.deleted", "date" to date, "images" to images)
            Responses.noContent()
        }
    }
}
