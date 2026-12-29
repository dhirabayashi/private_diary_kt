package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.lib.security.PasswordHash
import diary.lib.db.Database
import diary.lib.db.open
import diary.server.auth.AuthService
import java.io.ByteArrayOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The startup checks of PLAN.md 2.4 ("安全側の起動チェック") and `diary passwd`. */
class ModeConfigTest {
    private fun config(vararg env: Pair<String, String>): AppConfig {
        val r = ConfigReader(ConfigSource(env.toMap(), emptyList()))
        return AppConfig(r).also { r.finish() }
    }

    private fun errors(vararg env: Pair<String, String>): String = assertFailsWith<ConfigException> { config(*env) }.message!!

    @Test
    fun localIsTheDefaultAndStaysOnThisMachine() {
        val c = config()
        assertEquals(Mode.LOCAL, c.mode)
        assertFalse(c.auth, "no login on this Mac unless asked for")
        assertTrue(config("DIARY_AUTH" to "on").auth)
        assertTrue(config("DIARY_MODE" to "proxy", "DIARY_HOSTS" to "diary.example", "DIARY_SOCKET" to "/tmp/s").auth, "always on elsewhere")
        assertEquals(listOf("localhost", "127.0.0.1", "[::1]"), c.hosts)
        assertTrue("loopback" in errors("DIARY_BIND" to "0.0.0.0"))
        assertTrue("loopback" in errors("DIARY_BIND" to "192.168.1.10"))
        config("DIARY_BIND" to "::1", "DIARY_AUTH" to "off")
        assertTrue("DIARY_TLS_CERT is not used in local mode" in errors("DIARY_TLS_CERT" to "c.pem"))
        assertTrue("DIARY_TRUSTED_PROXIES is not used" in errors("DIARY_TRUSTED_PROXIES" to "127.0.0.1"))
        assertTrue("DIARY_HSTS_SUBDOMAINS is not used" in errors("DIARY_HSTS_SUBDOMAINS" to "true"), "no HSTS over plain HTTP")
    }

    @Test
    fun tlsNeedsItsFilesHostsAndALogin() {
        val e = errors("DIARY_MODE" to "tls", "DIARY_BIND" to "0.0.0.0")
        assertTrue("DIARY_TLS_CERT and DIARY_TLS_KEY" in e && "DIARY_HOSTS" in e, e)
        val ok = arrayOf("DIARY_MODE" to "tls", "DIARY_BIND" to "0.0.0.0", "DIARY_TLS_CERT" to "c.pem", "DIARY_TLS_KEY" to "k.pem", "DIARY_HOSTS" to "diary.example, 192.168.1.10")
        assertEquals(listOf("diary.example", "192.168.1.10"), config(*ok).hosts)
        assertTrue("only allowed in local mode" in errors(*ok, "DIARY_AUTH" to "off"))
        assertTrue("must differ" in errors(*ok, "DIARY_HTTP_REDIRECT_PORT" to "8080"))
        assertTrue("DIARY_SOCKET is not used" in errors(*ok, "DIARY_SOCKET" to "/tmp/s"))
        assertTrue("DIARY_HOSTS" in errors(*ok, "DIARY_HOSTS" to "diary.example:8443"), "no ports in host names")
        assertTrue("DIARY_HOSTS" in errors(*ok, "DIARY_HOSTS" to "http://diary.example"))
    }

    @Test
    fun proxyListensOnLoopbackOrASocketAndNamesItsProxies() {
        val base = arrayOf("DIARY_MODE" to "proxy", "DIARY_HOSTS" to "diary.example")
        assertTrue("DIARY_TRUSTED_PROXIES" in errors(*base))
        config(*base, "DIARY_TRUSTED_PROXIES" to "127.0.0.1, ::1")
        config(*base, "DIARY_SOCKET" to "/tmp/diary.sock")
        assertTrue("loopback" in errors(*base, "DIARY_TRUSTED_PROXIES" to "10.0.0.1", "DIARY_BIND" to "10.0.0.2"))
        assertTrue("DIARY_TRUSTED_PROXIES" in errors(*base, "DIARY_TRUSTED_PROXIES" to "proxy.local"))
        assertTrue("DIARY_TLS_CERT is not used" in errors(*base, "DIARY_SOCKET" to "/tmp/s", "DIARY_TLS_CERT" to "c.pem"))
        assertTrue("only allowed in local mode" in errors(*base, "DIARY_SOCKET" to "/tmp/s", "DIARY_AUTH" to "off"))
        assertTrue("DIARY_MODE" in errors("DIARY_MODE" to "public"))
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun passwdSetsTheHashAndRefusesWeakOrBusyCases() {
        val dir = createTempDirectory("passwd")
        try {
            val db = dir.resolve("diary.db").toString()
            fun run(input: String, prompt: ((String) -> CharArray?)? = null): Pair<Int, String> {
                val out = ByteArrayOutputStream()
                val err = ByteArrayOutputStream()
                val code = PasswordCommand(input.encodeToByteArray().inputStream(), out, err, prompt).run(listOf("--db", db), emptyMap())
                return code to (out.toString(Charsets.UTF_8) + err.toString(Charsets.UTF_8))
            }
            assertEquals(1 to "エラー: パスワードは12文字以上にしてください\n", run("short\n"))
            // ASVS 5.0 6.2.4, 6.2.12: on the common and breached list, in any case.
            assertEquals(1 to "エラー: よく使われるパスワード（漏えいしたパスワードの一覧にあるもの）は使えません\n", run("PasswordPassword\n"))
            // ASVS 5.0 6.2.11: the app's own names.
            assertEquals(1 to "エラー: パスワードに「diary」を含めないでください（このアプリの名前で、推測されやすい語です）\n", run("my Diary is private\n"))
            assertEquals(1, run("わたしの日記のパスワード\n").first)
            assertEquals(0, run("a long enough password\r\n").first)
            val answers = ArrayDeque(listOf("another password!", "another passw0rd!"))
            assertEquals(1 to "エラー: 入力が一致しません\n", run("", { answers.removeFirst().toCharArray() }))
            Database.open(db).use { d ->
                val auth = AuthService(openDataStore(d, kotlin.time.Clock.System))
                val hash = auth.storedHash()!!
                assertTrue(hash.startsWith("\$argon2id\$v=19\$m=${PasswordHash.DEFAULT.memoryKiB},"))
                assertTrue(PasswordHash.verify("a long enough password".toCharArray(), hash))
                val (code, text) = run("yet another password\n")
                assertEquals(1, code)
                assertTrue("使用中" in text, text)
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
