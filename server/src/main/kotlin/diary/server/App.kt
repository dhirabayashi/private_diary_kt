package diary.server

import diary.framework.data.DataStore
import diary.framework.data.Migrator
import diary.framework.data.SchemaCheck
import diary.framework.di.Container
import diary.framework.di.get
import diary.framework.di.module
import diary.framework.web.AccessLog
import diary.framework.web.ApiException
import diary.framework.web.Call
import diary.framework.web.Health
import diary.framework.web.RequestId
import diary.framework.web.SecurityHeaders
import diary.framework.web.StaticResources
import diary.framework.web.WebApp
import diary.framework.web.WebErrors
import diary.framework.web.webApp
import diary.lib.db.Database
import diary.lib.db.open
import diary.lib.http.HttpResponse
import diary.lib.log.Logger
import diary.lib.time.DateTime
import diary.server.entries.EntryService
import diary.server.entries.MIGRATIONS
import diary.server.entries.Messages
import diary.server.entries.TABLES
import diary.server.entries.entryRoutes
import diary.server.images.ImageService
import diary.server.images.ImageStore
import diary.server.images.imageRoutes
import diary.server.transfer.ExportService
import diary.server.transfer.ImportService
import diary.server.transfer.TempFiles
import diary.server.transfer.transferRoutes
import kotlin.time.Clock

/**
 * The framework's own error responses, as the original's router and server answered them (PLAN.md
 * 1.5, compared by the compatibility tests), plus the new limit on request bodies.
 */
class ServerErrors : WebErrors() {
    // chi's NotFound is net/http's: "404 page not found" with a newline, as text/plain (the default).
    override fun payloadTooLarge(call: Call, limit: Long): HttpResponse =
        ApiException(413, "PAYLOAD_TOO_LARGE", Messages.requestTooLarge(limit)).toResponse()

    override fun internal(call: Call, e: Throwable): HttpResponse =
        ApiException(500, "INTERNAL_ERROR", Messages.INTERNAL_ERROR).toResponse()
}

/** The parts of the API besides entries and images (import and export, M5). */
class Transfer(val imports: ImportService, val exports: ExportService, val temp: TempFiles, val zipMaxBytes: Long)

fun buildWebApp(log: Logger, entries: EntryService, images: ImageService, files: ImageStore, transfer: Transfer): WebApp = webApp(log) {
    errors = ServerErrors()
    // chi answers HEAD on a GET route with 405 (PLAN.md 1.5).
    autoHead = false
    install(RequestId)
    install(SecurityHeaders())
    install(AccessLog(log.child("access")))
    install(Health())
    routing {
        entryRoutes(entries)
        imageRoutes(images, files) { entries.exists(it) }
        transferRoutes(transfer.imports, transfer.exports, transfer.temp, transfer.zipMaxBytes)
    }
    install(StaticResources(root = "static", excludedPrefixes = listOf("/api/", "/data/")))
}

/** Applies pending migrations, then checks that the schema matches the table definitions (PLAN.md 2.5). */
fun openDataStore(db: Database, clock: Clock): DataStore {
    val store = DataStore(db)
    Migrator(store, MIGRATIONS) { DateTime.ofInstant(clock.now(), DateTime.JST).formatRfc3339() }.migrate()
    SchemaCheck.verify(store, TABLES)
    return store
}

fun appModule(config: AppConfig, log: Logger, clock: Clock = Clock.System) = module {
    single { config }
    single { log }
    // Opened at startup so that a locked DB or an SQLite file at DIARY_DB_PATH stops the server at once.
    // Closed (with a final checkpoint) when the container closes on shutdown.
    single<Database> { Database.open(get<AppConfig>().dbPath) }
    single<DataStore> { openDataStore(get(), clock) }
    single { ImageStore(java.nio.file.Path.of(get<AppConfig>().imageDir)) }
    single { ImageService(get(), get(), clock) }
    single { EntryService(get(), get(), clock) }
    single { TempFiles.besideDatabase(get<AppConfig>().dbPath) }
    single {
        val c = get<AppConfig>()
        val files = get<ImageStore>()
        Transfer(
            ImportService(get(), files, clock, zipLimits = diary.lib.zip.ZipLimits(maxEntries = c.zipMaxEntries), imageSpace = { files.usableSpace() }),
            ExportService(get(), files, get(), clock),
            get(),
            c.zipMaxBytes,
        )
    }
    single<WebApp> { buildWebApp(get(), get(), get(), get(), get()) }
}

fun appContainer(config: AppConfig, log: Logger, clock: Clock = Clock.System): Container =
    Container(listOf(appModule(config, log, clock))).start()
