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
class FileBody(private val path: Path, override val length: Long) : ResponseBody {
    override fun writeTo(sink: ByteSink) {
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
}
