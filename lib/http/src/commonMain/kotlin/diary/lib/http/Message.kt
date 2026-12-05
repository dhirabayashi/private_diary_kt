package diary.lib.http

/** The body of a received request; exactly [length] bytes (Content-Length framing only). */
interface RequestBody {
    val length: Long

    /** Reads up to [len] bytes; -1 once [length] bytes have been read. */
    fun read(buf: ByteArray, off: Int, len: Int): Int

    /** Reads the whole body; throws [PayloadTooLargeException] if [length] exceeds [maxBytes]. */
    fun readAll(maxBytes: Long): ByteArray {
        if (length > maxBytes) throw PayloadTooLargeException(maxBytes)
        val out = ByteArray(length.toInt())
        var n = 0
        while (n < out.size) {
            val r = read(out, n, out.size - n)
            if (r < 0) throw HttpIoException("request body ended early")
            n += r
        }
        return out
    }
}

class PayloadTooLargeException(val limit: Long) : Exception("request body larger than $limit bytes")

class HttpRequest(
    val head: RequestHead,
    val body: RequestBody,
    /** Peer address as text (IP literal, or a socket path for Unix domain sockets). */
    val remoteAddress: String,
) {
    val method: String get() = head.method
    val path: String get() = head.path
    val query: String? get() = head.query
    val headers: Headers get() = head.headers
}

/** A response body of known length (no chunked encoding, PLAN.md 2.2). */
interface ResponseBody {
    val length: Long
    fun writeTo(sink: ByteSink)
}

object EmptyBody : ResponseBody {
    override val length: Long get() = 0
    override fun writeTo(sink: ByteSink) {}
}

class BytesBody(val bytes: ByteArray) : ResponseBody {
    override val length: Long get() = bytes.size.toLong()
    override fun writeTo(sink: ByteSink) = sink.write(bytes, 0, bytes.size)
}

class HttpResponse(
    val status: Int,
    val headers: Headers = Headers.EMPTY,
    val body: ResponseBody = EmptyBody,
    /** Ask the server to close the connection after this response. */
    val closeConnection: Boolean = false,
) {
    companion object {
        /** Plain-text response in the style of Go's `http.Error` (`"<text>\n"`, text/plain, nosniff). */
        fun text(status: Int, text: String, close: Boolean = false): HttpResponse = HttpResponse(
            status,
            Headers.of(
                "Content-Type" to "text/plain; charset=utf-8",
                "X-Content-Type-Options" to "nosniff",
            ),
            BytesBody((text + "\n").encodeToByteArray()),
            close,
        )
    }
}

fun interface HttpHandler {
    fun handle(request: HttpRequest): HttpResponse
}
