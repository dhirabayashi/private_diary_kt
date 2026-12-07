package diary.compat

import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.web.WebApp
import diary.framework.web.WebServer
import diary.framework.di.get
import diary.lib.http.HttpServerConfig
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.AppConfig
import diary.server.appContainer
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.fail

/**
 * Sends the scenario to this server and compares every response with the Go version's (PLAN.md 1.5):
 * status, the headers in [COMPARED_HEADERS], and the body (JSON by meaning, other text exactly).
 */
@OptIn(kotlin.io.path.ExperimentalPathApi::class)
class CompatTest {
    /**
     * Steps answered differently on purpose (PLAN.md 1.5, "そのままでは合わせられない所"), with the reason.
     * A listed step is still sent (it may change data) but not compared.
     */
    private val allowedDifferences = mapOf(
        "http-chunked-body" to "chunked request bodies are refused with 411 (request smuggling defence)",
        "img-dir-listing" to "no directory listing of the image files (PLAN.md 1.5: Go's FileServer lists them)",
        "img-content-mismatch" to "the content must be the format the extension names (PLAN.md 1.5: magic bytes)",
        "img-too-large" to "images are limited to 20MB (PLAN.md 1.5, S0)",
        "img-serve-with-location" to "metadata such as the location is removed before storing (PLAN.md 2.2)",
        "import-zip-text-under-images" to "texts under images/ are not imported as entries (PLAN.md 2.6)",
        "export-duplicate-image-names" to "a repeated image name in one day gets \" (2)\" instead of a duplicate ZIP entry name (PLAN.md 1.5)",
        "http-raw-utf8-in-target" to "the request target must be ASCII (RFC 9112); browsers percent-encode, Go accepts raw bytes",
    )

    /** Members this version adds to a response (PLAN.md 2.6: the image report of the ZIP import). */
    private val addedMembers = mapOf(
        "import-zip-ok" to setOf("data.images_imported", "data.images_skipped"),
        "import-zip-upper-name" to setOf("data.images_imported", "data.images_skipped"),
    )

    @Test
    fun responsesMatchTheGoVersion() {
        val golden = Golden.read(Path.of(System.getProperty("compat.golden")).resolve("entries.json"))
        val byName = golden.responses.associateBy { it.name }
        val missing = SCENARIO.map { it.name }.filter { it !in byName }
        if (missing.isNotEmpty()) fail("golden data lacks $missing; record it again with compat-tests/record-go.sh")

        val dir = createTempDirectory("compat")
        val log = Logger("compat", MemoryLogSink())
        val config = AppConfig(ConfigReader(ConfigSource(mapOf("DIARY_DB_PATH" to dir.resolve("diary.db").toString(), "DIARY_IMAGE_DIR" to dir.resolve("images").toString(), "DIARY_AUTH" to "off"), emptyList())))
        val container = appContainer(config, log)
        val server = WebServer(container.get<WebApp>(), HttpServerConfig(InetSocketAddress("127.0.0.1", 0)), log, onStopped = { container.close() }).start()
        val port = (server.localAddress as InetSocketAddress).port
        val dates = Dates.now()
        val problems = ArrayList<String>()
        try {
            for (step in SCENARIO) {
                val raw = RawHttp.send("127.0.0.1", port, step.bytes(dates))
                dates.capture(step, raw.body)
                val actual = Recorded.of(step.name, raw)
                if (step.name in allowedDifferences) continue
                compare(byName.getValue(step.name), golden.dates, actual, dates, addedMembers[step.name].orEmpty())?.let { problems += "${step.name}: $it" }
            }
        } finally {
            server.stop()
            dir.deleteRecursively()
        }
        if (problems.isNotEmpty()) fail("${problems.size} of ${SCENARIO.size} responses differ from the Go version:\n\n" + problems.joinToString("\n\n"))
    }

    /** Allow as a set: chi builds it from a map, so its order changes from run to run in Go. */
    private fun allow(values: List<String>) = values.flatMap { it.split(',') }.map { it.trim() }.sorted()

    private fun compare(expected: Recorded, expectedDates: Dates, actual: Recorded, actualDates: Dates, added: Set<String>): String? {
        val diffs = ArrayList<String>()
        if (expected.status != actual.status) diffs += "status ${actual.status}, Go ${expected.status}"
        for (h in COMPARED_HEADERS) {
            var e = expected.headers[h] ?: emptyList()
            var a = actual.headers[h] ?: emptyList()
            if (h == "Allow") { e = allow(e); a = allow(a) }
            if (e != a) diffs += "$h $a, Go $e"
        }
        val eb = Normalize.body(expected, expectedDates)
        val ab = Normalize.body(actual, actualDates).let { if (added.isEmpty()) it else Normalize.withoutMembers(it, added) }
        if (eb != ab) diffs += "body\n    ours: ${ab.take(600)}\n    Go:   ${eb.take(600)}"
        return diffs.takeIf { it.isNotEmpty() }?.joinToString("; ")
    }
}
