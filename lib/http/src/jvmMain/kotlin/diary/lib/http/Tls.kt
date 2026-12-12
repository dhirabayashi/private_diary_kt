package diary.lib.http

import diary.lib.log.Logger
import java.io.IOException
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A certificate chain and its private key, checked to belong together. */
class TlsIdentity(val key: PrivateKey, val chain: List<X509Certificate>) {
    val leaf: X509Certificate get() = chain[0]
}

/**
 * Reads the PEM files of `tls` mode (PLAN.md 2.4): the chain (leaf first, as certbot's
 * `fullchain.pem`) and a PKCS#8 key (RSA or ECDSA, not encrypted) that only its owner may read.
 */
object TlsFiles {
    fun load(certFile: Path, keyFile: Path): TlsIdentity {
        checkOwnerOnly(keyFile)
        val certBlocks = Pem.parse(readText(certFile)).filter { it.label == "CERTIFICATE" }
        if (certBlocks.isEmpty()) throw PemException("$certFile has no CERTIFICATE block")
        val factory = CertificateFactory.getInstance("X.509")
        val chain = certBlocks.map {
            try {
                factory.generateCertificate(it.der.inputStream()) as X509Certificate
            } catch (e: CertificateException) {
                throw PemException("$certFile: a certificate cannot be read (${e.message})")
            }
        }
        val keyBlocks = Pem.parse(readText(keyFile))
        val keyBlock = keyBlocks.singleOrNull() ?: throw PemException("$keyFile must hold exactly one private key")
        when (keyBlock.label) {
            "PRIVATE KEY" -> {}
            "ENCRYPTED PRIVATE KEY" -> throw PemException("$keyFile is encrypted; encrypted keys are not supported")
            "RSA PRIVATE KEY", "EC PRIVATE KEY" -> throw PemException(
                "$keyFile is not PKCS#8 (BEGIN ${keyBlock.label}); convert it with: openssl pkcs8 -topk8 -nocrypt -in <key> -out <new key>",
            )
            else -> throw PemException("$keyFile: expected BEGIN PRIVATE KEY, found BEGIN ${keyBlock.label}")
        }
        val algorithm = Pkcs8.algorithm(keyBlock.der)
        val key = try {
            KeyFactory.getInstance(algorithm.name).generatePrivate(PKCS8EncodedKeySpec(keyBlock.der))
        } catch (e: java.security.GeneralSecurityException) {
            throw PemException("$keyFile: the private key cannot be read (${e.message})")
        }
        checkStrength(chain[0], certFile)
        checkPair(key, chain[0], algorithm)
        return TlsIdentity(key, chain)
    }

    /** RSA keys of at least this many bits (ASVS 5.0 11.2.3: 128-bit security). */
    const val MIN_RSA_BITS = 3072

    /** EC keys of at least this many bits (P-256 and up). */
    const val MIN_EC_BITS = 256

    /** At least 128-bit security (ASVS 5.0 11.2.3): RSA of [MIN_RSA_BITS], EC of [MIN_EC_BITS]. */
    private fun checkStrength(leaf: X509Certificate, certFile: Path) {
        when (val k = leaf.publicKey) {
            is java.security.interfaces.RSAPublicKey -> {
                val bits = k.modulus.bitLength()
                if (bits < MIN_RSA_BITS) throw PemException(
                    "$certFile: the RSA key has $bits bits; at least $MIN_RSA_BITS are needed (or use an ECDSA key, e.g. certbot's default)",
                )
            }
            is java.security.interfaces.ECPublicKey -> {
                val bits = k.params.curve.field.fieldSize
                if (bits < MIN_EC_BITS) throw PemException("$certFile: the EC key has $bits bits; at least $MIN_EC_BITS are needed (P-256 or larger)")
            }
            else -> throw PemException("$certFile: unsupported key type ${k.algorithm}")
        }
    }

    /** No group or other permission bits: `0600` or `0400` (PLAN.md 2.4). */
    fun checkOwnerOnly(file: Path) {
        val perms = try {
            Files.getPosixFilePermissions(file)
        } catch (_: java.nio.file.NoSuchFileException) {
            throw PemException("$file does not exist")
        }
        val loose = perms - setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        if (loose.isNotEmpty()) throw PemException("$file must be readable by its owner only (chmod 600 $file)")
    }

    private fun readText(file: Path): String = try {
        Files.readAllBytes(file).decodeToString()
    } catch (e: IOException) {
        throw PemException("$file cannot be read (${e.message})")
    }

    /** Signs with the key and verifies with the certificate, so a mismatch fails here and not in handshakes. */
    private fun checkPair(key: PrivateKey, leaf: X509Certificate, algorithm: Pkcs8.Algorithm) {
        val sigAlg = if (algorithm == Pkcs8.Algorithm.RSA) "SHA256withRSA" else "SHA256withECDSA"
        val data = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val ok = try {
            val sig = Signature.getInstance(sigAlg).run { initSign(key); update(data); sign() }
            Signature.getInstance(sigAlg).run { initVerify(leaf.publicKey); update(data); verify(sig) }
        } catch (_: java.security.GeneralSecurityException) {
            false
        }
        if (!ok) throw PemException("the private key does not belong to the first certificate")
    }
}

/**
 * The server's key manager: JSSE's own (PKIX) over an in-memory KeyStore, swapped whole when the
 * certificate is renewed, so new handshakes use the new one and running connections are untouched.
 */
class ReloadingKeyManager(identity: TlsIdentity) : X509ExtendedKeyManager() {
    private val current = AtomicReference(build(identity))

    fun update(identity: TlsIdentity) = current.set(build(identity))

    private fun build(identity: TlsIdentity): X509ExtendedKeyManager {
        val password = CharArray(32).also { val r = SecureRandom(); for (i in it.indices) it[i] = 'a' + r.nextInt(26) }
        val store = KeyStore.getInstance("PKCS12")
        store.load(null, null)
        store.setKeyEntry(ALIAS, identity.key, password, identity.chain.toTypedArray())
        val kmf = KeyManagerFactory.getInstance("PKIX")
        kmf.init(store, password)
        return kmf.keyManagers.filterIsInstance<X509ExtendedKeyManager>().first()
    }

    private val d get() = current.get()

    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?): String? = null
    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = d.getServerAliases(keyType, issuers)
    override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = d.chooseServerAlias(keyType, issuers, socket)
    override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?): String? = d.chooseEngineServerAlias(keyType, issuers, engine)
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = d.getCertificateChain(alias)
    override fun getPrivateKey(alias: String?): PrivateKey? = d.getPrivateKey(alias)

    private companion object {
        const val ALIAS = "diary"
    }
}

object TlsContexts {
    private val TLS13_SUITES = listOf("TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256")

    /** TLS 1.2 is limited to ECDHE with AEAD ciphers (PLAN.md 2.4). */
    private val TLS12_SUITES = listOf(
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
    )

    /**
     * Key exchange groups of at least 128-bit security (ASVS 5.0 11.2.3), the post-quantum hybrid
     * first where the JDK has it. No finite-field groups: no DHE cipher suite is enabled.
     */
    private val GROUPS = listOf("X25519MLKEM768", "x25519", "secp256r1", "x448", "secp384r1", "secp521r1")

    /** TLS 1.3 only, or 1.3 and 1.2 with [allowTls12]. */
    fun server(keyManager: ReloadingKeyManager, allowTls12: Boolean): TlsSettings {
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf(keyManager), null, null)
        val params = context.supportedSSLParameters
        val supported = params.cipherSuites.toSet()
        val groups = (params.namedGroups?.toSet() ?: emptySet()).let { have -> GROUPS.filter { it in have } }
        return if (allowTls12) {
            TlsSettings(context, listOf("TLSv1.3", "TLSv1.2"), (TLS13_SUITES + TLS12_SUITES).filter { it in supported }, groups)
        } else {
            TlsSettings(context, listOf("TLSv1.3"), TLS13_SUITES.filter { it in supported }, groups)
        }
    }
}

/**
 * Notices renewed certificate files (PLAN.md 2.4) by their size and modification time, and loads
 * them without a restart. A failed load keeps the old certificate and is logged; it is tried again
 * on the next change.
 */
class CertificateWatcher(
    private val certFile: Path,
    private val keyFile: Path,
    private val keyManager: ReloadingKeyManager,
    private val log: Logger,
    private val interval: Duration = 60.seconds,
) : AutoCloseable {
    private var last = stamp()
    private val thread = Thread.ofVirtual().name("tls-reload").start(::loop)

    private fun stamp(): List<Any?> = listOf(certFile, keyFile).flatMap { f ->
        try {
            listOf(Files.getLastModifiedTime(f), Files.size(f), Files.readAttributes(f, "unix:ino")["ino"])
        } catch (_: IOException) {
            listOf(null)
        } catch (_: UnsupportedOperationException) {
            listOf(Files.getLastModifiedTime(f), Files.size(f))
        }
    }

    /** Checks once; true if a new certificate was loaded. */
    fun check(): Boolean {
        val now = stamp()
        if (now == last) return false
        last = now
        return try {
            val identity = TlsFiles.load(certFile, keyFile)
            keyManager.update(identity)
            log.info("tls certificate reloaded", "subject" to identity.leaf.subjectX500Principal.name, "not_after" to kotlin.time.Instant.fromEpochMilliseconds(identity.leaf.notAfter.time).toString())
            true
        } catch (e: PemException) {
            log.error("tls certificate reload failed; keeping the old one", "error" to e.message)
            false
        }
    }

    private fun loop() {
        while (true) {
            try {
                Thread.sleep(interval.inWholeMilliseconds)
            } catch (_: InterruptedException) {
                return
            }
            check()
        }
    }

    override fun close() = thread.interrupt()
}
