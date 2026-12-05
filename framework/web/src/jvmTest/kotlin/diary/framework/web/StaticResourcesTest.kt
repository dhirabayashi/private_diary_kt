package diary.framework.web

import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StaticResourcesTest {
    private val client = TestClient(webApp(Logger("t", MemoryLogSink())) {
        install(StaticResources(root = "test-static"))
        routing { get("/api/ping") { Responses.noContent() } }
    })

    @Test
    fun servesFilesWithTypeAndEtag() {
        val r = client.get("/app.js")
        assertEquals(200, r.status)
        assertEquals("text/javascript; charset=utf-8", r.header("Content-Type"))
        assertEquals("console.log(1)\n", r.text)
        val etag = r.header("ETag")!!
        assertTrue(etag.matches(Regex("\"[0-9a-f]{32}\"")))
        val again = client.get("/app.js", listOf("If-None-Match" to etag))
        assertEquals(304, again.status)
        assertEquals(0, again.body.size)
    }

    @Test
    fun spaFallback() {
        val index = client.get("/").text
        assertTrue(index.contains("<title>t</title>"))
        assertEquals(index, client.get("/entries/2026-12-05/edit").text)
        assertEquals(404, client.get("/missing.js").status)        // a file name: no fallback
        assertEquals(404, client.get("/api/unknown").status)       // API paths keep 404
        assertEquals(404, client.request("POST", "/entries").status)
        assertEquals(204, client.get("/api/ping").status)          // routes win over files
    }

    @Test
    fun refusesUnsafePathsAndDirectories() {
        for (p in listOf("/../secret.txt", "/%2e%2e/secret.txt", "/sub/..%2Fx.txt", "/.hidden.txt", "/sub", "/sub/", "/a%5Cb.txt", "/x%00.txt")) {
            val r = client.get(p)
            // Either refused outright, or (extension-less) answered with index.html — never a listing or another file.
            assertTrue(r.status == 404 || r.text.contains("<title>t</title>"), "$p -> ${r.status} ${r.text}")
        }
        assertEquals("nested\n", client.get("/sub/n.txt").text)
        assertNull(MimeTypes.forName("Makefile"))
        assertEquals("image/png", MimeTypes.forName("a/B.PNG"))
    }
}
