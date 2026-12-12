package diary.lib.image

import diary.lib.fuzz.Fuzz
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Fuzzing of the metadata removal (PLAN.md S2): a file is refused with [InvalidImageException] or
 * cleaned, and a cleaned file is still of its format and comes through a second cleaning unchanged.
 */
class ImageFuzzTest {
    private fun image(format: String): ByteArray {
        val img = BufferedImage(8, 6, if (format == "gif") BufferedImage.TYPE_BYTE_INDEXED else BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 8) for (y in 0 until 6) img.setRGB(x, y, (x * 30 shl 16) or (y * 40 shl 8))
        return ByteArrayOutputStream().also { ImageIO.write(img, format, it) }.toByteArray()
    }

    private fun segment(marker: Int, body: ByteArray): ByteArray {
        val len = body.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + body
    }

    private fun exif(orientation: Int, little: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun w16(v: Int) = if (little) { out.write(v); out.write(v shr 8) } else { out.write(v shr 8); out.write(v) }
        fun w32(v: Int) = if (little) { w16(v and 0xFFFF); w16(v ushr 16) } else { w16(v ushr 16); w16(v and 0xFFFF) }
        out.write("Exif\u0000\u0000".toByteArray())
        out.write((if (little) "II" else "MM").toByteArray()); w16(42); w32(8)
        w16(3)
        w16(0x010F); w16(2); w32(4); w32(0)
        w16(0x0112); w16(3); w32(1); w16(orientation); w16(0)
        w16(0x8825); w16(4); w32(1); w32(0)
        w32(0)
        out.write("GPSLatitude 35.6895 N".toByteArray())
        return out.toByteArray()
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val t = type.toByteArray()
        val crc = CRC32().apply { update(t); update(data) }.value
        fun be(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        return be(data.size.toLong()) + t + data + be(crc)
    }

    private fun riff(vararg chunks: Pair<String, ByteArray>): ByteArray {
        fun le(n: Int) = byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())
        val body = "WEBP".toByteArray() + chunks.fold(ByteArray(0)) { acc, (t, d) -> acc + t.toByteArray() + le(d.size) + d + if (d.size % 2 == 1) byteArrayOf(0) else ByteArray(0) }
        return "RIFF".toByteArray() + le(body.size) + body
    }

    private fun seeds(): List<ByteArray> {
        val jpeg = image("jpg")
        val dirtyJpeg = jpeg.copyOfRange(0, 2) + segment(0xE1, exif(6, false)) + segment(0xE2, "ICC_PROFILE\u0000\u0001\u0001p".toByteArray()) +
            segment(0xFE, "comment".toByteArray()) + jpeg.copyOfRange(2, jpeg.size) + "trailing".toByteArray()
        val png = image("png")
        val dirtyPng = png.copyOfRange(0, 33) + chunk("tEXt", "Comment\u0000x".toByteArray()) + chunk("eXIf", exif(3, true).copyOfRange(6, 50)) +
            chunk("gAMA", byteArrayOf(0, 0, 0xB1.toByte(), 0x8F.toByte())) + png.copyOfRange(33, png.size)
        val gif = image("gif")
        // Right after the header and the global colour table: where extensions may start.
        val packed = gif[10].toInt() and 0xFF
        val at = 13 + if (packed and 0x80 != 0) 3 * (1 shl ((packed and 7) + 1)) else 0
        val dirtyGif = gif.copyOfRange(0, at) + byteArrayOf(0x21, 0xFE.toByte(), 3) + "abc".toByteArray() + byteArrayOf(0) +
            byteArrayOf(0x21, 0xFF.toByte(), 11) + "XMP DataXMP".toByteArray() + byteArrayOf(2, 1, 2, 0) + gif.copyOfRange(at, gif.size)
        val webp = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")
        val dirtyWebp = riff("VP8X" to byteArrayOf(0x2C, 0, 0, 0, 0, 0, 0, 0, 0, 0), "ICCP" to "p".toByteArray(),
            "VP8L" to webp.copyOfRange(20, webp.size), "EXIF" to exif(6, true).copyOfRange(6, 30), "XMP " to "<x/>".toByteArray())
        return listOf(jpeg, dirtyJpeg, png, dirtyPng, gif, dirtyGif, webp, dirtyWebp)
    }

    @Test
    fun cleaning() {
        val tokens = listOf(
            byteArrayOf(-1, 0xE1.toByte()), byteArrayOf(-1, 0xD9.toByte()), byteArrayOf(-1, 0xDA.toByte()), byteArrayOf(-1, 0xC0.toByte()),
            "Exif\u0000\u0000".toByteArray(), "MM\u0000*".toByteArray(), "II*\u0000".toByteArray(), "IEND".toByteArray(), "IDAT".toByteArray(),
            "eXIf".toByteArray(), "iTXt".toByteArray(), "VP8X".toByteArray(), "EXIF".toByteArray(), "XMP ".toByteArray(), byteArrayOf(0x21, 0xFF.toByte(), 11),
        )
        Fuzz.run(Fuzz.Target("image", seeds(), tokens, maxLength = 128 * 1024, rejects = { it is InvalidImageException }) { input ->
            val format = ImageFormat.detect(input) ?: return@Target "not an image"
            val clean = ImageCleaner.clean(format, input)
            assertEquals(format, ImageFormat.detect(clean), "still a $format")
            assertContentEquals(clean, ImageCleaner.clean(format, clean), "cleaning twice changes nothing more")
            format
        })
    }
}
