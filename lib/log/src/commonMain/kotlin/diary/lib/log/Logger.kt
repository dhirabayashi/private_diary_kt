package diary.lib.log

import diary.lib.json.JsonWriter
import diary.lib.time.DateTime
import kotlin.time.Clock

enum class LogLevel { DEBUG, INFO, WARN, ERROR }

/** Receives one finished log line (without the trailing newline). Must be thread-safe. */
fun interface LogSink {
    fun write(line: String)
}

/**
 * Structured logger writing JSON Lines (PLAN.md 2.2):
 * `{"time":"…+09:00","level":"INFO","logger":"http","msg":"…", <context fields>, <fields>}`.
 *
 * Field values may be String, Int, Long, Boolean, null or a Throwable (written as type, message and
 * stack trace). Anything else is written with toString(). Never pass diary text (PLAN.md 2.2).
 */
class Logger(
    val name: String,
    private val sink: LogSink,
    private val minLevel: LogLevel = LogLevel.INFO,
    private val clock: Clock = Clock.System,
    private val context: List<Pair<String, Any?>> = emptyList(),
) {
    /** A logger that adds [fields] to every line (e.g. the request ID). */
    fun with(vararg fields: Pair<String, Any?>): Logger = Logger(name, sink, minLevel, clock, context + fields)

    fun child(name: String): Logger = Logger(name, sink, minLevel, clock, context)

    fun isEnabled(level: LogLevel): Boolean = level >= minLevel

    fun debug(msg: String, vararg fields: Pair<String, Any?>) = log(LogLevel.DEBUG, msg, fields)
    fun info(msg: String, vararg fields: Pair<String, Any?>) = log(LogLevel.INFO, msg, fields)
    fun warn(msg: String, vararg fields: Pair<String, Any?>) = log(LogLevel.WARN, msg, fields)
    fun error(msg: String, vararg fields: Pair<String, Any?>) = log(LogLevel.ERROR, msg, fields)

    fun log(level: LogLevel, msg: String, fields: Array<out Pair<String, Any?>>) {
        if (!isEnabled(level)) return
        val w = JsonWriter()
        w.beginObject()
        w.name("time").value(DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339Nano())
        w.name("level").value(level.name)
        w.name("logger").value(name)
        w.name("msg").value(msg)
        for ((k, v) in context) writeField(w, k, v)
        for ((k, v) in fields) writeField(w, k, v)
        w.endObject()
        sink.write(w.toString())
    }

    private fun writeField(w: JsonWriter, key: String, v: Any?) {
        w.name(key)
        when (v) {
            null -> w.nullValue()
            is String -> w.value(v)
            is Int -> w.value(v)
            is Long -> w.value(v)
            is Boolean -> w.value(v)
            is Throwable -> {
                w.beginObject()
                w.name("type").value(v::class.simpleName ?: "Throwable")
                w.name("message").value(v.message ?: "")
                w.name("stack").value(v.stackTraceToString())
                w.endObject()
            }
            else -> w.value(v.toString())
        }
    }
}

/** Collects lines in memory (tests). */
class MemoryLogSink : LogSink {
    private val buffer = ArrayList<String>()
    val lines: List<String> get() = buffer.toList()
    override fun write(line: String) { buffer += line }
}
