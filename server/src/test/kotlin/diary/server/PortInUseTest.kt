package diary.server

import diary.lib.security.PasswordHash
import diary.lib.db.Database
import diary.lib.db.open
import diary.server.auth.AuthService
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/** The real `main` in its own process: a port in use ends it with one line that says so. */
class PortInUseTest {
    private val dir = createTempDirectory("port-in-use")
    private val db = dir.resolve("diary.db")
    private val loopback = InetAddress.getByName("127.0.0.1")

    private fun run(command: List<String>, env: Map<String, String> = emptyMap()): Pair<Int?, String> {
        val out = Files.createTempFile(dir, "out", ".txt")
        val p = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(out.toFile())
        p.environment().keys.removeAll { it.startsWith("DIARY_") }
        p.environment().putAll(env)
        val process = p.start()
        val exited = process.waitFor(20, TimeUnit.SECONDS)
        if (!exited) process.destroyForcibly().waitFor()
        return (if (exited) process.exitValue() else null) to out.readText()
    }

    private fun main(vararg env: Pair<String, String>) = run(
        listOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), "diary.server.MainKt"),
        mapOf("DIARY_DB_PATH" to "$db", "DIARY_IMAGE_DIR" to "${dir.resolve("images")}") + env,
    )

    private fun assertSaysSo(result: Pair<Int?, String>, port: Int) {
        val (code, out) = result
        assertEquals(1, code, out)
        assertEquals(1, out.lines().count { "\"level\":\"ERROR\"" in it && "cannot listen on 127.0.0.1:$port" in it }, out)
        assertFalse("Exception in thread" in out, out)
        assertTrue("server.stopped" in out, "it stopped in order: $out")
    }

    @Test
    fun theMainPort() = ServerSocket(0, 1, loopback).use { taken ->
        assertSaysSo(main("DIARY_PORT" to "${taken.localPort}"), taken.localPort)
    }

    @Test
    fun theRedirectPort() {
        val key = dir.resolve("key.pem")
        val cert = dir.resolve("cert.pem")
        val (made, output) = run(listOf("openssl", "req", "-x509", "-newkey", "rsa:3072", "-nodes", "-subj", "/CN=diary.example", "-days", "30", "-keyout", "$key", "-out", "$cert"))
        assertEquals(0, made, output)
        Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
        Database.open("$db").use {
            val auth = AuthService(openDataStore(it, Clock.System), Clock.System, cost = PasswordHash.Cost(32, 1, 1))
            auth.setPassword("a long enough password".toCharArray())
            auth.setTotp(ByteArray(20) { b -> b.toByte() })
        }
        val free = ServerSocket(0, 1, loopback).use { it.localPort }
        ServerSocket(0, 1, loopback).use { taken ->
            assertSaysSo(main("DIARY_MODE" to "tls", "DIARY_PORT" to "$free", "DIARY_HOSTS" to "diary.example",
                "DIARY_TLS_CERT" to "$cert", "DIARY_TLS_KEY" to "$key", "DIARY_HTTP_REDIRECT_PORT" to "${taken.localPort}"), taken.localPort)
        }
    }
}
