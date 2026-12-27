package diary.lib.http

import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HttpServerTest {
    private var server: HttpServer? = null

    @AfterTest
    fun tearDown() { server?.stop(1.seconds) }

    private fun start(config: (InetSocketAddress) -> HttpServerConfig = { HttpServerConfig(it) }, handler: HttpHandler): Int {
        val s = HttpServer(config(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)), handler, Logger("test", MemoryLogSink())).start()
        server = s
        return (s.localAddress as InetSocketAddress).port
    }

    private fun connect(port: Int) = Socket(InetAddress.getLoopbackAddress(), port).apply { soTimeout = 5000 }

    /** Reads until the peer closes; returns what arrived. */
    private fun Socket.readToEnd(): String = getInputStream().readAllBytes().decodeToString()

    private fun Socket.send(s: String) { getOutputStream().write(s.encodeToByteArray()); getOutputStream().flush() }

    private val hello = HttpHandler { HttpResponse.text(200, "hello") }

    /** An early answer (here 413 without reading the body) reaches a client that is still uploading. */
    @Test
    fun anEarlyAnswerSurvivesAnUnreadUpload() {
        val port = start { HttpResponse.text(413, "too large", close = true) }
        repeat(5) {
            connect(port).use { s ->
                s.soTimeout = 10_000
                val size = 30 * 1024 * 1024
                val writer = Thread {
                    try {
                        val out = s.getOutputStream()
                        out.write("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: $size\r\n\r\n".encodeToByteArray())
                        val chunk = ByteArray(64 * 1024)
                        var left = size
                        while (left > 0) { out.write(chunk, 0, minOf(left, chunk.size)); left -= chunk.size }
                    } catch (_: java.io.IOException) {
                        // the server stopped reading; expected
                    }
                }.apply { start() }
                val text = s.getInputStream().readAllBytes().decodeToString()
                writer.join()
                assertTrue(text.startsWith("HTTP/1.1 413") && text.endsWith("too large\n"), text)
            }
        }
    }

    @Test
    fun servesKeepAliveRequestsOnOneConnection() {
        val port = start(handler = hello)
        connect(port).use { s ->
            s.send("GET / HTTP/1.1\r\nHost: x\r\n\r\nGET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            val out = s.readToEnd()
            assertEquals(2, Regex("HTTP/1.1 200 OK").findAll(out).count())
        }
    }

    @Test
    fun slowHeaderIsCutOff() {
        val port = start({ HttpServerConfig(it, headerTimeout = 300.milliseconds) }, hello)
        connect(port).use { s ->
            s.send("GET / HTTP/1.1\r\nHost: x\r\n") // never finishes the head
            val t0 = System.nanoTime()
            assertEquals("", s.readToEnd())
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(ms in 200..3000, "closed after $ms ms")
        }
    }

    @Test
    fun idleConnectionIsClosed() {
        val port = start({ HttpServerConfig(it, idleTimeout = 300.milliseconds) }, hello)
        connect(port).use { s ->
            s.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n")
            val out = s.readToEnd() // response, then close after the idle timeout
            assertTrue(out.startsWith("HTTP/1.1 200 OK"))
        }
    }

    @Test
    fun stalledBodyIsCutOff() {
        val port = start({ HttpServerConfig(it, bodyTimeout = 300.milliseconds) }, HttpHandler { req ->
            req.body.readAll(100); HttpResponse(204)
        })
        connect(port).use { s ->
            s.send("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 10\r\n\r\nabc")
            assertEquals("", s.readToEnd())
        }
    }

    @Test
    fun slowHandlerAfterReadingTheBodyIsNotCutOff() {
        val port = start({ HttpServerConfig(it, bodyTimeout = 200.milliseconds) }, HttpHandler { req ->
            val body = req.body.readAll(100)
            Thread.sleep(600) // longer than the body timeout, after the body has been read
            HttpResponse.text(200, body.decodeToString())
        })
        connect(port).use { s ->
            s.send("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok")
            assertTrue(s.readToEnd().endsWith("ok\n"))
        }
    }

    @Test
    fun connectionLimit() {
        val port = start({ HttpServerConfig(it, maxConnections = 1) }, hello)
        connect(port).use { first ->
            first.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n")
            first.getInputStream().read() // first connection is being served and stays open
            connect(port).use { second ->
                second.soTimeout = 500
                second.send("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                // Not served while the first connection holds the only slot.
                assertTrue(runCatching { second.getInputStream().read() }.exceptionOrNull() is java.net.SocketTimeoutException)
                first.close()
                second.soTimeout = 5000
                assertTrue(second.readToEnd().contains("200 OK"))
            }
        }
    }

    @Test
    fun gracefulStopFinishesInFlightRequest() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val port = start(handler = HttpHandler {
            entered.countDown(); release.await(5, TimeUnit.SECONDS); HttpResponse.text(200, "done")
        })
        connect(port).use { s ->
            s.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stopper = Thread.ofVirtual().start { server!!.stop(5.seconds) }
            Thread.sleep(100)
            // New connections are refused once stopping has begun.
            assertTrue(runCatching { Socket(InetAddress.getLoopbackAddress(), port).close() }.isFailure)
            release.countDown()
            val out = s.readToEnd()
            assertTrue(out.startsWith("HTTP/1.1 200 OK") && "Connection: close" in out && out.endsWith("done\n"), out)
            stopper.join(5000)
        }
    }

    @Test
    fun expectContinueOverSocket() {
        val port = start(handler = HttpHandler { req -> HttpResponse.text(200, req.body.readAll(100).decodeToString()) })
        connect(port).use { s ->
            s.send("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\nExpect: 100-continue\r\nConnection: close\r\n\r\n")
            val buf = ByteArray(25)
            var n = 0
            while (n < buf.size) n += s.getInputStream().read(buf, n, buf.size - n)
            assertEquals("HTTP/1.1 100 Continue\r\n\r\n", buf.decodeToString())
            s.send("hi")
            assertTrue(s.readToEnd().endsWith("hi\n"))
        }
    }

    @Test
    fun aPortInUseIsNamedAndStoppingIsHarmless() {
        java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { taken ->
            val s = HttpServer(HttpServerConfig(InetSocketAddress(InetAddress.getLoopbackAddress(), taken.localPort)), hello, Logger("test", MemoryLogSink()))
            val e = kotlin.test.assertFailsWith<java.io.IOException> { s.start() }
            assertTrue(e.message!!.startsWith("cannot listen on 127.0.0.1:${taken.localPort}: "), e.message)
            s.stop()
        }
    }
}
