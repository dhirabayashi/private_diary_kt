package diary.framework.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConfigReaderTest {
    private enum class Mode { LOCAL, TLS }

    private class Conf(r: ConfigReader) {
        val port = r.int("DIARY_PORT", cli = "port", default = 8080, range = 1..65535)
        val bind = r.string("DIARY_BIND", cli = "bind", default = "127.0.0.1")
        val token = r.string("DIARY_TOKEN", default = "", secret = true)
        val mode = r.choice("DIARY_MODE", default = Mode.LOCAL, values = Mode.entries)
    }

    private fun load(env: Map<String, String>, vararg args: String): Pair<Conf, ConfigReader> {
        val r = ConfigReader(ConfigSource(env, args.toList()))
        val c = Conf(r)
        r.finish()
        return c to r
    }

    @Test
    fun defaultsEnvAndCliPriority() {
        assertEquals(8080, load(emptyMap()).first.port)
        assertEquals(9000, load(mapOf("DIARY_PORT" to "9000")).first.port)
        assertEquals(8080, load(mapOf("DIARY_PORT" to "")).first.port)
        assertEquals(9001, load(mapOf("DIARY_PORT" to "9000"), "--port=9001").first.port)
        assertEquals("0.0.0.0", load(emptyMap(), "--bind", "0.0.0.0").first.bind)
        assertEquals(Mode.TLS, load(mapOf("DIARY_MODE" to "tls")).first.mode)
    }

    @Test
    fun allErrorsAreReportedTogether() {
        val e = assertFailsWith<ConfigException> {
            load(mapOf("DIARY_PORT" to "70000", "DIARY_MODE" to "x"), "--nope=1", "stray")
        }
        assertEquals(4, e.errors.size, e.message)
        assertEquals("DIARY_PORT: invalid value '70000' (expected integer in 1..65535)", e.errors.first { it.startsWith("DIARY_PORT") })
        assertFailsWith<ConfigException> { load(mapOf("DIARY_PORT" to "+80")) }
        assertFailsWith<ConfigException> { load(mapOf("DIARY_PORT" to " 80")) }
    }

    @Test
    fun secretsAreMasked() {
        val (_, r) = load(mapOf("DIARY_TOKEN" to "s3cret"))
        assertEquals("******", r.describe().toMap()["DIARY_TOKEN"])
        val e = assertFailsWith<ConfigException> {
            val reader = ConfigReader(ConfigSource(mapOf("X" to "s3cret"), emptyList()))
            reader.string("X", secret = true, validate = { false }); reader.finish()
        }
        assertEquals(false, e.message!!.contains("s3cret"))
    }
}
