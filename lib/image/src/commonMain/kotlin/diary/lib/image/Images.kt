package diary.lib.image

/*
 * Image checks and metadata removal (PLAN.md 2.2, "画像"): the format is decided by the file's
 * magic bytes, and metadata that can reveal where and when a photo was taken is removed before the
 * file is stored. Colour profiles stay, and so does a JPEG's Orientation (browsers rotate by it; an
 * iPhone photo without it shows sideways), rewritten as an EXIF block holding nothing else.
 *
 * Nothing is decoded: the files are walked structure by structure and copied without the dropped
 * parts. Anything that does not parse cleanly is rejected rather than passed on.
 */

enum class ImageFormat(val contentType: String, val extensions: Set<String>) {
    JPEG("image/jpeg", setOf("jpg", "jpeg")),
    PNG("image/png", setOf("png")),
    GIF("image/gif", setOf("gif")),
    WEBP("image/webp", setOf("webp"));

    companion object {
        /** The format with this extension (without the dot, any case), or null. */
        fun byExtension(ext: String): ImageFormat? = entries.firstOrNull { ext.lowercase() in it.extensions }

        /** The format the bytes start like, or null. */
        fun detect(b: ByteArray): ImageFormat? = when {
            b.size >= 3 && u8(b, 0) == 0xFF && u8(b, 1) == 0xD8 && u8(b, 2) == 0xFF -> JPEG
            b.size >= 8 && PNG_SIGNATURE.indices.all { b[it] == PNG_SIGNATURE[it] } -> PNG
            b.size >= 6 && (ascii(b, 0, 6) == "GIF87a" || ascii(b, 0, 6) == "GIF89a") -> GIF
            b.size >= 12 && ascii(b, 0, 4) == "RIFF" && ascii(b, 8, 4) == "WEBP" -> WEBP
            else -> null
        }
    }
}

class InvalidImageException(message: String) : Exception(message)

private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xFF
private fun be16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
private fun be32(b: ByteArray, i: Int) = (be16(b, i).toLong() shl 16) or be16(b, i + 2).toLong()
private fun le16(b: ByteArray, i: Int) = u8(b, i) or (u8(b, i + 1) shl 8)
private fun le32(b: ByteArray, i: Int) = le16(b, i).toLong() or (le16(b, i + 2).toLong() shl 16)
private fun ascii(b: ByteArray, i: Int, n: Int) = buildString(n) { for (k in i until i + n) append(u8(b, k).toChar()) }
private fun bad(msg: String): Nothing = throw InvalidImageException(msg)

/** A growable byte buffer. */
private class Out(size: Int) {
    private var buf = ByteArray(maxOf(size, 16))
    var size = 0
        private set

    fun write(b: ByteArray, from: Int = 0, len: Int = b.size - from) {
        ensure(len)
        b.copyInto(buf, size, from, from + len)
        size += len
    }

    fun byte(v: Int) { ensure(1); buf[size++] = v.toByte() }

    fun le32At(i: Int, v: Long) { for (k in 0 until 4) buf[i + k] = (v shr (8 * k)).toByte() }

    fun setByte(i: Int, v: Int) { buf[i] = v.toByte() }

    private fun ensure(n: Int) { if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n)) }

    fun bytes() = buf.copyOf(size)
}

object ImageCleaner {
    /**
     * Checks that [data] is a well-formed [format] file and returns it without its metadata.
     * Throws [InvalidImageException] when it is not.
     */
    fun clean(format: ImageFormat, data: ByteArray): ByteArray = when (format) {
        ImageFormat.JPEG -> jpeg(data)
        ImageFormat.PNG -> png(data)
        ImageFormat.GIF -> gif(data)
        ImageFormat.WEBP -> webp(data)
    }

    // --- JPEG ---

    private fun jpeg(b: ByteArray): ByteArray {
        if (ImageFormat.detect(b) != ImageFormat.JPEG) bad("not a JPEG")
        val out = Out(b.size)
        out.write(b, 0, 2) // SOI
        var orientation: Int? = null
        var p = 2
        var exifInsertAt = 2
        var first = true
        while (true) {
            if (p >= b.size) bad("JPEG ends before the image data")
            if (u8(b, p) != 0xFF) bad("JPEG marker expected at $p")
            while (p < b.size && u8(b, p) == 0xFF) p++ // fill bytes
            if (p >= b.size) bad("JPEG ends inside a marker")
            val marker = u8(b, p)
            p++
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) bad("unexpected JPEG marker ${marker.toString(16)}")
            if (p + 2 > b.size) bad("JPEG segment length missing")
            val len = be16(b, p)
            if (len < 2 || p + len > b.size) bad("JPEG segment overruns the file")
            val start = p - 2
            val end = p + len
            when (marker) {
                0xE1 -> { // APP1: EXIF or XMP. Keep only the orientation.
                    if (len >= 8 && ascii(b, p + 2, 6) == "Exif\u0000\u0000") orientation = orientation ?: exifOrientation(b, p + 8, end)
                }
                0xED, 0xFE -> Unit // APP13 (IPTC / Photoshop), COM
                0xE2 -> { // APP2: keep the ICC profile; drop the MPF index of images appended after EOI (they are dropped below).
                    if (!(len >= 6 && ascii(b, p + 2, 4) == "MPF\u0000")) out.write(b, start, end - start)
                }
                0xDA -> {
                    // SOS: the image data follows, up to EOI. Inside it a 0xFF byte is always followed by
                    // 0x00 or a marker, so the first FF D9 is the end of this image. Whatever follows (other
                    // images such as HDR gain maps, with metadata of their own; trailers) is dropped.
                    var q = end
                    while (q + 1 < b.size && !(u8(b, q) == 0xFF && u8(b, q + 1) == 0xD9)) q++
                    if (q + 1 >= b.size) bad("JPEG has no end of image")
                    val imageEnd = q + 2
                    val o = orientation
                    if (o != null && o in 2..8) {
                        val tail = b.copyOfRange(start, imageEnd)
                        val head = out.bytes()
                        val result = Out(b.size + 64)
                        result.write(head, 0, exifInsertAt)
                        result.write(minimalExif(o))
                        result.write(head, exifInsertAt, head.size - exifInsertAt)
                        result.write(tail)
                        return result.bytes()
                    }
                    out.write(b, start, imageEnd - start)
                    return out.bytes()
                }
                else -> {
                    out.write(b, start, end - start)
                    // JFIF wants its APP0 right after SOI; the EXIF goes after it.
                    if (first && marker == 0xE0) exifInsertAt = out.size
                }
            }
            first = false
            p = end
        }
    }

    /** The Orientation (tag 0x0112) of IFD0 in a TIFF structure at [from]..[to], or null. */
    private fun exifOrientation(b: ByteArray, from: Int, to: Int): Int? {
        if (to - from < 8) return null
        val little = when (ascii(b, from, 2)) { "II" -> true; "MM" -> false; else -> return null }
        fun r16(i: Int) = if (little) le16(b, i) else be16(b, i)
        fun r32(i: Int) = if (little) le32(b, i) else be32(b, i)
        if (r16(from + 2) != 42) return null
        val ifd = from + r32(from + 4).toInt()
        if (ifd < from + 8 || ifd + 2 > to) return null
        val count = r16(ifd)
        for (k in 0 until count) {
            val e = ifd + 2 + k * 12
            if (e + 12 > to) return null
            if (r16(e) == 0x0112 && r16(e + 2) == 3 && r32(e + 4) == 1L) return r16(e + 8)
        }
        return null
    }

    /** An APP1 EXIF segment with IFD0 holding only Orientation. */
    internal fun minimalExif(orientation: Int): ByteArray {
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, // big-endian header, IFD0 at 8
            0, 1, // one entry
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0, // Orientation, SHORT, 1, value
            0, 0, 0, 0, // no next IFD
        )
        val body = "Exif\u0000\u0000".encodeToByteArray() + tiff
        val len = body.size + 2
        return byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + body
    }

    // --- PNG ---

    private val PNG_DROPPED = setOf("eXIf", "tEXt", "iTXt", "zTXt", "tIME")

    private fun png(b: ByteArray): ByteArray {
        if (ImageFormat.detect(b) != ImageFormat.PNG) bad("not a PNG")
        val out = Out(b.size)
        out.write(b, 0, 8)
        var p = 8
        var first = true
        while (true) {
            if (p + 12 > b.size) bad("PNG ends before IEND")
            val len = be32(b, p)
            if (len > Int.MAX_VALUE || p + 12 + len > b.size) bad("PNG chunk overruns the file")
            val type = ascii(b, p + 4, 4)
            if (!type.all { it in 'A'..'Z' || it in 'a'..'z' }) bad("bad PNG chunk type")
            if (first && type != "IHDR") bad("PNG does not start with IHDR")
            first = false
            val end = p + 12 + len.toInt()
            if (type !in PNG_DROPPED) out.write(b, p, end - p)
            p = end
            if (type == "IEND") return out.bytes() // anything after IEND is dropped too
        }
    }

    // --- GIF ---

    private fun gif(b: ByteArray): ByteArray {
        if (ImageFormat.detect(b) != ImageFormat.GIF) bad("not a GIF")
        if (b.size < 13) bad("GIF too short")
        val out = Out(b.size)
        var p = 13
        val flags = u8(b, 10)
        if (flags and 0x80 != 0) p += 3 * (1 shl ((flags and 7) + 1))
        if (p > b.size) bad("GIF colour table overruns the file")
        out.write(b, 0, p)

        fun skipSubBlocks(from: Int): Int {
            var q = from
            while (true) {
                if (q >= b.size) bad("GIF ends inside data")
                val n = u8(b, q)
                q += 1 + n
                if (n == 0) return q
            }
        }

        while (true) {
            if (p >= b.size) bad("GIF ends without a trailer")
            when (u8(b, p)) {
                0x3B -> { out.byte(0x3B); return out.bytes() }
                0x21 -> {
                    if (p + 2 > b.size) bad("GIF extension truncated")
                    val label = u8(b, p + 1)
                    val end = skipSubBlocks(p + 2)
                    // Application extension "XMP DataXMP": metadata like a comment.
                    val isXmp = label == 0xFF && p + 14 <= b.size && u8(b, p + 2) == 11 && ascii(b, p + 3, 11) == "XMP DataXMP"
                    if (label != 0xFE && !isXmp) out.write(b, p, end - p)
                    p = end
                }
                0x2C -> {
                    if (p + 10 > b.size) bad("GIF image descriptor truncated")
                    var q = p + 10
                    val f = u8(b, p + 9)
                    if (f and 0x80 != 0) q += 3 * (1 shl ((f and 7) + 1))
                    q += 1 // LZW minimum code size
                    if (q > b.size) bad("GIF image truncated")
                    val end = skipSubBlocks(q)
                    out.write(b, p, end - p)
                    p = end
                }
                else -> bad("unexpected GIF block ${u8(b, p).toString(16)}")
            }
        }
    }

    // --- WebP ---

    private fun webp(b: ByteArray): ByteArray {
        if (ImageFormat.detect(b) != ImageFormat.WEBP) bad("not a WebP")
        val riffSize = le32(b, 4)
        if (riffSize + 8 > b.size || riffSize < 4) bad("WebP RIFF size does not match the file")
        val end = (riffSize + 8).toInt()
        val out = Out(b.size)
        out.write(b, 0, 12)
        var p = 12
        var vp8xFlagsAt = -1
        var sawImage = false
        while (p < end) {
            if (p + 8 > end) bad("WebP chunk header truncated")
            val type = ascii(b, p, 4)
            val len = le32(b, p + 4)
            val padded = len + (len and 1)
            if (p + 8 + padded > end) bad("WebP chunk overruns the file")
            val next = (p + 8 + padded).toInt()
            when (type) {
                "EXIF", "XMP " -> Unit
                else -> {
                    if (type == "VP8X") {
                        if (len < 10) bad("WebP VP8X too short")
                        vp8xFlagsAt = out.size + 8
                    }
                    if (type == "VP8 " || type == "VP8L" || type == "ANIM") sawImage = true
                    out.write(b, p, next - p)
                }
            }
            p = next
        }
        if (!sawImage) bad("WebP without image data")
        // Clear the EXIF (0x08) and XMP (0x04) flags, and fix the RIFF size.
        if (vp8xFlagsAt >= 0) out.setByte(vp8xFlagsAt, u8(out.bytes(), vp8xFlagsAt) and 0x08.inv() and 0x04.inv())
        out.le32At(4, (out.size - 8).toLong())
        return out.bytes()
    }
}
