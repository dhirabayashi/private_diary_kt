package diary.server.auth

import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The QR codes of `diary totp`, read back with ZXing (a test-only dependency). */
class QrCodeTest {
    private fun read(q: QrCode): String {
        val scale = 4
        val quiet = 4
        val n = (q.size + 2 * quiet) * scale
        val pixels = IntArray(n * n) { i ->
            val mx = (i % n) / scale - quiet
            val my = (i / n) / scale - quiet
            if (mx in 0 until q.size && my in 0 until q.size && q.dark(mx, my)) 0 else 0xFFFFFF
        }
        val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(n, n, pixels)))
        return QRCodeReader().decode(bitmap, mapOf(DecodeHintType.PURE_BARCODE to true, DecodeHintType.CHARACTER_SET to "UTF-8")).text
    }

    @Test
    fun everyLengthUpToVersion10ReadsBack() {
        val rnd = Random(3)
        val sizes = HashSet<Int>()
        for (len in 0..213) {
            val s = String(CharArray(len) { "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789:/?=&%"[rnd.nextInt(68)] })
            val q = QrCode.encode(s.encodeToByteArray())
            sizes += q.size
            assertEquals(s, read(q), "length $len, version ${(q.size - 17) / 4}")
        }
        assertEquals((1..10).map { it * 4 + 17 }.toSet(), sizes, "every version was used")
        assertFailsWith<IllegalArgumentException> { QrCode.encode(ByteArray(214)) }
    }

    @Test
    fun theTotpUriReadsBackAndDrawsOnATerminal() {
        val uri = diary.lib.security.Totp.uri(diary.lib.security.Totp.newSecret(), "Diary", "owner")
        val q = QrCode.encode(uri.encodeToByteArray())
        assertEquals(uri, read(q))
        val text = q.toTerminal()
        assertEquals((q.size + 8 + 1) / 2, text.lines().count { it.isNotEmpty() })
        assertTrue(text.lines().first().contains("▀"))
    }
}
