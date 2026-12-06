package diary.lib.http

import diary.lib.log.Logger
import java.io.IOException
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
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
    private val server: ServerSocketChannel = ServerSocketChannel.open()
    private val permits = Semaphore(config.maxConnections)
    private val connections = ConcurrentHashMap.newKeySet<Conn>()
    private val draining = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private lateinit var acceptThread: Thread
    private lateinit var reaperThread: Thread

    /** The bound address (useful with port 0). */
    val localAddress: SocketAddress get() = server.localAddress

    fun start(): HttpServer {
        server.bind(config.address, 128)
        acceptThread = Thread.ofPlatform().name("http-accept").daemon(false).start(::acceptLoop)
        reaperThread = Thread.ofVirtual().name("http-reaper").start(::reapLoop)
        log.info("listening", "address" to describe(server.localAddress))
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

        fun serve() {
            val remote = try { describe(ch.remoteAddress) } catch (_: IOException) { "?" }
            val source = BufferedByteSource(ChannelSource(ch))
            val sink = ChannelSink(ch)
            try {
                HttpConnection(source, sink, remote, handler, config.connection, this,
                    onHandlerError = { e -> log.error("unhandled error in handler", "error" to e) }).run()
            } catch (_: IOException) {
                // Peer went away, or the reaper closed the channel on a timeout.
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
                    ch.shutdownOutput()
                    enter(Phase.IDLE, LINGER) // the reaper closes the channel when this runs out
                    val buf = ByteBuffer.allocate(16 * 1024)
                    while (true) {
                        buf.clear()
                        if (ch.read(buf) < 0) break
                    }
                }
            } catch (_: IOException) {
            } finally {
                close()
            }
        }
    }

    private class ChannelSource(private val ch: SocketChannel) : ByteSource {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(buf, off, len))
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
            is InetSocketAddress -> (a.address?.hostAddress ?: a.hostString) + ":" + a.port
            null -> "?"
            else -> a.toString()
        }
    }
}
