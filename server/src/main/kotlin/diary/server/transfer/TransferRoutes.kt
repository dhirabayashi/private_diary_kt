package diary.server.transfer

import diary.framework.web.ApiException
import diary.framework.web.BodyTooLargeException
import diary.framework.web.Call
import diary.framework.web.FileResponses
import diary.framework.web.Responses
import diary.framework.web.RouteBuilder
import diary.framework.web.RouteOptions
import diary.framework.web.receiveBytes
import diary.lib.http.BytesBody
import diary.lib.http.Headers
import diary.lib.http.HttpResponse
import diary.lib.http.Multipart
import diary.lib.http.MultipartException
import diary.lib.http.PartReceiver
import diary.lib.json.JsonWriter
import diary.lib.zip.FileAccess
import diary.server.Audit
import diary.server.entries.ApiErrors
import diary.server.entries.Messages
import diary.server.images.goBase
import diary.shared.ApiCodecs
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

private val ENTRY = ApiCodecs.data(ApiCodecs.ENTRY)
private const val TEXT_MAX = 10L * 1024 * 1024

private fun formError() = ApiErrors.invalidRequest("failed to parse form")
private fun fileRequired() = ApiErrors.invalidRequest("file field required")

/** "上限10MB", "上限2GB" as the original phrases its limits. */
private fun limitText(bytes: Long): String =
    if (bytes % (1L shl 30) == 0L) "${bytes shr 30}GB" else "${bytes / (1024 * 1024)}MB"

/**
 * One ZIP import and one ZIP export at a time (ASVS 5.0 2.4.1, 15.2.2): each can keep the disk and a
 * CPU busy for a long while, so a second one is refused at once rather than queued.
 */
class TransferGate {
    val imports = java.util.concurrent.Semaphore(1)
    val exports = java.util.concurrent.Semaphore(1)

    fun <T> one(gate: java.util.concurrent.Semaphore, what: String, block: () -> T): T {
        if (!gate.tryAcquire()) throw ApiException(429, "BUSY", "ほかの${what}を処理しています。終わってから試してください")
        try {
            return block()
        } finally {
            gate.release()
        }
    }
}

private fun tooLarge(bytes: Long) = ApiException(413, "FILE_TOO_LARGE", "ファイルサイズが大きすぎます（上限${limitText(bytes)}）")

/**
 * Go's `r.FormValue("overwrite") == "true"`. `ParseMultipartForm` puts the URL query into `r.Form`
 * first and appends the multipart fields, so the query wins (the golden data shows it).
 */
private fun Call.overwrite(fields: Map<String, String>): Boolean = (queryParam("overwrite") ?: fields["overwrite"]) == "true"

/** Import and export (PLAN.md 1.5, 2.6). */
fun RouteBuilder.transferRoutes(imports: ImportService, exports: ExportService, temp: TempFiles, zipMaxBytes: Long, audit: Audit, gate: TransferGate = TransferGate()) {
    // One text file: the original reads it in memory, at most 10MB (the whole request).
    post("/api/import", RouteOptions(bodyLimit = TEXT_MAX)) {
        val body = try { receiveBytes() } catch (_: BodyTooLargeException) { throw tooLarge(TEXT_MAX) }
        val parts = try { Multipart.parse(body, Multipart.boundary(headers["Content-Type"])) } catch (_: MultipartException) { throw formError() }
        val file = parts.firstOrNull { it.name == "file" && !it.filename.isNullOrEmpty() } ?: throw fileRequired()
        val fields = parts.filter { it.filename == null && it.name != null }.groupBy { it.name!! }.mapValues { it.value.first().data.decodeToString() }
        val entry = imports.importText(goBase(file.filename!!), file.data, overwrite(fields))
        // A new entry starts at version 1; a replaced one has gone past it.
        audit.info(this, "import.text", "date" to entry.date, "replaced" to (entry.version > 1))
        Responses.json(200, ENTRY, entry)
    }

    // A ZIP: one at a time, streamed into a temporary file.
    post("/api/import/zip") { gate.one(gate.imports, "インポート") { importZip(imports, temp, zipMaxBytes, audit) } }

    get("/api/export") {
        val from = queryParam("from") ?: ""
        val to = queryParam("to") ?: ""
        // Only the building of the file holds the gate; sending it does not.
        val f = gate.one(gate.exports, "エクスポート") { exports.zip(from, to) }
        audit.info(this, "export.zip", "from" to from, "to" to to, "entries" to f.entries, "images" to f.images)
        FileResponses.temporary(f.path, "application/zip", "Content-Disposition" to FileResponses.attachment(f.filename))
    }

    get("/api/entries/{date}/export") {
        val date = pathParam("date")
        val (name, bytes) = exports.single(date)
        audit.info(this, "export.entry", "date" to date)
        HttpResponse(200, Headers.of("Content-Type" to "text/plain; charset=utf-8", "Content-Disposition" to FileResponses.attachment(name)), BytesBody(bytes))
    }
}

/** A ZIP: streamed into a temporary file (never into memory), then read from there. */
private fun Call.importZip(imports: ImportService, temp: TempFiles, zipMaxBytes: Long, audit: Audit): HttpResponse {
    val length = request.body.length
    if (length > zipMaxBytes) throw tooLarge(zipMaxBytes)
    if (length > temp.usableSpace()) throw ApiException(507, "INSUFFICIENT_STORAGE", Messages.INSUFFICIENT_STORAGE)
    val boundary = try { Multipart.boundary(headers["Content-Type"]) } catch (_: MultipartException) { throw formError() }
    val path = temp.create("upload-", ".zip")
    try {
        var filename: String? = null
        FileChannel.open(path, StandardOpenOption.WRITE).use { ch ->
            try {
                Multipart.stream({ b, o, l -> request.body.read(b, o, l) }, boundary) { head ->
                    if (filename == null && head.name == "file" && !head.filename.isNullOrEmpty()) {
                        filename = goBase(head.filename!!)
                        object : PartReceiver {
                            override fun write(buf: ByteArray, off: Int, len: Int) {
                                val bb = ByteBuffer.wrap(buf, off, len)
                                while (bb.hasRemaining()) ch.write(bb)
                            }
                        }
                    } else {
                        null
                    }
                }
            } catch (_: MultipartException) {
                throw formError()
            }
        }
        val name = filename ?: throw fileRequired()
        if (!name.lowercase().endsWith(".zip")) throw ApiException(400, "INVALID_FILE", "zip ファイルのみ対応しています")
        val result = FileAccess(path).use { imports.importZip(it) }
        audit.info(this, "import.zip", "imported" to result.imported, "skipped" to result.skipped.size,
            "images_imported" to result.imagesImported, "images_skipped" to result.imagesSkipped.size)
        return Responses.json(200, zipResult(result))
    } finally {
        Files.deleteIfExists(path)
    }
}

/** `{"data":{"imported":…,"skipped":[…],"images_imported":…,"images_skipped":[…]}}`: the original's fields first. */
private fun zipResult(r: ZipImportResult): String {
    val w = JsonWriter()
    w.beginObject().name("data").beginObject()
    w.name("imported").value(r.imported)
    w.name("skipped").beginArray()
    for ((date, reason) in r.skipped) w.beginObject().name("date").value(date).name("reason").value(reason).endObject()
    w.endArray()
    w.name("images_imported").value(r.imagesImported)
    w.name("images_skipped").beginArray()
    for ((path, reason) in r.imagesSkipped) w.beginObject().name("path").value(path).name("reason").value(reason).endObject()
    w.endArray()
    w.endObject().endObject()
    return w.toString()
}
