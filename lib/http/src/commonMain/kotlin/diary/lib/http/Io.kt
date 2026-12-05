package diary.lib.http

/** Minimal blocking byte input. `read` returns -1 at end of stream. */
fun interface ByteSource {
    fun read(buf: ByteArray, off: Int, len: Int): Int
}

/** Minimal blocking byte output. */
interface ByteSink {
    fun write(buf: ByteArray, off: Int, len: Int)
    fun flush() {}
}

class HttpIoException(message: String) : Exception(message)

/** Buffers a [ByteSource] and reads CRLF-terminated lines with a length limit. */
class BufferedByteSource(private val src: ByteSource, size: Int = 16 * 1024) : ByteSource {
    private val buf = ByteArray(size)
    private var pos = 0
    private var lim = 0

    /** Bytes buffered but not consumed yet. */
    val buffered: Int get() = lim - pos

    /** Fills the buffer if empty; false at end of stream. */
    fun fill(): Boolean {
        if (pos < lim) return true
        val n = src.read(buf, 0, buf.size)
        if (n <= 0) return false
        pos = 0; lim = n
        return true
    }

    override fun read(buf: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, lim - pos)
        this.buf.copyInto(buf, off, pos, pos + n)
        pos += n
        return n
    }

    sealed interface Line {
        class Ok(val bytes: ByteArray) : Line
        /** The line did not end within the limit. */
        data object TooLong : Line
        /** A CR not followed by LF, or an LF not preceded by CR. */
        data object BadTerminator : Line
        data object EndOfStream : Line
    }

    /** Reads up to CRLF (excluded). [maxLength] counts the line without its terminator. */
    fun readLine(maxLength: Int): Line {
        var out = ByteArray(128)
        var n = 0
        var sawCr = false
        while (true) {
            if (!fill()) return Line.EndOfStream
            val b = buf[pos++]
            if (sawCr) {
                return if (b == LF) Line.Ok(out.copyOf(n)) else Line.BadTerminator
            }
            when (b) {
                CR -> sawCr = true
                LF -> return Line.BadTerminator
                else -> {
                    if (n >= maxLength) return Line.TooLong
                    if (n == out.size) out = out.copyOf(out.size * 2)
                    out[n++] = b
                }
            }
        }
    }

    private companion object {
        const val CR: Byte = 13
        const val LF: Byte = 10
    }
}
