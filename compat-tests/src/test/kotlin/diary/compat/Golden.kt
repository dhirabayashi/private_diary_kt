package diary.compat

import diary.lib.json.JsonArray
import diary.lib.json.JsonNumber
import diary.lib.json.JsonObject
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.json.JsonValue
import diary.lib.json.JsonWriter
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64

/** The headers that are compared. Others (Date, Content-Length, security headers) are not. */
val COMPARED_HEADERS = listOf("Content-Type", "Content-Disposition", "Allow")

/** One recorded response. The body is kept as text when it is valid UTF-8, else as Base64. */
class Recorded(val name: String, val status: Int, val headers: Map<String, List<String>>, val body: ByteArray) {
    companion object {
        fun of(name: String, r: RawResponse) =
            Recorded(name, r.status, COMPARED_HEADERS.associateWith { r.headerValues(it) }.filterValues { it.isNotEmpty() }, r.body)
    }
}

/**
 * The golden data file (PLAN.md 1.5): the recording conditions and one response per scenario step.
 * Written with lib/json so that the file is stable and diffable.
 */
class Golden(val conditions: List<Pair<String, String>>, val dates: Dates, val responses: List<Recorded>) {
    fun write(file: Path) {
        val w = JsonWriter()
        w.beginObject()
        w.name("conditions").beginObject()
        for ((k, v) in conditions) w.name(k).value(v)
        w.name("today").value(dates.today).name("tomorrow").value(dates.tomorrow)
        w.endObject()
        w.name("responses").beginArray()
        for (r in responses) {
            w.beginObject().name("name").value(r.name).name("status").value(r.status)
            w.name("headers").beginObject()
            for ((k, vs) in r.headers) { w.name(k).beginArray(); vs.forEach { w.value(it) }; w.endArray() }
            w.endObject()
            val text = decodeStrict(r.body)
            if (text != null) w.name("body").value(text) else w.name("body_base64").value(Base64.getEncoder().encodeToString(r.body))
            w.endObject()
        }
        w.endArray().endObject()
        // One response per line keeps diffs readable.
        Files.writeString(file, w.toString().replace("},{\"name\"", "},\n{\"name\"") + "\n")
    }

    companion object {
        fun read(file: Path): Golden {
            val root = JsonParser.parse(Files.readAllBytes(file)) as JsonObject
            val c = root["conditions"] as JsonObject
            val conditions = c.members.filter { it.first != "today" && it.first != "tomorrow" }.map { it.first to (it.second as JsonString).value }
            val dates = Dates((c["today"] as JsonString).value, (c["tomorrow"] as JsonString).value)
            val responses = (root["responses"] as JsonArray).items.map { v ->
                val o = v as JsonObject
                val headers = (o["headers"] as JsonObject).members.associate { (k, vs) -> k to (vs as JsonArray).items.map { (it as JsonString).value } }
                val body = (o["body"] as JsonString?)?.value?.encodeToByteArray()
                    ?: Base64.getDecoder().decode((o["body_base64"] as JsonString).value)
                Recorded((o["name"] as JsonString).value, (o["status"] as JsonNumber).toLongOrNull()!!.toInt(), headers, body)
            }
            return Golden(conditions, dates, responses)
        }

        private fun decodeStrict(b: ByteArray): String? = try {
            b.decodeToString(throwOnInvalidSequence = true)
        } catch (_: CharacterCodingException) {
            null
        }
    }
}

/**
 * Makes a response comparable across runs: timestamps become their shape (with or without a
 * fraction, and the offset), and the run's today/tomorrow become placeholders. JSON is re-serialised,
 * so key order and spacing do not matter (PLAN.md 1.5: "the same meaning is a match").
 */
object Normalize {
    /** Stored image names are random UUIDs in both versions. */
    private val IMAGE_NAME = Regex("""^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.[a-z]+$""")
    private val TIMESTAMP = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?(Z|[+-]\d{2}:\d{2})$""")

    fun body(r: Recorded, dates: Dates): String {
        val contentType = r.headers["Content-Type"]?.firstOrNull() ?: ""
        val text = r.body.decodeToString()
        if (contentType == "application/zip") return zipListing(r.body)
        if (contentType.startsWith("application/json") && r.body.isNotEmpty()) {
            val v = try {
                JsonParser.parse(r.body)
            } catch (e: Exception) {
                return "<invalid JSON: ${e.message}> $text"
            }
            return JsonWriter().value(normalize(v, dates)).toString()
        }
        return text
    }

    /** A ZIP by its contents: entry names in order with their data (text as text, else a SHA-256). */
    private fun zipListing(b: ByteArray): String = try {
        java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(b)).use { z ->
            generateSequence { z.nextEntry }.map { e ->
                val data = z.readBytes()
                e.name + " = " + if (e.name.endsWith(".txt")) data.decodeToString() else
                    java.security.MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
            }.joinToString("\n")
        }
    } catch (e: Exception) {
        "<invalid ZIP: ${e.message}>"
    }

    /** Removes the members at [paths] (dot-separated, e.g. `data.images_imported`) from a JSON text. */
    fun withoutMembers(json: String, paths: Set<String>): String {
        if (paths.isEmpty()) return json
        fun strip(v: JsonValue, prefix: String): JsonValue = when (v) {
            is JsonObject -> JsonObject(v.members.filter { (k, _) -> "$prefix$k" !in paths }.map { (k, x) -> k to strip(x, "$prefix$k.") })
            else -> v
        }
        return JsonWriter().value(strip(JsonParser.parse(json), "")).toString()
    }

    private fun normalize(v: JsonValue, dates: Dates): JsonValue = when (v) {
        is JsonObject -> JsonObject(v.members.map { it.first to normalize(it.second, dates) }.sortedBy { it.first })
        is JsonArray -> JsonArray(v.items.map { normalize(it, dates) })
        is JsonString -> {
            val m = TIMESTAMP.find(v.value)
            when {
                IMAGE_NAME.matches(v.value) -> JsonString("<image name>." + v.value.substringAfterLast('.'))
                m != null -> JsonString("<timestamp ${if (m.groupValues[1].isEmpty()) "seconds" else "fraction"} ${m.groupValues[2]}>")
                v.value == dates.today -> JsonString("\${today}")
                v.value == dates.tomorrow -> JsonString("\${tomorrow}")
                else -> v
            }
        }
        else -> v
    }
}
