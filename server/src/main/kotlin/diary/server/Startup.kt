package diary.server

import diary.framework.web.HttpsRedirect
import diary.lib.http.CertificateWatcher
import diary.lib.http.HttpServerConfig
import diary.lib.http.PemException
import diary.lib.http.ReloadingKeyManager
import diary.lib.http.TlsContexts
import diary.lib.http.TlsFiles
import diary.lib.log.Logger
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days

/** A reason not to start, for the operator. */
class StartupException(message: String) : Exception(message)

/** What the server listens on in the configured mode (PLAN.md 2.4). */
class Listeners(
    val main: HttpServerConfig,
    /** `tls` mode's plain-HTTP port, which only redirects. */
    val redirect: Pair<HttpServerConfig, HttpsRedirect>?,
    /** Reloads renewed certificates (`tls` mode). */
    val watcher: CertificateWatcher?,
    /** A Unix domain socket to restrict to its owner once it exists. */
    val socket: Path?,
)

object Startup {
    fun listeners(config: AppConfig, log: Logger, clock: Clock = Clock.System): Listeners = when (config.mode) {
        Mode.LOCAL -> Listeners(HttpServerConfig(InetSocketAddress(config.bindAddress, config.port)), null, null, null)
        Mode.TLS -> {
            val cert = Path.of(config.tlsCert)
            val key = Path.of(config.tlsKey)
            val identity = try {
                TlsFiles.load(cert, key)
            } catch (e: PemException) {
                throw StartupException("cannot use the TLS certificate: ${e.message}")
            }
            val notAfter = kotlin.time.Instant.fromEpochMilliseconds(identity.leaf.notAfter.time)
            when {
                notAfter < clock.now() -> log.warn("the TLS certificate has expired", "not_after" to notAfter.toString())
                notAfter - clock.now() < 14.days -> log.warn("the TLS certificate expires soon", "not_after" to notAfter.toString())
            }
            val km = ReloadingKeyManager(identity)
            val tls = TlsContexts.server(km, allowTls12 = config.tls12)
            val redirect = if (config.httpRedirectPort == 0) null else
                HttpServerConfig(InetSocketAddress(config.bindAddress, config.httpRedirectPort)) to HttpsRedirect(config.hosts, config.port) { r ->
                    // Pages only: API calls and images in plain text are refused (ASVS 5.0 4.1.2).
                    (r.method == "GET" || r.method == "HEAD") && !r.path.startsWith("/api/") && !r.path.startsWith("/data/")
                }
            Listeners(
                HttpServerConfig(InetSocketAddress(config.bindAddress, config.port), tls = tls),
                redirect,
                CertificateWatcher(cert, key, km, log.child("tls")),
                null,
            )
        }
        Mode.PROXY -> if (config.socket.isNotEmpty()) {
            val path = Path.of(config.socket).toAbsolutePath()
            clearStaleSocket(path)
            Listeners(HttpServerConfig(UnixDomainSocketAddress.of(path)), null, null, path)
        } else {
            Listeners(HttpServerConfig(InetSocketAddress(config.bindAddress, config.port)), null, null, null)
        }
    }

    /**
     * A socket file left by a server that did not stop cleanly is removed; one that a running server
     * answers on, or any other kind of file, stops the start.
     */
    private fun clearStaleSocket(path: Path) {
        if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        if (!Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS).isOther) throw StartupException("$path exists and is not a socket")
        val inUse = try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { it.connect(UnixDomainSocketAddress.of(path)) }
            true
        } catch (_: IOException) {
            false
        }
        if (inUse) throw StartupException("$path is in use by another server")
        Files.delete(path)
    }

    /** The socket file: owner only (the proxy runs as the same user, or the operator widens it). */
    fun restrictSocket(path: Path) {
        Files.setPosixFilePermissions(path, setOf(java.nio.file.attribute.PosixFilePermission.OWNER_READ, java.nio.file.attribute.PosixFilePermission.OWNER_WRITE))
    }
}
