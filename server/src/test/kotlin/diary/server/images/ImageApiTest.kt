package diary.server.images

import diary.framework.web.TestClient
import diary.framework.web.ApiException
import diary.lib.db.Database
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.buildWebApp
import diary.server.entries.EntryService
import diary.server.openDataStore
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

class ImageApiTest {
    private val dir = Files.createTempDirectory("images")
    private val store = openDataStore(Database.inMemory(), Clock.System)

    /** Every request must release the DB snapshots it read (storage v2 cannot checkpoint past them). */
    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")
    private val files = ImageStore(dir)
    private val images = ImageService(store, files, maxBytes = 200_000)
    private val client = TestClient(diary.server.testWebApp(store, files = files, images = images))

    private val boundary = "----boundary7MA4YWxkTrZu0gW"

    private fun png(): ByteArray {
        val img = BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(img, "png", it) }.toByteArray()
    }

    private fun jpeg(): ByteArray {
        val img = BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB)
        return ByteArrayOutputStream().also { ImageIO.write(img, "jpg", it) }.toByteArray()
    }

    /** A PNG with a text chunk saying where it was taken. */
    private fun pngWithLocation(): ByteArray {
        val p = png()
        val text = "Location\u0000Tokyo 35.68N".toByteArray()
        val crc = java.util.zip.CRC32().apply { update("tEXt".toByteArray()); update(text) }.value
        fun be(v: Long) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        val chunk = be(text.size.toLong()) + "tEXt".toByteArray() + text + be(crc)
        return p.copyOfRange(0, 33) + chunk + p.copyOfRange(33, p.size)
    }

    private fun multipart(field: String, filename: String?, data: ByteArray, disposition: String? = null): ByteArray {
        val d = disposition ?: ("form-data; name=\"$field\"" + (filename?.let { "; filename=\"$it\"" } ?: ""))
        return "--$boundary\r\nContent-Disposition: $d\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray() +
            data + "\r\n--$boundary--\r\n".toByteArray()
    }

    private fun upload(date: String, body: ByteArray, contentType: String = "multipart/form-data; boundary=$boundary") =
        client.request("POST", "/api/entries/$date/images", body, listOf("Content-Type" to contentType))

    private fun entry(date: String) = assertEquals(201, client.post("/api/entries", """{"date":"$date","body":"x"}""").status)

    private fun filename(json: String) = Regex("\"filename\":\"([^\"]+)\"").find(json)!!.groupValues[1]

    @Test
    fun anUploadIsCleanedStoredListedAndServed() {
        entry("2024-03-15")
        val r = upload("2024-03-15", multipart("image", "写真.PNG", pngWithLocation()))
        assertEquals(201, r.status, r.text)
        assertTrue(r.text.contains("\"original_name\":\"写真.PNG\""), r.text)
        assertTrue(r.text.contains("\"entry_id\":1,") && r.text.contains("\"order\":0,"), r.text)
        val name = filename(r.text)
        assertTrue(ImageStore.isStoredName(name) && name.endsWith(".png"), name)
        val stored = dir.resolve(name).readBytes()
        assertFalse(String(stored, Charsets.ISO_8859_1).contains("Tokyo"), "the location is not stored")
        assertTrue(dir.listDirectoryEntries().none { it.fileName.toString().endsWith(".tmp") })

        val served = client.get("/data/images/$name")
        assertEquals(200, served.status)
        assertEquals("image/png", served.header("Content-Type"))
        assertEquals("private, max-age=600", served.header("Cache-Control"), "kept briefly, in the browser only (ASVS 5.0 14.3.2)")
        // The photos are for their owner only, like the DB.
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(name))))
        assertContentEquals(stored, served.body)
        assertTrue(client.get("/api/entries/2024-03-15").text.contains(name))
        assertTrue(client.get("/api/entries").text.contains(name))
    }

    @Test
    fun theFirstSavesAtOnceAllSucceed() {
        // The directory does not exist yet; every save races to make it.
        repeat(20) { round ->
            val fresh = ImageStore(dir.resolve("race-$round"))
            val start = java.util.concurrent.CountDownLatch(1)
            val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
            val threads = List(8) {
                Thread {
                    start.await()
                    try { fresh.save(byteArrayOf(1, 2, 3), ".png") } catch (e: Throwable) { errors += e }
                }.also { it.start() }
            }
            start.countDown()
            threads.forEach { it.join() }
            assertTrue(errors.isEmpty(), errors.joinToString())
            assertEquals(8, dir.resolve("race-$round").listDirectoryEntries().size)
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve("race-$round"))))
        }
    }

    @Test
    fun theFileNameIsTheLastPathElement() {
        entry("2024-03-15")
        assertTrue(upload("2024-03-15", multipart("image", "C:/Users/me/x.jpg", jpeg())).text.contains("\"original_name\":\"x.jpg\""))
        val r = upload("2024-03-15", multipart("image", null, jpeg(), disposition = "form-data; name=\"image\"; filename*=UTF-8''%E5%86%99%E7%9C%9F.jpeg"))
        assertTrue(r.text.contains("\"original_name\":\"写真.jpeg\""), r.text)
        assertTrue(filename(r.text).endsWith(".jpeg"))
    }

    @Test
    fun theContentMustBeTheImageItsNameSays() {
        entry("2024-03-15")
        for ((name, data) in listOf(
            "a.txt" to png(), "a" to png(), "a.svg" to "<svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray(),
            "a.jpg" to png(), "a.png" to "not an image".toByteArray(), "a.png" to png().copyOf(40),
        )) {
            val r = upload("2024-03-15", multipart("image", name, data))
            assertEquals(400, r.status, name)
            assertEquals("""{"error":{"code":"INVALID_IMAGE","message":"対応していない画像形式です"}}""" + "\n", r.text)
        }
        assertTrue(dir.listDirectoryEntries().isEmpty(), "nothing was stored")
    }

    @Test
    fun requestErrorsUseTheOriginalsWords() {
        entry("2024-03-15")
        fun err(r: TestClient.Response) = r.status to Regex("\"message\":\"([^\"]*)\"").find(r.text)!!.groupValues[1]
        assertEquals(404 to "日記が見つかりません", err(upload("2024-01-01", multipart("image", "a.png", png()))))
        assertEquals(400 to "failed to parse multipart form", err(upload("2024-03-15", "{}".toByteArray(), "application/json")))
        assertEquals(400 to "failed to parse multipart form", err(upload("2024-03-15", "garbage".toByteArray())))
        assertEquals(400 to "image field required", err(upload("2024-03-15", multipart("file", "a.png", png()))))
        assertEquals(400 to "image field required", err(upload("2024-03-15", multipart("image", null, png()))))
        assertEquals(400 to "image field required", err(upload("2024-03-15", multipart("image", "", png()))))
    }

    @Test
    fun tooLargeImagesAreRefused() {
        entry("2024-03-15")
        val big = upload("2024-03-15", multipart("image", "a.png", png() + ByteArray(300_000)))
        assertEquals(413, big.status)
        assertTrue(big.text.contains("FILE_TOO_LARGE") && big.text.contains("ファイルサイズが大きすぎます（上限0MB）"), big.text)
        val justOver = upload("2024-03-15", multipart("image", "a.png", png() + ByteArray(200_000 - png().size + 1)))
        assertEquals(413, justOver.status, "over the image limit but within the request limit")
    }

    @Test
    fun imagesAreDeletedByIdAndWithTheirEntry() {
        entry("2024-03-15")
        val a = filename(upload("2024-03-15", multipart("image", "a.png", png())).text)
        val b = filename(upload("2024-03-15", multipart("image", "b.png", png())).text)
        assertEquals(400, client.delete("/api/images/abc").status)
        assertTrue(client.delete("/api/images/1x").text.contains("invalid image ID"))
        assertEquals(404, client.delete("/api/images/99").status)
        assertEquals(204, client.delete("/api/images/+1").status, "Go's ParseInt accepts a sign")
        assertFalse(Files.exists(dir.resolve(a)))
        assertEquals(404, client.get("/data/images/$a").status)
        assertEquals(404, client.delete("/api/images/1").status)
        assertEquals(204, client.delete("/api/entries/2024-03-15").status)
        assertFalse(Files.exists(dir.resolve(b)), "the entry's images went with it")
    }

    @Test
    fun onlyStoredNamesAreServed() {
        Files.writeString(dir.resolve("secret.txt"), "x")
        for (path in listOf("/data/images/", "/data/images/secret.txt", "/data/images/..%2Fsecret.txt", "/data/images/%2E%2E",
            "/data/images/00000000-0000-4000-8000-000000000000.PNG", "/data/images/00000000-0000-4000-8000-000000000000.png")) {
            val r = client.get(path)
            assertEquals(404, r.status, path)
        }
        assertEquals(listOf("404 page not found\n"), listOf(client.get("/data/images/x.png").text))
    }

    @Test
    fun aFailedInsertLeavesNoFile() {
        assertFailsWith<ApiException> { images.add("2024-01-01", "a.png", png()) }
        assertTrue(dir.listDirectoryEntries().isEmpty())
    }

    @Test
    fun aNewImageDirectoryIsForItsOwnerOnly() {
        val parent = Files.createTempDirectory("images-parent")
        val made = parent.resolve("data").resolve("images")
        ImageStore(made).save(byteArrayOf(1, 2, 3), ".png")
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(made)))
        // One made before (with the default umask) is tightened at the next save.
        Files.setPosixFilePermissions(made, java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"))
        ImageStore(made).save(byteArrayOf(4), ".png")
        assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(made)))
    }
}
