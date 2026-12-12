package diary.server.images

import diary.framework.web.ApiException
import diary.framework.web.BodyTooLargeException
import diary.framework.web.Call
import diary.framework.web.FileResponses
import diary.framework.web.Handler
import diary.framework.web.Responses
import diary.framework.web.RouteBuilder
import diary.framework.web.RouteOptions
import diary.framework.web.receiveBytes
import diary.lib.http.HttpResponse
import diary.lib.http.Multipart
import diary.lib.http.MultipartException
import diary.server.Audit
import diary.server.entries.ApiErrors
import diary.shared.ApiCodecs

private val IMAGE = ApiCodecs.data(ApiCodecs.IMAGE)

/** Go's `filepath.Base` as `multipart.Part.FileName` applies it (PLAN.md 1.5). */
internal fun goBase(name: String): String {
    if (name.isEmpty()) return "."
    val trimmed = name.trimEnd('/')
    if (trimmed.isEmpty()) return "/"
    return trimmed.substringAfterLast('/')
}

/** Go's `strconv.ParseInt(s, 10, 64)`: an optional sign and decimal digits within 64 bits, else null. */
internal fun goParseInt(s: String): Long? {
    if (s.isEmpty()) return null
    val digits = if (s[0] == '+' || s[0] == '-') s.substring(1) else s
    if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
    return s.removePrefix("+").toLongOrNull()
}

/**
 * The image API (PLAN.md 1.5): upload to an entry, delete by id, and the files under
 * `/data/images/` (no directory listing; the type comes from the checked format).
 */
fun RouteBuilder.imageRoutes(images: ImageService, files: ImageStore, audit: Audit, entryExists: (String) -> Boolean) {
    // The request may carry one image of up to the limit plus the multipart framing.
    val uploadOptions = RouteOptions(bodyLimit = images.maxBytes + 64 * 1024)

    post("/api/entries/{date}/images", uploadOptions) {
        val date = pathParam("date")
        if (!entryExists(date)) throw ApiErrors.notFound()
        val body = try {
            receiveBytes()
        } catch (_: BodyTooLargeException) {
            throw images.tooLarge()
        }
        val parts = try {
            Multipart.parse(body, Multipart.boundary(headers["Content-Type"]))
        } catch (_: MultipartException) {
            throw ApiErrors.invalidRequest("failed to parse multipart form")
        }
        // Go's FormFile: the first part named "image" that has a (non-empty) file name.
        val part = parts.firstOrNull { it.name == "image" && !it.filename.isNullOrEmpty() }
            ?: throw ApiErrors.invalidRequest("image field required")
        Responses.json(201, IMAGE, images.add(date, goBase(part.filename!!), part.data))
    }

    delete("/api/images/{id}") {
        val id = goParseInt(pathParam("id")) ?: throw ApiException(400, "INVALID_ID", "invalid image ID")
        images.delete(id)
        audit.info(this, "image.deleted", "id" to id)
        Responses.noContent()
    }

    val serve: Handler = {
        val name = pathParam("name")
        files.pathOf(name)?.let { p ->
            // Kept briefly, in the browser only; logging out clears it (ASVS 5.0 14.3.2, 14.3.1).
            FileResponses.file(p, ImageStore.contentTypeOf(name), "Cache-Control" to "private, max-age=600")
        } ?: HttpResponse.text(404, "404 page not found")
    }
    get("/data/images/{name}", handler = serve)
    handle("HEAD", "/data/images/{name}", handler = serve)
}
