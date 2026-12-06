package diary.lib.image

import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Real files made with ImageIO (test code only), with metadata planted in them: after cleaning the
 * metadata is gone, what must stay stays, and the file still decodes.
 */
class ImageCleanerTest {
    private fun image(format: String): ByteArray {
        val img = BufferedImage(16, 12, if (format == "gif") BufferedImage.TYPE_BYTE_INDEXED else BufferedImage.TYPE_INT_RGB)
        for (x in 0 until 16) for (y in 0 until 12) img.setRGB(x, y, (x * 16 shl 16) or (y * 20 shl 8) or 0x40)
        return ByteArrayOutputStream().also { assertTrue(ImageIO.write(img, format, it)) }.toByteArray()
    }

    private fun decodes(b: ByteArray) {
        val img = assertNotNull(ImageIO.read(ByteArrayInputStream(b)), "decodable")
        assertEquals(16, img.width)
        assertEquals(12, img.height)
    }

    private fun contains(b: ByteArray, s: String) = String(b, Charsets.ISO_8859_1).contains(s)

    // --- JPEG ---

    private fun segment(marker: Int, body: ByteArray): ByteArray {
        val len = body.size + 2
        return byteArrayOf(0xFF.toByte(), marker.toByte(), (len shr 8).toByte(), len.toByte()) + body
    }

    /** EXIF with GPS-like text and an Orientation, in either byte order. */
    private fun exif(orientation: Int?, little: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        fun w16(v: Int) = if (little) { out.write(v); out.write(v shr 8) } else { out.write(v shr 8); out.write(v) }
        fun w32(v: Int) = if (little) { w16(v and 0xFFFF); w16(v ushr 16) } else { w16(v ushr 16); w16(v and 0xFFFF) }
        out.write("Exif\u0000\u0000".toByteArray())
        out.write((if (little) "II" else "MM").toByteArray()); w16(42); w32(8)
        val entries = listOfNotNull(0x010F to "Make", orientation?.let { 0x0112 to it })
        w16(entries.size + 1)
        for ((tag, v) in entries) {
            w16(tag)
            if (v is Int) { w16(3); w32(1); w16(v); w16(0) } else { w16(2); w32(4); w32(0) }
        }
        w16(0x8825); w16(4); w32(1); w32(0) // GPS IFD pointer
        w32(0)
        out.write("GPSLatitude 35.6895 N GPSLongitude 139.6917 E".toByteArray())
        return out.toByteArray()
    }

    private fun withSegments(jpeg: ByteArray, vararg segs: ByteArray): ByteArray =
        jpeg.copyOfRange(0, 2) + segs.reduce { a, b -> a + b } + jpeg.copyOfRange(2, jpeg.size)

    @Test
    fun jpegLosesMetadataButKeepsOrientationAndColour() {
        val icc = segment(0xE2, "ICC_PROFILE\u0000\u0001\u0001fake-profile".toByteArray())
        for (little in listOf(true, false)) {
            for (o in 1..8) {
                val dirty = withSegments(
                    image("jpg"),
                    segment(0xE1, exif(o, little)),
                    segment(0xE1, "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta>GPS</x:xmpmeta>".toByteArray()),
                    segment(0xED, "Photoshop 3.0\u00008BIM location".toByteArray()),
                    segment(0xFE, "a comment with a place".toByteArray()),
                    icc,
                    segment(0xE2, "MPF\u0000index".toByteArray()),
                ) + byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + "appended image with GPS".toByteArray()
                val clean = ImageCleaner.clean(ImageFormat.JPEG, dirty)
                for (gone in listOf("GPS", "Make", "xmpmeta", "8BIM", "comment", "MPF", "appended")) {
                    assertFalse(contains(clean, gone), "'$gone' removed (orientation $o)")
                }
                assertTrue(contains(clean, "ICC_PROFILE"), "colour profile kept")
                val exifCount = Regex("Exif\u0000\u0000").findAll(String(clean, Charsets.ISO_8859_1)).count()
                assertEquals(if (o == 1) 0 else 1, exifCount, "orientation $o")
                if (o != 1) assertTrue(clean.toList().windowed(ImageCleaner.minimalExif(o).size).any { it == ImageCleaner.minimalExif(o).toList() })
                assertEquals(0xD9, clean.last().toInt() and 0xFF, "ends at EOI")
                decodes(clean)
            }
        }
    }

    @Test
    fun theExifGoesAfterJfif() {
        val src = image("jpg") // ImageIO writes APP0 JFIF first
        assertEquals(0xE0, src[3].toInt() and 0xFF)
        val clean = ImageCleaner.clean(ImageFormat.JPEG, withSegments(src.copyOfRange(0, 2) + src.copyOfRange(2, src.size), segment(0xE1, exif(6, true))).let {
            // move the EXIF behind APP0 as cameras write it
            val app0Len = ((src[4].toInt() and 0xFF) shl 8) or (src[5].toInt() and 0xFF)
            val app0 = src.copyOfRange(2, 4 + app0Len)
            src.copyOfRange(0, 2) + app0 + segment(0xE1, exif(6, true)) + src.copyOfRange(4 + app0Len, src.size)
        })
        assertEquals(0xE0, clean[3].toInt() and 0xFF, "JFIF stays first")
        val app0Len = ((clean[4].toInt() and 0xFF) shl 8) or (clean[5].toInt() and 0xFF)
        assertEquals(0xE1, clean[4 + app0Len + 1].toInt() and 0xFF, "EXIF right after it")
        decodes(clean)
    }

    // --- PNG ---

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val t = type.toByteArray()
        val crc = CRC32().apply { update(t); update(data) }.value
        fun be(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        return be(data.size.toLong()) + t + data + be(crc)
    }

    @Test
    fun pngLosesTextTimeAndExif() {
        val src = image("png")
        val ihdrEnd = 8 + 25
        val dirty = src.copyOfRange(0, ihdrEnd) +
            chunk("tEXt", "Comment\u0000somewhere".toByteArray()) +
            chunk("iTXt", "XML:com.adobe.xmp\u0000\u0000\u0000\u0000\u0000GPS".toByteArray()) +
            chunk("zTXt", "Title\u0000\u0000x".toByteArray()) +
            chunk("tIME", ByteArray(7)) +
            chunk("eXIf", exif(6, false).copyOfRange(6, 60)) +
            chunk("gAMA", byteArrayOf(0, 0, 0xB1.toByte(), 0x8F.toByte())) +
            src.copyOfRange(ihdrEnd, src.size) + "trailing GPS".toByteArray()
        val clean = ImageCleaner.clean(ImageFormat.PNG, dirty)
        for (gone in listOf("tEXt", "iTXt", "zTXt", "tIME", "eXIf", "GPS", "somewhere")) assertFalse(contains(clean, gone), gone)
        assertTrue(contains(clean, "gAMA"))
        decodes(clean)
    }

    // --- GIF ---

    @Test
    fun gifLosesCommentsAndXmp() {
        val src = image("gif")
        // Insert extensions right before the first image descriptor (0x2C).
        val at = src.indexOfFirst { it == 0x2C.toByte() }.let { i -> (i downTo 13).first { src[it] == 0x2C.toByte() } }
        val comment = byteArrayOf(0x21, 0xFE.toByte(), 8) + "a place!".toByteArray() + byteArrayOf(0)
        val xmp = byteArrayOf(0x21, 0xFF.toByte(), 11) + "XMP DataXMP".toByteArray() + byteArrayOf(5) + "<GPS>".toByteArray() + byteArrayOf(0)
        val loop = byteArrayOf(0x21, 0xFF.toByte(), 11) + "NETSCAPE2.0".toByteArray() + byteArrayOf(3, 1, 0, 0, 0)
        val dirty = src.copyOfRange(0, at) + comment + xmp + loop + src.copyOfRange(at, src.size)
        val clean = ImageCleaner.clean(ImageFormat.GIF, dirty)
        assertFalse(contains(clean, "a place!"))
        assertFalse(contains(clean, "GPS"))
        assertTrue(contains(clean, "NETSCAPE2.0"), "the loop setting stays")
        decodes(clean)
    }

    // --- WebP ---

    private val vp8l1x1 = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==")

    private fun riffChunk(type: String, data: ByteArray): ByteArray {
        val n = data.size
        val head = type.toByteArray() + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte())
        return head + data + if (n % 2 == 1) byteArrayOf(0) else ByteArray(0)
    }

    @Test
    fun webpLosesExifAndXmpAndKeepsItsHeaderConsistent() {
        val vp8l = vp8l1x1.copyOfRange(12, vp8l1x1.size)
        val vp8x = riffChunk("VP8X", byteArrayOf(0x2C, 0, 0, 0, 0, 0, 0, 0, 0, 0)) // ICC|EXIF|XMP flags, 1x1
        val body = "WEBP".toByteArray() + vp8x + riffChunk("ICCP", "profile".toByteArray()) + vp8l +
            riffChunk("EXIF", exif(6, true).copyOfRange(6, 40)) + riffChunk("XMP ", "<GPS/>".toByteArray())
        val n = body.size
        val dirty = "RIFF".toByteArray() + byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()) + body
        val clean = ImageCleaner.clean(ImageFormat.WEBP, dirty)
        assertFalse(contains(clean, "EXIF"))
        assertFalse(contains(clean, "GPS"))
        assertTrue(contains(clean, "ICCP"))
        assertEquals(0x20, clean[20].toInt(), "only the ICC flag is left")
        val size = (clean[4].toInt() and 0xFF) or ((clean[5].toInt() and 0xFF) shl 8)
        assertEquals(clean.size - 8, size)
        // A file without metadata comes out unchanged.
        assertContentEquals(vp8l1x1, ImageCleaner.clean(ImageFormat.WEBP, vp8l1x1))
    }

    // --- detection and damage ---

    @Test
    fun formatsAreDetectedByContent() {
        assertEquals(ImageFormat.JPEG, ImageFormat.detect(image("jpg")))
        assertEquals(ImageFormat.PNG, ImageFormat.detect(image("png")))
        assertEquals(ImageFormat.GIF, ImageFormat.detect(image("gif")))
        assertEquals(ImageFormat.WEBP, ImageFormat.detect(vp8l1x1))
        assertEquals(null, ImageFormat.detect("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
        assertEquals(null, ImageFormat.detect(ByteArray(0)))
        assertEquals(ImageFormat.JPEG, ImageFormat.byExtension("JPEG"))
        assertEquals(null, ImageFormat.byExtension("svg"))
    }

    @Test
    fun truncatedFilesAreRejected() {
        for ((format, bytes) in listOf(ImageFormat.JPEG to image("jpg"), ImageFormat.PNG to image("png"), ImageFormat.GIF to image("gif"), ImageFormat.WEBP to vp8l1x1)) {
            for (cut in 0 until bytes.size - 1) {
                assertFailsWith<InvalidImageException>("$format cut at $cut") { ImageCleaner.clean(format, bytes.copyOf(cut)) }
            }
        }
    }

    @Test
    fun randomDamageNeverCrashes() {
        val rnd = kotlin.random.Random(4)
        for ((format, bytes) in listOf(ImageFormat.JPEG to image("jpg"), ImageFormat.PNG to image("png"), ImageFormat.GIF to image("gif"), ImageFormat.WEBP to vp8l1x1)) {
            repeat(2000) {
                val b = bytes.copyOf()
                repeat(1 + rnd.nextInt(4)) { b[rnd.nextInt(b.size)] = rnd.nextInt(256).toByte() }
                try {
                    ImageCleaner.clean(format, b)
                } catch (_: InvalidImageException) {
                }
            }
        }
    }
}
