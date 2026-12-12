package diary.server

import diary.framework.web.Call
import diary.framework.web.clientAddress
import diary.lib.log.LogLevel
import diary.lib.log.Logger

/**
 * The audit log (PLAN.md S2): who did what, mixed into the ordinary log as lines whose `logger` is
 * `audit` and whose `msg` names the event (e.g. `entry.deleted`). Each line has the time and, for a
 * request, the client's address. It never holds diary text, a password, a session ID or a CSRF token:
 * only dates, image IDs, counts and the like. Strings are cut at [MAX_STRING] characters, since some
 * (an export's range, a rejected request's path) come from the client as they are.
 */
class Audit(log: Logger) {
    private val log = log.child(NAME)

    fun info(call: Call, event: String, vararg fields: Pair<String, Any?>) = write(LogLevel.INFO, event, call, fields)
    fun warn(call: Call, event: String, vararg fields: Pair<String, Any?>) = write(LogLevel.WARN, event, call, fields)

    /** An event outside any request (the server starting and stopping). */
    fun info(event: String, vararg fields: Pair<String, Any?>) = write(LogLevel.INFO, event, null, fields)

    private fun write(level: LogLevel, event: String, call: Call?, fields: Array<out Pair<String, Any?>>) {
        val all = ArrayList<Pair<String, Any?>>(fields.size + 1)
        if (call != null) all += "client" to call.clientAddress
        for ((k, v) in fields) all += k to if (v is String && v.length > MAX_STRING) v.take(MAX_STRING) + "…" else v
        log.log(level, event, all.toTypedArray())
    }

    companion object {
        const val NAME = "audit"
        const val MAX_STRING = 200
    }
}
