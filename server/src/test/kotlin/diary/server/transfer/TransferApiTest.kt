package diary.server.transfer

import diary.framework.web.TestClient
import diary.lib.db.Database
import diary.lib.json.JsonParser
import diary.lib.json.JsonString
import diary.lib.zip.ByteArrayAccess
import diary.lib.zip.ZipReader
import diary.server.images.ImageStore
import diary.server.openDataStore
import diary.server.testWebApp
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class TransferApiTest {
    private class FixedClock(val now: Instant) : Clock { override fun now() = now }

    private val clock = FixedClock(Instant.parse("2024-03-14T15:30:00Z")) // 2024-03-15 00:30 JST
    private val imageDir = createTempDirectory("transfer-images")
    private val files = ImageStore(imageDir)
    private val store = openDataStore(Database.inMemory(), clock)

    /** Every request must release the DB snapshots it read (storage v2 cannot checkpoint past them). */
    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")
    private val temp = TempFiles(createTempDirectory("transfer-tmp"))
    private val client = TestClient(
        testWebApp(store, clock, files, imports = ImportService(store, files, clock, maxImageBytes = 50_000, maxTextBytes = 100_000), zipMaxBytes = 1L shl 20, temp = temp),
    )
    private val boundary = "----transferBoundary"

    private fun png(shade: Int = 0): ByteArray {
        val img = BufferedImage(5, 4, BufferedImage.TYPE_INT_RGB).also { it.setRGB(0, 0, shade) }
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private fun multipart(vararg parts: Triple<String, String?, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, filename, data) in parts) {
            out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"${filename?.let { "; filename=\"$it\"" } ?: ""}\r\n\r\n".toByteArray())
            out.write(data)
            out.write("\r\n".toByteArray())
        }
        out.write("--$boundary--\r\n".toByteArray())
        return out.toByteArray()
    }

    private fun post(path: String, body: ByteArray, contentType: String = "multipart/form-data; boundary=$boundary") =
        client.request("POST", path, body, listOf("Content-Type" to contentType))

    private fun importText(name: String, text: String, vararg extra: Triple<String, String?, ByteArray>, query: String = "") =
        post("/api/import$query", multipart(Triple("file", name, text.toByteArray()), *extra))

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z -> for ((n, d) in entries) { z.putNextEntry(java.util.zip.ZipEntry(n)); z.write(d); z.closeEntry() } }
        return out.toByteArray()
    }

    private fun importZip(zip: ByteArray, name: String = "backup.zip") = post("/api/import/zip", multipart(Triple("file", name, zip)))

    private fun message(r: TestClient.Response) = r.status to Regex("\"message\":\"([^\"]*)\"").find(r.text)!!.groupValues[1]

    // --- one text file ---

    @Test
    fun textImportCreatesAndAsksBeforeOverwriting() {
        val r = importText("20240310.txt", "インポートした本文")
        assertEquals(200, r.status, r.text)
        assertTrue(r.text.contains("\"entry_date\":\"2024-03-10\",\"body\":\"インポートした本文\",\"version\":1"), r.text)
        assertEquals(409 to "その日付にはすでに日記が存在します。上書きしますか？", message(importText("20240310.txt", "二回目")))
        val o = importText("20240310.txt", "上書き", Triple("overwrite", null, "true".toByteArray()))
        assertTrue(o.text.contains("\"body\":\"上書き\",\"version\":2"), o.text)
        assertTrue(importText("20240310.txt", "クエリで", query = "?overwrite=true").text.contains("\"version\":3"))
        assertEquals(200, importText("20240310.txt", "x", Triple("overwrite", null, "false".toByteArray()), query = "?overwrite=true").status, "the URL query wins, as in Go")
        assertEquals(409, importText("20240310.txt", "x", Triple("overwrite", null, "true".toByteArray()), query = "?overwrite=no").status)
    }

    @Test
    fun textImportRulesFollowTheOriginal() {
        for (bad in listOf("20240310.TXT", "2024031.txt", "20241301.txt", "note.txt", "20240310.md")) {
            assertEquals(400 to "不正なファイル名です", message(importText(bad, "x")), bad)
        }
        assertEquals(200, importText("dir/00000101.txt", "西暦0年").status, "the last path element; year 0000 as Go's time.Parse")
        assertEquals(200, importText("20990101.txt", "未来").status, "no future-date check in the import, as the original")
        assertEquals(400 to "failed to parse form", message(post("/api/import", "{}".toByteArray(), "application/json")))
        assertEquals(400 to "file field required", message(post("/api/import", multipart(Triple("other", "20240311.txt", "x".toByteArray())))))
        assertEquals(413 to "ファイルサイズが大きすぎます（上限10MB）", message(importText("20240311.txt", "x".repeat(10 * 1024 * 1024))))
        val invalid = post("/api/import", multipart(Triple("file", "20240312.txt", byteArrayOf('a'.code.toByte(), 0xFF.toByte(), 'b'.code.toByte()))))
        assertTrue(invalid.text.contains("\"body\":\"a�b\""), invalid.text)
    }

    // --- ZIP ---

    @Test
    fun zipImportTakesTextsAndTheirImages() {
        importText("20240105.txt", "既存")
        val pngA = png(1)
        val r = importZip(zip(
            "20240101.txt" to "一月一日".toByteArray(),
            "images/20240101/a.png" to pngA,
            "images/20240101/bad.txt" to "not an image".toByteArray(),
            "images/20240101/fake.png" to "not a png".toByteArray(),
            "images/20240101/big.png" to (png() + ByteArray(60_000)),
            "diary_export_x/20240102.txt" to "一月二日".toByteArray(),
            "diary_export_x/images/20240102/b\u0007名前.png" to png(2),
            "images/20240103/c.png" to png(3),
            "20240105.txt" to "上書きされない".toByteArray(),
            "images/20240105/d.png" to png(4),
            "images/../x.png" to png(5),
            "images/2024010/e.png" to png(6),
            "images/20240101.txt" to "画像の下のテキスト".toByteArray(),
            ".DS_Store" to ByteArray(3),
            "__MACOSX/._20240101.txt" to ByteArray(3),
            "dir/" to ByteArray(0),
        ))
        assertEquals(200, r.status, r.text)
        assertEquals(
            """{"data":{"imported":2,"skipped":[{"date":"2024-01-05","reason":"already_exists"}],"images_imported":2,"images_skipped":[""" +
                """{"path":"images/20240101/bad.txt","reason":"unsupported_format"},{"path":"images/20240101/fake.png","reason":"unsupported_format"},""" +
                """{"path":"images/20240101/big.png","reason":"too_large"},{"path":"images/20240103/c.png","reason":"no_entry"},""" +
                """{"path":"images/20240105/d.png","reason":"entry_skipped"},{"path":"images/../x.png","reason":"invalid_path"},""" +
                """{"path":"images/2024010/e.png","reason":"invalid_path"},{"path":"images/20240101.txt","reason":"invalid_path"}]}}""" + "\n",
            r.text,
        )
        val day1 = client.get("/api/entries/2024-01-01").text
        assertTrue(day1.contains("\"body\":\"一月一日\"") && day1.contains("\"original_name\":\"a.png\""), day1)
        assertTrue(client.get("/api/entries/2024-01-02").text.contains("\"original_name\":\"b名前.png\""), "control characters removed")
        assertTrue(client.get("/api/entries/2024-01-05").text.contains("\"body\":\"既存\""))
        assertEquals(2, imageDir.listDirectoryEntries().size)
    }

    @Test
    fun zipImportErrors() {
        assertEquals(400 to "zip ファイルのみ対応しています", message(importZip(zip("20240101.txt" to "x".toByteArray()), name = "backup.tar")))
        assertEquals(400 to "ZIPファイルが読み込めません", message(importZip("not a zip".toByteArray())))
        assertEquals(400 to "file field required", message(post("/api/import/zip", multipart(Triple("other", "a.zip", ByteArray(1))))))
        assertEquals(400 to "failed to parse form", message(post("/api/import/zip", "x".toByteArray(), "text/plain")))
        assertEquals(413 to "ファイルサイズが大きすぎます（上限1MB）", message(importZip(ByteArray(1 shl 20))))
        assertEquals(413 to "ファイルサイズが大きすぎます（上限0MB）", message(importZip(zip("20240101.txt" to ByteArray(200_000)))), "a text over the limit stops it first")
        assertEquals(404, client.get("/api/entries/2024-01-01").status, "nothing was imported")
        assertEquals(0L, Files.list(temp.dir).use { it.count() }, "uploads are deleted after the import")
    }

    // --- export ---

    private fun unzip(b: ByteArray): List<Pair<String, ByteArray>> = ZipInputStream(ByteArrayInputStream(b)).use { z ->
        generateSequence { z.nextEntry }.map { it.name to z.readBytes() }.toList()
    }

    @Test
    fun exportWritesTextsAndImagesNewestFirst() {
        importZip(zip(
            "20240101.txt" to "一".toByteArray(), "images/20240101/a.png" to png(1), "images/20240101/b" to png(3),
            "20240102.txt" to "二".toByteArray(),
        ))
        // A second image with the same name on the same day (uploaded later).
        val up = client.request("POST", "/api/entries/2024-01-01/images", multipart(Triple("image", "a.png", png(2))), listOf("Content-Type" to "multipart/form-data; boundary=$boundary"))
        assertEquals(201, up.status, up.text)
        val r = client.get("/api/export")
        assertEquals(200, r.status)
        assertEquals("application/zip", r.header("Content-Type"))
        assertEquals("attachment; filename=diary_export_20240101_20240102.zip", r.header("Content-Disposition"))
        val entries = unzip(r.body)
        assertEquals(listOf("20240102.txt", "20240101.txt", "images/20240101/a.png", "images/20240101/a (2).png"), entries.map { it.first })
        assertEquals("二", entries[0].second.decodeToString())
        assertEquals(
            listOf("diary_export_20240101_20240101.zip", "diary_export_20240301_20240331.zip"),
            listOf(client.get("/api/export?to=2024-01-01"), client.get("/api/export?from=2024-03-01&to=2024-03-31")).map { it.header("Content-Disposition")!!.substringAfter("filename=") },
        )
        // No entries in the range and no "to": today (JST) labels the end, as in the original.
        assertEquals("attachment; filename=diary_export_20300101_20240315.zip", client.get("/api/export?from=2030-01-01").header("Content-Disposition"))
        assertEquals(0L, Files.list(temp.dir).use { it.count() }, "the temporary ZIPs were deleted after sending")
    }

    @Test
    fun aRoundTripKeepsDatesBodiesImagesOrderAndNames() {
        importZip(zip(
            "20240101.txt" to "一月一日\n二行目".toByteArray(), "images/20240101/z.png" to png(9), "images/20240101/写真.png" to png(8),
            "20240102.txt" to "".toByteArray(), "20240103.txt" to "長い日の日記。\n".repeat(3000).toByteArray(),
        ))
        val exported = client.get("/api/export").body
        val fresh = openDataStore(Database.inMemory(), clock)
        val freshDir = createTempDirectory("fresh-images")
        val other = TestClient(testWebApp(fresh, clock, ImageStore(freshDir)))
        val r = other.request("POST", "/api/import/zip", multipart(Triple("file", "export.zip", exported)), listOf("Content-Type" to "multipart/form-data; boundary=$boundary"))
        assertTrue(r.text.contains("\"imported\":3") && r.text.contains("\"images_imported\":2"), r.text)
        val again = other.get("/api/export").body
        val a = unzip(exported)
        val b = unzip(again)
        // Texts are compressed when that helps; images never are (PLAN.md "M9 の 6").
        val methods = ZipReader(ByteArrayAccess(exported)).entries.associate { it.name to it.method }
        assertEquals(mapOf("20240103.txt" to 8, "20240102.txt" to 0, "20240101.txt" to 0, "images/20240101/z.png" to 0, "images/20240101/写真.png" to 0), methods)
        assertEquals(a.map { it.first }, b.map { it.first })
        for ((x, y) in a.zip(b)) assertContentEquals(x.second, y.second, x.first)
    }

    private fun upload(date: String, name: String, data: ByteArray) {
        val r = post("/api/entries/$date/images", multipart(Triple("image", name, data)))
        assertEquals(201, r.status, r.text)
    }

    private fun names(c: TestClient, date: String) =
        Regex("\"original_name\":(\"(?:[^\"\\\\]|\\\\.)*\")").findAll(c.get("/api/entries/$date").text)
            .map { (JsonParser.parse(it.groupValues[1]) as JsonString).value }.toList()

    @Test
    fun anExportComesBackWhateverTheImagesAreCalled() {
        importText("20240101.txt", "一")
        val long = "長".repeat(300)
        for ((i, n) in listOf("10:30.png", "raw\\back.png", "two\\\\back.png", "bell\u0007.png", "$long.png").withIndex()) upload("2024-01-01", n, png(i))
        assertEquals(listOf("10:30.png", "raw\\back.png", "two\\back.png", "bell\u0007.png", "$long.png"), names(client, "2024-01-01"))
        val other = TestClient(testWebApp(openDataStore(Database.inMemory(), clock), clock, ImageStore(createTempDirectory("fresh-images"))))
        val r = other.request("POST", "/api/import/zip", multipart(Triple("file", "export.zip", client.get("/api/export").body)), listOf("Content-Type" to "multipart/form-data; boundary=$boundary"))
        assertTrue(r.text.contains("\"images_imported\":5,\"images_skipped\":[]"), r.text)
        // The exceptions of PLAN.md 2.6: no control characters, at most 255 code points with the extension.
        assertEquals(listOf("10:30.png", "raw\\back.png", "two\\back.png", "bell.png", "長".repeat(251) + ".png"), names(other, "2024-01-01"))
    }

    @Test
    fun onlyTheImagesOwnNameMayHaveColonsAndBackslashes() {
        val r = importZip(zip(
            "20240101.txt" to "一".toByteArray(), "C:/images/20240101/a.png" to png(1), "x\\y/images/20240101/b.png" to png(2),
            "/images/20240101/c.png" to png(3), "images/20240101/../d.png" to png(4), "images/20240101/..\\..\\e.png" to png(5),
        ))
        assertTrue(r.text.contains("\"images_imported\":1"), r.text)
        assertEquals(4, Regex("invalid_path").findAll(r.text).count(), r.text)
        assertEquals(listOf("..\\..\\e.png"), names(client, "2024-01-01"))
        assertEquals(1, imageDir.listDirectoryEntries().size, "stored under a name of its own")
    }

    @Test
    fun anExportGoesOnWithoutImagesWhoseFilesAreGone() {
        importText("20240101.txt", "一")
        upload("2024-01-01", "gone.png", png(1))
        val gone = imageDir.listDirectoryEntries().single()
        upload("2024-01-01", "there.png", png(2))
        assertEquals(listOf("20240101.txt", "images/20240101/gone.png", "images/20240101/there.png"), unzip(client.get("/api/export").body).map { it.first })
        Files.delete(gone)
        val r = client.get("/api/export")
        assertEquals(200, r.status, r.text)
        val entries = unzip(r.body)
        assertEquals(listOf("20240101.txt", "images/20240101/there.png", "missing_images.txt"), entries.map { it.first })
        assertTrue(entries.last().second.decodeToString().endsWith("\n\nimages/20240101/gone.png（${gone.fileName}）\n"), entries.last().second.decodeToString())
        val f = ExportService(store, files, temp, clock).zip("", "")
        Files.delete(f.path)
        assertEquals(1, f.images, "only what is in the archive counts")
        val other = TestClient(testWebApp(openDataStore(Database.inMemory(), clock), clock, ImageStore(createTempDirectory("fresh-images"))))
        val back = other.request("POST", "/api/import/zip", multipart(Triple("file", "export.zip", r.body)), listOf("Content-Type" to "multipart/form-data; boundary=$boundary"))
        assertTrue(back.text.contains("\"imported\":1,\"skipped\":[],\"images_imported\":1,\"images_skipped\":[]"), "the list is not taken for an entry: ${back.text}")
        // Not gone but unreadable: an archive that hides that would pass for a whole one.
        Files.createDirectory(gone)
        assertEquals(500, client.get("/api/export").status)
    }

    @Test
    fun oneEntryDownloadsAsText() {
        importText("20240310.txt", "ダウンロード")
        val r = client.get("/api/entries/2024-03-10/export")
        assertEquals("text/plain; charset=utf-8", r.header("Content-Type"))
        assertEquals("attachment; filename=20240310.txt", r.header("Content-Disposition"))
        assertEquals("ダウンロード", r.text)
        assertEquals(404, client.get("/api/entries/2024-01-01/export").status)
    }

    @Test
    fun oneZipImportAndOneExportAtATime() {
        // ASVS 5.0 2.4.1, 15.2.2: a second heavy request while one runs is refused, not queued.
        val gate = TransferGate()
        val c = TestClient(testWebApp(store, clock, files, zipMaxBytes = 1L shl 20, temp = temp, gate = gate))
        fun zipImport() = c.request("POST", "/api/import/zip", multipart(Triple("file", "b.zip", zip("20240101.txt" to "x".toByteArray()))),
            listOf("Content-Type" to "multipart/form-data; boundary=$boundary"))
        gate.imports.acquire()
        val busy = zipImport()
        assertEquals(429, busy.status)
        assertTrue("\"code\":\"BUSY\"" in busy.text, busy.text)
        assertEquals(200, c.get("/api/export").status, "an export is not held up by an import")
        gate.imports.release()
        assertEquals(200, zipImport().status)
        gate.exports.acquire()
        assertEquals(429, c.get("/api/export").status)
        assertEquals(200, c.get("/api/entries/2024-01-01/export").status, "one entry is not limited")
        gate.exports.release()
        assertEquals(200, c.get("/api/export").status)
    }

    /** An archive of STORED entries, so that a changed byte breaks one entry's CRC and nothing else. */
    private fun storedZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { z ->
            z.setMethod(ZipOutputStream.STORED)
            for ((n, d) in entries) {
                z.putNextEntry(java.util.zip.ZipEntry(n).also { e -> e.size = d.size.toLong(); e.crc = java.util.zip.CRC32().also { it.update(d) }.value })
                z.write(d)
                z.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun aDamagedImageDoesNotStopTheImport() {
        val image = png(1)
        val archive = storedZip("20240101.txt" to "a".toByteArray(), "20240102.txt" to "b".toByteArray(), "20240103.txt" to "c".toByteArray(),
            "images/20240102/bad.png" to image, "images/20240102/good.png" to png(2))
        val at = (0..archive.size - image.size).first { i -> image.indices.all { archive[i + it] == image[it] } } + image.size / 2
        archive[at] = (archive[at] + 1).toByte()
        val r = importZip(archive)
        assertEquals("""{"data":{"imported":3,"skipped":[],"images_imported":1,"images_skipped":[{"path":"images/20240102/bad.png","reason":"unreadable"}]}}""", r.text.trim())
    }

    /** Random numbers with leading zeros too (1 in 16), or the next start would not know the file. */
    @Test
    fun temporaryNamesAlwaysHave16Digits() {
        val files = TempFiles(createTempDirectory("names"))
        repeat(500) {
            val name = files.create("upload-", ".zip").fileName.toString()
            assertTrue(Regex("upload-[0-9a-f]{16}\\.zip").matches(name), name)
        }
    }

    @Test
    fun startingRemovesOnlyItsOwnTemporaryFiles() {
        val dir = createTempDirectory("own-tmp")
        val left = TempFiles(dir).let { listOf(it.create("upload-", ".zip"), it.create("export-", ".zip")) }
        val mine = listOf("note.txt", "upload-photos.zip", "upload-1.zip", "export-20240101.zip", "export-20240101123456.zip").map { Files.writeString(dir.resolve(it), "x") }
        val folder = Files.createDirectories(dir.resolve("sub/deep"))
        TempFiles(dir)
        assertTrue(left.none { Files.exists(it) }, "left over from a crash")
        assertTrue((mine + listOf(folder)).all { Files.exists(it) }, "the user's own")
    }
}
