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
