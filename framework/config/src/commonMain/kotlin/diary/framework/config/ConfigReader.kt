package diary.framework.config

/**
 * Where settings come from. Priority is fixed: CLI argument > environment variable > default.
 * An environment variable set to the empty string is treated as unset.
 */
class ConfigSource(val env: Map<String, String>, val args: List<String>)

class ConfigException(val errors: List<String>) :
    Exception("invalid configuration:\n" + errors.joinToString("\n") { "  - $it" })

/**
 * Typed settings (PLAN.md 2.5). Declare them as properties of a class that takes a reader, then call
 * [finish] once: every problem is reported together.
 *
 * ```
 * class AppConfig(r: ConfigReader) {
 *     val port = r.int("DIARY_PORT", cli = "port", default = 8080, range = 1..65535)
 * }
 * val reader = ConfigReader(source); val config = AppConfig(reader); reader.finish()
 * ```
 * CLI arguments are `--name=value` or `--name value`.
 */
class ConfigReader(source: ConfigSource) {
    private val env = source.env
    private val cliValues = HashMap<String, String>()
    private val errors = ArrayList<String>()
    private val usedCli = HashSet<String>()
    private val described = ArrayList<Pair<String, String>>()

    init {
        var i = 0
        val args = source.args
        while (i < args.size) {
            val a = args[i]
            if (!a.startsWith("--") || a.length == 2) { errors += "unexpected argument '$a'"; i++; continue }
            val body = a.substring(2)
            if ('=' in body) {
                cliValues[body.substringBefore('=')] = body.substringAfter('=')
            } else if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
                cliValues[body] = args[i + 1]; i++
            } else {
                errors += "missing value for '--$body'"
            }
            i++
        }
    }

    /** Raw lookup with the fixed priority; also records where the value came from. */
    private fun raw(env: String, cli: String?): Pair<String, String>? {
        if (cli != null) {
            usedCli += cli
            cliValues[cli]?.let { return it to "--$cli" }
        }
        // An empty variable counts as unset, like the original server's getenv (PLAN.md 1.4).
        this.env[env]?.takeIf { it.isNotEmpty() }?.let { return it to env }
        return null
    }

    private fun label(env: String, cli: String?) = if (cli != null) "$env / --$cli" else env

    fun <T> value(
        env: String,
        cli: String? = null,
        default: T?,
        secret: Boolean = false,
        parse: (String) -> T?,
        expected: String,
        placeholder: T,
    ): T {
        val found = raw(env, cli)
        val result: T = when {
            found == null && default == null -> { errors += "${label(env, cli)} is required ($expected)"; placeholder }
            found == null -> default!!
            else -> parse(found.first) ?: run {
                errors += "${found.second}: invalid value${if (secret) "" else " '${found.first}'"} (expected $expected)"
                placeholder
            }
        }
        described += label(env, cli) to if (secret) "******" else result.toString()
        return result
    }

    fun string(env: String, cli: String? = null, default: String? = null, secret: Boolean = false, validate: (String) -> Boolean = { true }): String =
        value(env, cli, default, secret, { if (validate(it)) it else null }, "text", "")

    fun int(env: String, cli: String? = null, default: Int? = null, range: IntRange = Int.MIN_VALUE..Int.MAX_VALUE): Int =
        value(env, cli, default, false, { s -> s.toIntOrNull()?.takeIf { it in range && s.all { c -> c in '0'..'9' || c == '-' } } },
            "integer in ${range.first}..${range.last}", range.first)

    fun long(env: String, cli: String? = null, default: Long? = null, range: LongRange = Long.MIN_VALUE..Long.MAX_VALUE): Long =
        value(env, cli, default, false, { s -> s.toLongOrNull()?.takeIf { it in range && s.all { c -> c in '0'..'9' || c == '-' } } },
            "integer in ${range.first}..${range.last}", range.first)

    fun boolean(env: String, cli: String? = null, default: Boolean? = null): Boolean =
        value(env, cli, default, false, { when (it) { "true" -> true; "false" -> false; else -> null } }, "true or false", false)

    fun <E : Enum<E>> choice(env: String, cli: String? = null, default: E?, values: List<E>, name: (E) -> String = { it.name.lowercase() }): E =
        value(env, cli, default, false, { s -> values.firstOrNull { name(it) == s } }, values.joinToString(" | ", transform = name), values.first())

    /** Adds a cross-field check; [message] is reported if [ok] is false. */
    fun check(ok: Boolean, message: () -> String) { if (!ok) errors += message() }

    /** Throws [ConfigException] listing every problem (including unknown CLI options). */
    fun finish() {
        val unknown = cliValues.keys - usedCli
        val all = errors + unknown.sorted().map { "unknown option '--$it'" }
        if (all.isNotEmpty()) throw ConfigException(all)
    }

    /** Effective settings for the startup log, with secrets masked. */
    fun describe(): List<Pair<String, String>> = described.toList()
}
