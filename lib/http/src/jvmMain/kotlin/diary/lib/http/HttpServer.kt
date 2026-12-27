package diary.lib.http

import diary.lib.log.Logger
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class HttpServerConfig(
    val address: SocketAddress,
    val maxConnections: Int = 256,
    /** The whole request head must arrive within this time after its first byte. */
    val headerTimeout: Duration = 10.seconds,
    /** Each read of the request body must make progress within this time. */
    val bodyTimeout: Duration = 30.seconds,
    /** Each write of the response must make progress within this time. */
    val writeTimeout: Duration = 30.seconds,
    /** A keep-alive connection is closed after this long without a new request. */
    val idleTimeout: Duration = 60.seconds,
    val connection: HttpConnectionConfig = HttpConnectionConfig(),
    /** Serve HTTPS with these settings instead of plain HTTP. */
    val tls: TlsSettings? = null,
)

/**
 * TLS on accepted connections (PLAN.md 2.4: JSSE, not our own). The handshake must finish within the
 * header timeout. [context] may swap its certificate underneath (a reloading key manager).
 */
class TlsSettings(
    val context: SSLContext,
    val protocols: List<String>,
    /** null: the JDK's defaults for [protocols]. */
    val cipherSuites: List<String>? = null,
    /** Key exchange groups; null: the JDK's defaults. */
    val namedGroups: List<String>? = null,
)

/**
 * HTTP/1.1 server on blocking NIO channels, one virtual thread per connection (PLAN.md 2.2).
 *
 * Timeouts are deadlines checked by a reaper thread that closes overdue channels; that interrupts both
 * blocked reads and blocked writes, which socket read timeouts alone cannot do.
 */
class HttpServer(
    private val config: HttpServerConfig,
    private val handler: HttpHandler,
    private val log: Logger,
) : AutoCloseable {
    private val server: ServerSocketChannel =
        if (config.address is UnixDomainSocketAddress) ServerSocketChannel.open(StandardProtocolFamily.UNIX) else ServerSocketChannel.open()
    private val permits = Semaphore(config.maxConnections)
    private val connections = ConcurrentHashMap.newKeySet<Conn>()
    private val draining = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private lateinit var acceptThread: Thread
    private lateinit var reaperThread: Thread

    /** The bound address (useful with port 0). */
    val localAddress: SocketAddress get() = server.localAddress

    /** Throws an [IOException] that names the address when it cannot be listened on (a port in use, say). */
    fun start(): HttpServer {
        try {
            server.bind(config.address, 128)
        } catch (e: IOException) {
            server.close()
            throw IOException("cannot listen on ${describe(config.address)}: ${e.message}", e)
        }
        acceptThread = Thread.ofPlatform().name("http-accept").daemon(false).start(::acceptLoop)
        reaperThread = Thread.ofVirtual().name("http-reaper").start(::reapLoop)
        log.info("listening", "address" to describe(server.localAddress), "tls" to (config.tls != null))
        return this
    }

    private fun acceptLoop() {
        while (!draining.get()) {
            try {
                permits.acquire()
            } catch (_: InterruptedException) {
                return
            }
            val ch = try {
                server.accept()
            } catch (e: IOException) {
                permits.release()
                if (!draining.get()) log.warn("accept failed", "error" to e)
                if (!server.isOpen) return else continue
            }
            val conn = Conn(ch)
            connections += conn
            Thread.ofVirtual().name("http-conn").start {
                try {
                    conn.serve()
                } finally {
                    conn.lingerAndClose()
                    connections -= conn
                    permits.release()
                }
            }
        }
    }

    private fun reapLoop() {
        while (!stopped.get()) {
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return
            }
            val now = System.nanoTime()
            for (c in connections) {
                val d = c.deadline
                if (d != NO_DEADLINE && now - d > 0) {
                    log.debug("connection timed out", "phase" to c.phase)
                    c.close()
                }
                // While draining, close connections that are idle between requests.
                if (draining.get() && c.phase == Phase.IDLE) c.close()
            }
        }
    }

    /**
     * Graceful shutdown (PLAN.md 2.5): stop accepting, let in-flight requests finish (their responses
     * carry `Connection: close`), close idle connections, and force-close whatever is left after [grace].
     */
    fun stop(grace: Duration = 10.seconds) {
        if (!draining.compareAndSet(false, true)) return
        server.close()
        if (!::reaperThread.isInitialized) { // never started: nothing to wait for, and the socket file is not ours
            stopped.set(true)
            return
        }
        (config.address as? UnixDomainSocketAddress)?.let { try { java.nio.file.Files.deleteIfExists(it.path) } catch (_: IOException) {} }
        acceptThread.interrupt()
        val end = System.nanoTime() + grace.inWholeNanoseconds
        while (connections.isNotEmpty() && System.nanoTime() - end < 0) {
            connections.filter { it.phase == Phase.IDLE }.forEach { it.close() }
            Thread.sleep(20)
        }
        connections.forEach { it.close() }
        permits.tryAcquire(config.maxConnections, 2, TimeUnit.SECONDS)
        stopped.set(true)
        reaperThread.interrupt()
        log.info("stopped")
    }

    override fun close() = stop()

    private enum class Phase { IDLE, HEAD, BODY, HANDLER, WRITE }

    private inner class Conn(private val ch: SocketChannel) : ConnectionHooks {
        @Volatile var deadline: Long = NO_DEADLINE
        @Volatile var phase: Phase = Phase.IDLE
        private var progressWindow: Duration = config.idleTimeout

        private fun enter(p: Phase, timeout: Duration?) {
            phase = p
            progressWindow = timeout ?: Duration.ZERO
            deadline = if (timeout == null) NO_DEADLINE else System.nanoTime() + timeout.inWholeNanoseconds
        }

        override fun awaitingRequest() = enter(Phase.IDLE, config.idleTimeout)
        override fun readingHead() = enter(Phase.HEAD, config.headerTimeout)
        override fun readingBody() { if (phase != Phase.BODY) enter(Phase.BODY, config.bodyTimeout) }
        override fun handling() = enter(Phase.HANDLER, null)
        override fun writing() { if (phase != Phase.WRITE) enter(Phase.WRITE, config.writeTimeout) }
        override fun progress() {
            if (phase == Phase.BODY || phase == Phase.WRITE) deadline = System.nanoTime() + progressWindow.inWholeNanoseconds
        }
        override val draining: Boolean get() = this@HttpServer.draining.get()

        /** The TLS layer over [ch], once the handshake is done; null for plain HTTP. */
        private var ssl: SSLSocket? = null

        fun serve() {
            val remote = try { describe(ch.remoteAddress) } catch (_: IOException) { "?" }
            try {
                val (source, sink) = when (val tls = config.tls) {
                    null -> ChannelSource(ch) to ChannelSink(ch)
                    else -> {
                        enter(Phase.HEAD, config.headerTimeout) // the reaper ends a slow handshake
                        val s = tls.context.socketFactory.createSocket(ch.socket(), null as InputStream?, false) as SSLSocket
                        s.enabledProtocols = tls.protocols.toTypedArray()
                        tls.cipherSuites?.let { s.enabledCipherSuites = it.toTypedArray() }
                        tls.namedGroups?.let { g -> s.sslParameters = s.sslParameters.also { it.namedGroups = g.toTypedArray() } }
                        s.useClientMode = false
                        ssl = s
                        try {
                            s.startHandshake()
                        } catch (e: javax.net.ssl.SSLException) {
                            // ASVS 5.0 16.3.4: a security control that failed (an old protocol, no common
                            // cipher, plain HTTP on the TLS port). The text is the JDK's, not the peer's.
                            log.info("tls handshake failed", "remote" to remote, "error" to e.message)
                            return
                        }
                        StreamSource(s.inputStream) to StreamSink(s.outputStream)
                    }
                }
                HttpConnection(BufferedByteSource(source), sink, remote, handler, config.connection, this,
                    onHandlerError = { e -> log.error("unhandled error in handler", "error" to e) }).run()
            } catch (_: IOException) {
                // Peer went away, the reaper closed the channel on a timeout, or the TLS handshake failed.
            } catch (_: HttpIoException) {
            }
        }

        fun close() {
            try { ch.close() } catch (_: IOException) {}
        }

        /**
         * Closes after the response without losing it. A client may still be sending a body the server
         * did not read (an early 413, say); closing with unread input makes the OS send a reset, and the
         * client's OS may then drop the response it already received. So, as Go's net/http does: stop
         * sending (FIN), read and discard until the client stops or [LINGER] passes, then close.
         */
        fun lingerAndClose() {
            try {
                if (ch.isOpen) {
                    val s = ssl
                    enter(Phase.IDLE, LINGER) // the reaper closes the channel when this runs out
                    if (s == null) {
                        ch.shutdownOutput()
                        val buf = ByteBuffer.allocate(16 * 1024)
                        while (true) {
                            buf.clear()
                            if (ch.read(buf) < 0) break
                        }
                    } else {
                        s.shutdownOutput() // close_notify
                        val buf = ByteArray(16 * 1024)
                        val input = s.inputStream
                        while (input.read(buf) >= 0) {}
                    }
                }
            } catch (_: IOException) {
            } catch (_: UnsupportedOperationException) {
            } finally {
                close()
            }
        }
    }

    private class ChannelSource(private val ch: SocketChannel) : ByteSource {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(buf, off, len))
    }

    private class StreamSource(private val input: InputStream) : ByteSource {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = input.read(buf, off, len)
    }

    private class StreamSink(private val out: java.io.OutputStream) : ByteSink {
        override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len)
        override fun flush() = out.flush()
    }

    private class ChannelSink(private val ch: SocketChannel) : ByteSink {
        override fun write(buf: ByteArray, off: Int, len: Int) {
            val bb = ByteBuffer.wrap(buf, off, len)
            while (bb.hasRemaining()) ch.write(bb)
        }
    }

    private companion object {
        const val NO_DEADLINE = Long.MIN_VALUE
        val LINGER = 1.seconds

        fun describe(a: SocketAddress?): String = when (a) {
            is InetSocketAddress -> {
                val host = a.address?.hostAddress ?: a.hostString
                (if (':' in host) "[$host]" else host) + ":" + a.port
            }
            is UnixDomainSocketAddress -> if (a.path.toString().isEmpty()) "unix" else "unix:" + a.path
            null -> "?"
            else -> a.toString()
        }
    }
}
