package diary.lib.http

import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** TLS on the real server (PLAN.md 2.4 `tls` mode). Keys and certificates are made with openssl, a test tool. */
class TlsTest {
    private val dir: Path = createTempDirectory("tls")
    private val servers = ArrayList<HttpServer>()
    private val log = MemoryLogSink()

    @AfterTest
    fun tearDown() {
        servers.forEach { it.stop(1.seconds) }
        dir.toFile().deleteRecursively()
    }

    private fun openssl(vararg args: String) {
        val p = ProcessBuilder(listOf("openssl") + args).directory(dir.toFile()).redirectErrorStream(true).start()
        val out = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "openssl ${args.joinToString(" ")}: $out" }
    }

    private fun ownerOnly(p: Path) = Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"))

    /** `<name>.crt` and `<name>.key` (PKCS#8, 0600); `<name>.raw` is the key as first generated (SEC1 for EC). */
    private fun identity(name: String, ec: Boolean = true, rsaBits: Int = 3072, curve: String = "prime256v1"): Pair<Path, Path> {
        if (ec) openssl("ecparam", "-name", curve, "-genkey", "-noout", "-out", "$name.raw")
        else openssl("genrsa", "-out", "$name.raw", rsaBits.toString())
        openssl("pkcs8", "-topk8", "-nocrypt", "-in", "$name.raw", "-out", "$name.key")
        openssl("req", "-x509", "-new", "-key", "$name.key", "-out", "$name.crt", "-days", "2", "-subj", "/CN=$name")
        ownerOnly(dir.resolve("$name.key"))
        return dir.resolve("$name.crt") to dir.resolve("$name.key")
    }

    private fun start(tls: TlsSettings, headerTimeout: kotlin.time.Duration = 10.seconds): Int {
        val s = HttpServer(
            HttpServerConfig(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), headerTimeout = headerTimeout, tls = tls),
            { r -> HttpResponse.text(200, "hello ${r.path}") }, Logger("t", log),
        ).start()
        servers += s
        return (s.localAddress as InetSocketAddress).port
    }

    /** A client that trusts exactly [cert]. */
    private fun client(cert: Path, protocols: Array<String> = arrayOf("TLSv1.3"), suites: Array<String>? = null, port: Int): SSLSocket {
        val x = CertificateFactory.getInstance("X.509").generateCertificate(Files.newInputStream(cert))
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", x) }
        val tmf = TrustManagerFactory.getInstance("PKIX").apply { init(ks) }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        val s = ctx.socketFactory.createSocket(InetAddress.getLoopbackAddress(), port) as SSLSocket
        s.soTimeout = 5000
        s.enabledProtocols = protocols
        suites?.let { s.enabledCipherSuites = it }
        return s
    }

    private fun SSLSocket.get(path: String): String {
        outputStream.write("GET $path HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".encodeToByteArray())
        outputStream.flush()
        return inputStream.readAllBytes().decodeToString()
    }

    private fun settings(cert: Path, key: Path, tls12: Boolean = false) = TlsContexts.server(ReloadingKeyManager(TlsFiles.load(cert, key)), tls12)

    @Test
    fun servesHttpsWithTls13AndEcdsaOrRsaKeys() {
        for (ec in listOf(true, false)) {
            val (cert, key) = identity(if (ec) "ec" else "rsa", ec)
            val port = start(settings(cert, key))
            client(cert, port = port).use { s ->
                assertTrue(s.get("/a").let { it.startsWith("HTTP/1.1 200") && it.endsWith("hello /a\n") })
                assertEquals("TLSv1.3", s.session.protocol)
            }
        }
    }

    @Test
    fun tls12OnlyWhenAllowedAndOnlyWithAeadSuites() {
        val (cert, key) = identity("ec")
        val strict = start(settings(cert, key))
        assertFailsWith<SSLHandshakeException> { client(cert, arrayOf("TLSv1.2"), port = strict).use { it.get("/") } }
        val relaxed = start(settings(cert, key, tls12 = true))
        client(cert, arrayOf("TLSv1.2"), port = relaxed).use { s ->
            assertTrue(s.get("/").startsWith("HTTP/1.1 200"))
            assertEquals("TLSv1.2", s.session.protocol)
            assertContains(s.session.cipherSuite, "ECDHE")
            assertTrue(s.session.cipherSuite.contains("GCM") || s.session.cipherSuite.contains("CHACHA20"), s.session.cipherSuite)
        }
        assertFailsWith<SSLHandshakeException> {
            client(cert, arrayOf("TLSv1.2"), arrayOf("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256"), port = relaxed).use { it.get("/") }
        }
    }

    @Test
    fun aRenewedCertificateIsUsedWithoutARestartAndABadOneIsNot() {
        val (cert, key) = identity("first")
        val km = ReloadingKeyManager(TlsFiles.load(cert, key))
        val port = start(TlsContexts.server(km, false))
        val watcher = CertificateWatcher(cert, key, km, Logger("t", log), interval = 1.seconds * 3600)
        try {
            assertFalse(watcher.check(), "nothing changed")
            val (cert2, key2) = identity("second")
            // A half-written renewal (new certificate, old key) is refused; the old one stays.
            cert.writeText(cert2.readText())
            assertFalse(watcher.check())
            assertTrue(log.lines.any { "reload failed" in it })
            client(cert2, port = port).use { s -> assertFailsWith<SSLHandshakeException> { s.get("/") } }
            key.writeText(key2.readText())
            ownerOnly(key)
            assertTrue(watcher.check())
            client(cert2, port = port).use { s -> assertTrue(s.get("/").startsWith("HTTP/1.1 200")) }
            assertEquals("CN=second", (client(cert2, port = port).use { it.startHandshake(); it.session.peerCertificates[0] } as X509Certificate).subjectX500Principal.name)
        } finally {
            watcher.close()
        }
    }

    @Test
    fun plainHttpAndSilentClientsAreDroppedAndTheServerGoesOn() {
        val (cert, key) = identity("ec")
        val port = start(settings(cert, key), headerTimeout = 300.milliseconds)
        Socket(InetAddress.getLoopbackAddress(), port).use { s ->
            s.soTimeout = 5000
            s.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".encodeToByteArray())
            val got = try { s.getInputStream().readAllBytes() } catch (_: java.io.IOException) { ByteArray(0) }
            assertFalse(got.decodeToString().contains("hello"))
        }
        Socket(InetAddress.getLoopbackAddress(), port).use { s ->
            s.soTimeout = 5000
            val start = System.nanoTime()
            val n = try { s.getInputStream().read() } catch (_: java.io.IOException) { -1 }
            assertEquals(-1, n, "a client that never starts the handshake is closed")
            assertTrue(System.nanoTime() - start < 3_000_000_000L)
        }
        client(cert, port = port).use { assertTrue(it.get("/").startsWith("HTTP/1.1 200")) }
    }

    @Test
    fun keyAndCertificateFilesAreChecked() {
        val (cert, key) = identity("ec")
        val (otherCert, _) = identity("other")
        fun error(c: Path, k: Path) = assertFailsWith<PemException> { TlsFiles.load(c, k) }.message!!

        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-r--r--"))
        assertContains(error(cert, key), "chmod 600")
        ownerOnly(key)
        assertContains(error(otherCert, key), "does not belong")

        val sec1 = dir.resolve("ec.raw").also(::ownerOnly)
        assertContains(error(cert, sec1), "openssl pkcs8 -topk8")
        openssl("pkcs8", "-topk8", "-in", "ec.raw", "-out", "enc.key", "-passout", "pass:secret")
        assertContains(error(cert, dir.resolve("enc.key").also(::ownerOnly)), "encrypted")
        assertContains(error(key, key), "no CERTIFICATE")
        assertContains(error(cert, dir.resolve("missing.key")), "does not exist")
        val two = dir.resolve("two.key").also { it.writeText(key.readText() + key.readText()); ownerOnly(it) }
        assertContains(error(cert, two), "exactly one")
    }

    @Test
    fun keysWeakerThan128BitSecurityAreRefused() {
        // ASVS 5.0 11.2.3: RSA 2048 (about 112 bits) and P-224 fall short.
        val (rsaCert, rsaKey) = identity("rsa2048", ec = false, rsaBits = 2048)
        assertContains(assertFailsWith<PemException> { TlsFiles.load(rsaCert, rsaKey) }.message!!, "at least 3072")
        val (ecCert, ecKey) = identity("p224", curve = "secp224r1")
        assertContains(assertFailsWith<PemException> { TlsFiles.load(ecCert, ecKey) }.message!!, "at least 256")
        val (p384Cert, p384Key) = identity("p384", curve = "secp384r1")
        TlsFiles.load(p384Cert, p384Key)
    }

    @Test
    fun onlyStrongKeyExchangeGroupsAreOfferedAndFailedHandshakesAreLogged() {
        val (cert, key) = identity("ec")
        val tls = settings(cert, key)
        val groups = tls.namedGroups!!
        assertTrue(groups.isNotEmpty())
        assertTrue(groups.none { it.startsWith("ffdhe") || it == "secp224r1" }, groups.toString())
        val port = start(tls)
        // A client that offers only a group the server does not take cannot complete the handshake.
        assertFailsWith<javax.net.ssl.SSLException> {
            client(cert, port = port).use { s -> s.sslParameters = s.sslParameters.also { it.namedGroups = arrayOf("ffdhe2048") }; s.get("/") }
        }
        val deadline = System.nanoTime() + 3_000_000_000L
        while (log.lines.none { "tls handshake failed" in it } && System.nanoTime() < deadline) Thread.sleep(20)
        assertTrue(log.lines.any { "tls handshake failed" in it && "\"remote\"" in it }, log.lines.toString())
    }

    @Test
    fun pemBlocksAreReadStrictly() {
        val blocks = Pem.parse("junk\n-----BEGIN A-----\r\nAAEC\nAw==\n-----END A-----\nmore\n-----BEGIN B-----\nBA==\n-----END B-----\n")
        assertEquals(listOf("A", "B"), blocks.map { it.label })
        assertEquals(listOf<Byte>(0, 1, 2, 3), blocks[0].der.toList())
        assertContains(assertFailsWith<PemException> { Pem.parse("-----BEGIN A-----\nAA==\n") }.message!!, "no END")
        assertContains(assertFailsWith<PemException> { Pem.parse("-----BEGIN A-----\nAA==\n-----END B-----\n") }.message!!, "ends with")
        assertContains(assertFailsWith<PemException> { Pem.parse("-----BEGIN A-----\n!!\n-----END A-----\n") }.message!!, "Base64")
        assertContains(assertFailsWith<PemException> { Pem.parse("-----BEGIN RSA PRIVATE KEY-----\nProc-Type: 4,ENCRYPTED\nAA==\n-----END RSA PRIVATE KEY-----\n") }.message!!, "headers")
        assertFailsWith<PemException> { Pkcs8.algorithm(byteArrayOf(0x30, 0x05, 0x02, 0x01)) }
        assertFailsWith<PemException> { Pkcs8.algorithm(ByteArray(0)) }
    }

    @Test
    fun servesOnAUnixDomainSocketAndRemovesItOnStop() {
        val path = dir.resolve("diary.sock")
        val s = HttpServer(HttpServerConfig(UnixDomainSocketAddress.of(path)), { r -> HttpResponse.text(200, "via ${r.remoteAddress}") }, Logger("t", log)).start()
        try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
                ch.connect(UnixDomainSocketAddress.of(path))
                ch.write(ByteBuffer.wrap("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".encodeToByteArray()))
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteBuffer.allocate(4096)
                while (ch.read(buf.clear()) > 0) out.write(buf.array(), 0, buf.position())
                val text = out.toString(Charsets.UTF_8)
                assertTrue(text.startsWith("HTTP/1.1 200") && text.endsWith("via unix\n"), text)
            }
        } finally {
            s.stop(1.seconds)
        }
        assertFalse(Files.exists(path))
    }
}
