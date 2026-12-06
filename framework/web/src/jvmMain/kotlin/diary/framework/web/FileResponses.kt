package diary.framework.web

import diary.lib.http.ByteSink
import diary.lib.http.HeadersBuilder
import diary.lib.http.HttpResponse
import diary.lib.http.ResponseBody
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * A response body read from a file while it is sent, in 64 KiB pieces (PLAN.md 2.5: downloads
 * from files), so large files never sit in memory. The length is the file's size when the response
 * was made; if the file then gets shorter, the connection is closed rather than sending a short body.
 */
class FileBody(private val path: Path, override val length: Long, private val deleteAfter: Boolean = false) : ResponseBody {
    override fun writeTo(sink: ByteSink) {
        try {
            send(sink)
        } finally {
            if (deleteAfter) Files.deleteIfExists(path)
        }
    }

    private fun send(sink: ByteSink) {
        FileChannel.open(path, StandardOpenOption.READ).use { ch ->
            val buf = ByteBuffer.allocate(64 * 1024)
            var left = length
            while (left > 0) {
                buf.clear()
                if (left < buf.capacity()) buf.limit(left.toInt())
                val n = ch.read(buf)
                if (n < 0) throw IOException("$path became shorter while it was sent")
                sink.write(buf.array(), 0, n)
                left -= n
            }
        }
    }
}

object FileResponses {
    /** The file with [contentType], or null when it does not exist (or is not a regular file). */
    fun file(path: Path, contentType: String, vararg headers: Pair<String, String>): HttpResponse? {
        val size = try {
            if (!Files.isRegularFile(path)) return null
            Files.size(path)
        } catch (_: NoSuchFileException) {
            return null
        }
        val h = HeadersBuilder().set("Content-Type", contentType)
        for ((k, v) in headers) h.set(k, v)
        return HttpResponse(200, h.build(), FileBody(path, size))
    }

    /**
     * A temporary file, deleted once it has been sent (or the sending failed). One that is never sent
     * (the connection closed first) is left to the caller's cleanup of its temporary directory.
     */
    fun temporary(path: Path, contentType: String, vararg headers: Pair<String, String>): HttpResponse {
        val h = HeadersBuilder().set("Content-Type", contentType)
        for ((k, v) in headers) h.set(k, v)
        return HttpResponse(200, h.build(), FileBody(path, Files.size(path), deleteAfter = true))
    }

    /** `attachment; filename=…` as Go's `mime.FormatMediaType` writes it (token, quoted string, or RFC 2231). */
    fun attachment(filename: String): String {
        fun isToken(c: Char) = c.code in 0x21..0x7E && c !in "()<>@,;:\\\"/[]?="
        return when {
            filename.isNotEmpty() && filename.all(::isToken) -> "attachment; filename=$filename"
            filename.all { it.code in 0x20..0x7E } -> "attachment; filename=\"" + filename.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            else -> "attachment; filename*=utf-8''" + diary.lib.text.PercentEncoding.encodeComponent(filename)
        }
    }
}
