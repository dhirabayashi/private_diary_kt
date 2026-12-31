package diary.server

import diary.framework.data.DataStore
import diary.framework.web.WebApp
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.entries.EntryService
import diary.server.images.ImageService
import diary.server.images.ImageStore
import diary.server.stats.StatsService
import diary.server.transfer.ExportService
import diary.server.transfer.ImportService
import diary.server.transfer.TempFiles
import kotlin.io.path.createTempDirectory
import kotlin.time.Clock

/** The whole web app on [store], with images and temporary files in fresh directories. */
fun testWebApp(
    store: DataStore,
    clock: Clock = Clock.System,
    files: ImageStore = ImageStore(createTempDirectory("test-images")),
    images: ImageService = ImageService(store, files, clock),
    imports: ImportService = ImportService(store, files, clock),
    zipMaxBytes: Long = 2L shl 30,
    temp: TempFiles = TempFiles(createTempDirectory("test-tmp")),
    security: Security = Security.localWithoutLogin(),
    log: Logger = Logger("t", MemoryLogSink()),
    gate: diary.server.transfer.TransferGate = diary.server.transfer.TransferGate(),
): WebApp {
    return buildWebApp(log, EntryService(store, files, clock), StatsService(store, clock), images, files, Transfer(imports, ExportService(store, files, temp, clock), temp, zipMaxBytes, gate), security)
}
