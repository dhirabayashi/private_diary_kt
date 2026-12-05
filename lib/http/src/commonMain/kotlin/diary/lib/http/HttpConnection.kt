package diary.lib.http

import diary.lib.text.Ascii
import diary.lib.time.HttpDate
import kotlin.time.Clock

/**
 * Phase callbacks so the transport can apply timeouts (PLAN.md 2.2): the JVM server turns them into
 * deadlines enforced by closing the socket.
 */
interface ConnectionHooks {
    /** Waiting for the first byte of the next request (idle timeout). */
    fun awaitingRequest() {}
    /** First byte received; the whole head must arrive in time (header timeout). */
    fun readingHead() {}
    /** Reading the body; each call to [progress] grants more time (body timeout). */
    fun readingBody() {}
    /** The handler runs; no transport timeout. */
    fun handling() {}
    /** Writing the response; [progress] after each chunk (write timeout). */
    fun writing() {}
    fun progress() {}
    /** True while the server shuts down: finish the current request, then close. */
    val draining: Boolean get() = false
}

data class HttpConnectionConfig(
    val limits: HttpLimits = HttpLimits(),
    /** Unread request body up to this size is drained to keep the connection; more closes it. */
    val maxDrainBytes: Long = 64 * 1024,
    val sendDateHeader: Boolean = true,
)

/**
 * Serves requests on one connection until it should close: keep-alive, `Expect: 100-continue`,
 * draining of unread bodies, `HEAD` without body, protocol errors answered Go-style and closed.
 */
class HttpConnection(
    private val source: BufferedByteSource,
    private val sink: ByteSink,
    private val remoteAddress: String,
    private val handler: HttpHandler,
    private val config: HttpConnectionConfig = HttpConnectionConfig(),
    private val hooks: ConnectionHooks = object : ConnectionHooks {},
    private val clock: Clock = Clock.System,
    private val onHandlerError: (Throwable) -> Unit = {},
) {
    fun run() {
        while (true) {
            hooks.awaitingRequest()
            if (!source.fill()) return
            hooks.readingHead()
            val head = try {
                RequestHeadParser.parse(source, config.limits) ?: return
            } catch (e: HttpProtocolError) {
                writeProtocolError(e.status, e.public)
                return
            }
            val length = try {
                BodyFraming.contentLength(head)
            } catch (e: HttpProtocolError) {
                writeProtocolError(e.status, e.public)
                return
            }
            var continuePending = false
            val expect = head.headers["Expect"]
            if (expect != null) {
                if (Ascii.equalsIgnoreCase(expect, "100-continue") && head.version == HttpVersion.HTTP_1_1) {
                    continuePending = length > 0
                } else {
                    writeProtocolError(HttpStatus.EXPECTATION_FAILED)
                    return
                }
            }
            val body = LengthBody(length, continuePending)
            hooks.handling()
            val response = try {
                handler.handle(HttpRequest(head, body, remoteAddress))
            } catch (e: Throwable) {
                onHandlerError(e)
                HttpResponse.text(HttpStatus.INTERNAL_SERVER_ERROR, "Internal Server Error", close = true)
            }

            var keepAlive = head.clientKeepAlive && !hooks.draining && !response.closeConnection
            if (body.remaining > 0) {
                keepAlive = keepAlive && !body.continuePending && body.remaining <= config.maxDrainBytes && body.drain()
            }
            write(response, head, keepAlive)
            if (!keepAlive) return
        }
    }

    private fun writeProtocolError(status: Int, public: String? = null) {
        // Same shape as Go's net/http: "<code> <reason>[: <explanation>]" as text/plain, then close.
        val text = "$status ${HttpStatus.reason(status)}" + (public?.let { ": $it" } ?: "")
        val response = HttpResponse(
            status,
            Headers.of("Content-Type" to "text/plain; charset=utf-8"),
            BytesBody(text.encodeToByteArray()),
        )
        write(response, null, keepAlive = false)
    }

    private fun write(response: HttpResponse, head: RequestHead?, keepAlive: Boolean) {
        hooks.writing()
        val sb = StringBuilder(256)
        sb.append("HTTP/1.1 ").append(response.status).append(' ').append(HttpStatus.reason(response.status)).append("\r\n")
        for ((k, v) in response.headers) {
            if (Ascii.equalsIgnoreCase(k, "Content-Length") || Ascii.equalsIgnoreCase(k, "Connection") ||
                Ascii.equalsIgnoreCase(k, "Date") || Ascii.equalsIgnoreCase(k, "Transfer-Encoding")
            ) continue
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        if (config.sendDateHeader) sb.append("Date: ").append(HttpDate.format(clock.now())).append("\r\n")
        val bodyAllowed = response.status != 204 && response.status != 304 && response.status >= 200
        if (bodyAllowed) sb.append("Content-Length: ").append(response.body.length).append("\r\n")
        if (!keepAlive) sb.append("Connection: close\r\n")
        sb.append("\r\n")
        val headBytes = ByteArray(sb.length) { sb[it].code.toByte() } // header text is Latin-1 (checked by HeadersBuilder)
        sink.write(headBytes, 0, headBytes.size)
        hooks.progress()
        if (bodyAllowed && head?.method != "HEAD") {
            response.body.writeTo(ProgressSink(sink, hooks))
        }
        sink.flush()
    }

    private inner class LengthBody(override val length: Long, var continuePending: Boolean) : RequestBody {
        var remaining = length
            private set

        override fun read(buf: ByteArray, off: Int, len: Int): Int {
            if (remaining == 0L) return -1
            if (continuePending) {
                val c = "HTTP/1.1 100 Continue\r\n\r\n".encodeToByteArray()
                sink.write(c, 0, c.size); sink.flush()
                continuePending = false
            }
            hooks.readingBody()
            val n = source.read(buf, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) throw HttpIoException("connection closed in request body")
            remaining -= n
            hooks.progress()
            // Body complete: the handler may now run as long as it needs (no body timeout).
            if (remaining == 0L) hooks.handling()
            return n
        }

        fun drain(): Boolean {
            val scratch = ByteArray(8192)
            return try {
                while (remaining > 0) read(scratch, 0, scratch.size)
                true
            } catch (_: HttpIoException) {
                false
            }
        }
    }
}

private class ProgressSink(private val sink: ByteSink, private val hooks: ConnectionHooks) : ByteSink {
    override fun write(buf: ByteArray, off: Int, len: Int) {
        var o = off
        var left = len
        while (left > 0) {
            val n = minOf(left, 64 * 1024)
            sink.write(buf, o, n)
            hooks.progress()
            o += n; left -= n
        }
    }

    override fun flush() = sink.flush()
}
