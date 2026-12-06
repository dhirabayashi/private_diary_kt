package diary.compat

import java.net.URI
import java.nio.file.Path

/**
 * Records the Go server's responses to [SCENARIO] (PLAN.md 1.5). Arguments: the server's base URL,
 * the golden directory, and the recording conditions as `key=value;key=value`. The server must start
 * from an empty database. Run through record-go.sh, which fixes the conditions.
 */
fun main(args: Array<String>) {
    val uri = URI(args[0])
    val dir = Path.of(args[1])
    val conditions = args.getOrElse(2) { "" }.split(';').filter { it.isNotBlank() }.map { it.substringBefore('=') to it.substringAfter('=') }
    val dates = Dates.now()
    val responses = SCENARIO.map { step ->
        val r = RawHttp.send(uri.host, uri.port, step.bytes(dates))
        dates.capture(step, r.body)
        if (r.status == 0) System.err.println("${step.name}: no response (${r.headerValues("X-Connection-Error")})")
        Recorded.of(step.name, r)
    }
    Golden(conditions, dates, responses).write(dir.resolve("entries.json"))
    println("recorded ${responses.size} responses to ${dir.resolve("entries.json")}")
}
