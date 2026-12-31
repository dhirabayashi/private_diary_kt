package diary.lib.http

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class MultipartTest {
    private val b = "----WebKitFormBoundaryAbC123"

    private fun body(vararg parts: String, preamble: String = "", epilogue: String = "") =
        (preamble + parts.joinToString("") { "--$b\r\n$it\r\n" } + "--$b--\r\n" + epilogue).encodeToByteArray()

    @Test
    fun aBrowserUpload() {
        val parts = Multipart.parse(
            body(
                "Content-Disposition: form-data; name=\"image\"; filename=\"写真 1.JPG\"\r\nContent-Type: image/jpeg\r\n\r\n\u0000\u0001\r\n--not-the-boundary",
                "Content-Disposition: form-data; name=\"note\"\r\n\r\nhello",
            ),
            Multipart.boundary("multipart/form-data; boundary=$b"),
        )
        assertEquals(2, parts.size)
        assertEquals("image", parts[0].name)
        assertEquals("写真 1.JPG", parts[0].filename)
        assertEquals("image/jpeg", parts[0].contentType)
        assertContentEquals("\u0000\u0001\r\n--not-the-boundary".encodeToByteArray(), parts[0].data)
        assertEquals("note", parts[1].name)
        assertNull(parts[1].filename)
        assertEquals("hello", parts[1].data.decodeToString())
    }

    @Test
    fun preambleEpilogueAndEmptyParts() {
        val parts = Multipart.parse(body("Content-Disposition: form-data; name=a\r\n\r\n", "\r\n", preamble = "ignored\r\n", epilogue = "also ignored"), b)
        assertEquals(2, parts.size)
        assertEquals(0, parts[0].data.size)
        assertEquals(0, parts[1].headers.size)
        assertEquals(emptyList(), Multipart.parse("--$b--".encodeToByteArray(), b))
    }

    @Test
    fun mediaTypesFollowGo() {
        val m = MediaType.parse("Form-Data; NAME=\"a\\\"b\"; filename*=UTF-8''%E5%86%99%E7%9C%9F.png; filename=\"fallback.png\";")
        assertEquals("form-data", m.type)
        assertEquals("a\"b", m.params["name"])
        assertEquals("写真.png", m.params["filename"], "the RFC 2231 value wins")
        assertEquals("x.png", MediaType.parse("form-data; filename*=ISO-8859-1''x; filename=x.png").params["filename"], "other charsets are ignored")
        // As Go: a backslash escapes only what a token cannot have, so a browser's file name keeps its own.
        for ((sent, name) in listOf("raw\\back.png" to "raw\\back.png", "two\\\\back.png" to "two\\back.png", "q\\\"q.png" to "q\"q.png", "a\\:b.png" to "a:b.png")) {
            assertEquals(name, MediaType.parse("form-data; filename=\"$sent\"").params["filename"], sent)
        }
        for (bad in listOf("", "; a=b", "form-data; name", "form-data; name=\"x", "form-data; a=1; a=2", "form-data name=a")) {
            assertFailsWith<MultipartException>(bad) { MediaType.parse(bad) }
        }
    }

    @Test
    fun theContentTypeMustBeFormData() {
        assertEquals("x", Multipart.boundary("multipart/form-data; boundary=x"))
        for (bad in listOf(null, "application/json", "multipart/mixed; boundary=x", "multipart/form-data", "multipart/form-data; boundary=\"\"")) {
            assertFailsWith<MultipartException>("$bad") { Multipart.boundary(bad) }
        }
    }

    @Test
    fun malformedBodiesAreRejected() {
        val cases = listOf(
            "" to "empty",
            "no boundary at all" to "missing",
            "--$b\r\nContent-Disposition: form-data; name=a\r\n\r\nunterminated" to "no closing delimiter",
            "--${b}x\r\n\r\n" to "boundary followed by other characters",
            "--$b\r\nno colon\r\n\r\nx\r\n--$b--" to "bad header",
            "--$b\r\n Content-Disposition: x\r\n\r\nx\r\n--$b--" to "folded header",
        )
        for ((text, why) in cases) assertFailsWith<MultipartException>(why) { Multipart.parse(text.encodeToByteArray(), b) }
        val many = body(*Array(101) { "Content-Disposition: form-data; name=p$it\r\n\r\nx" })
        assertFailsWith<MultipartException>("too many parts") { Multipart.parse(many, b) }
        val longHeader = body("X: " + "a".repeat(9000) + "\r\n\r\nx")
        assertFailsWith<MultipartException>("header too long") { Multipart.parse(longHeader, b) }
    }
}

class MultipartStreamTest {
    private val b = "XyZ"

    /** Every piece size gives the same parts as reading at once (the delimiter may be split anywhere). */
    @Test
    fun pieceSizesDoNotMatter() {
        val data = ByteArray(5000) { (it * 7).toByte() } + "\r\n--XyNot".encodeToByteArray() + ByteArray(100) { 13 }
        val body = "pre\r\n--$b\r\nContent-Disposition: form-data; name=\"f\"; filename=\"a.zip\"\r\n\r\n".encodeToByteArray() + data +
            "\r\n--$b\r\nContent-Disposition: form-data; name=\"overwrite\"\r\n\r\ntrue\r\n--$b--".encodeToByteArray()
        for (piece in listOf(1, 2, 3, 7, 64, 1000, 100_000)) {
            var pos = 0
            val got = ArrayList<Pair<String?, ByteArray>>()
            Multipart.stream({ buf, off, len ->
                if (pos >= body.size) -1 else minOf(len, piece, body.size - pos).also { body.copyInto(buf, off, pos, pos + it); pos += it }
            }, b) { head ->
                object : PartReceiver {
                    val out = ArrayList<Byte>()
                    override fun write(buf: ByteArray, off: Int, len: Int) { for (k in off until off + len) out += buf[k] }
                    override fun end() { got += head.name to out.toByteArray() }
                }
            }
            assertEquals(listOf("f", "overwrite"), got.map { it.first }, "piece $piece")
            assertContentEquals(data, got[0].second, "piece $piece")
            assertEquals("true", got[1].second.decodeToString())
        }
    }
}
