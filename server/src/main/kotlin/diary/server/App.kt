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
import diary.framework.web.CsrfToken
import diary.framework.web.Forwarding
import diary.framework.web.IpRange
import diary.framework.web.RequireSession
import diary.framework.web.SameOrigin
import diary.framework.web.SessionCookie
import diary.framework.web.Plugin
import diary.framework.web.withHeaders
import diary.lib.security.SessionStore
import diary.lib.security.SessionLimits
import diary.framework.web.Sessions
import diary.framework.web.Health
import diary.framework.web.RequestId
import diary.framework.web.SecurityHeaders
import diary.framework.web.StaticResources
import diary.framework.web.WebApp
import diary.framework.web.WebErrors
import diary.framework.web.webApp
import diary.lib.db.Database
import diary.lib.db.keptV1Files
import diary.lib.db.open
import diary.lib.http.HttpResponse
import diary.lib.log.Logger
import diary.lib.time.DateTime
import diary.server.auth.AuthErrors
import diary.server.auth.AuthService
import diary.server.auth.authRoutes
import diary.server.entries.EntryService
import diary.server.entries.MIGRATIONS
import diary.server.entries.Messages
import diary.server.entries.TABLES
import diary.server.entries.entryRoutes
import diary.server.images.ImageService
import diary.server.images.ImageStore
import diary.server.images.imageRoutes
import diary.server.stats.StatsService
import diary.server.stats.statsRoutes
import diary.server.transfer.ExportService
import diary.server.transfer.ImportService
import diary.server.transfer.TempFiles
import diary.server.transfer.TransferGate
import diary.server.transfer.transferRoutes
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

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

/**
 * Who may use the server and from where (PLAN.md S1). [auth] null: no login (local mode with
 * DIARY_AUTH=off). [https]: the client reaches us over HTTPS (our TLS, or a proxy's).
 */
class Security(
    val auth: AuthService?,
    val sessions: SessionStore,
    val hosts: List<String>,
    val https: Boolean,
    /** Set in proxy mode: whose forwarding headers to believe (empty with a Unix domain socket). */
    val trustedProxies: List<IpRange>? = null,
    /** HSTS for subdomains too (DIARY_HSTS_SUBDOMAINS; ASVS 5.0 3.4.1 at L2). */
    val hstsSubdomains: Boolean = false,
) {
    companion object {
        /** Local mode without a login: the original's behaviour, plus the host and origin checks. */
        fun localWithoutLogin() = Security(null, SessionStore(), listOf("localhost", "127.0.0.1", "[::1]"), https = false)
    }
}

/**
 * API answers hold diary text: no cache keeps them, in the browser or on the way (ASVS 5.0 14.2.2,
 * 14.3.2). A response that sets its own Cache-Control keeps it.
 */
private object NoStoreForApi : Plugin {
    override fun install(app: diary.framework.web.WebAppBuilder) {
        app.transform { call, r -> if (call.path.startsWith("/api/")) r.withHeaders(false, "Cache-Control" to "no-store") else r }
    }
}

/** API paths and images need a session; the pages (static files) and the session state do not. */
private fun needsLogin(call: Call): Boolean {
    val p = call.path
    return (p.startsWith("/api/") && !p.startsWith("/api/auth/")) || p.startsWith("/data/")
}

/** The parts of the API besides entries and images (import and export, M5). */
class Transfer(val imports: ImportService, val exports: ExportService, val temp: TempFiles, val zipMaxBytes: Long, val gate: TransferGate = TransferGate())

fun buildWebApp(log: Logger, entries: EntryService, stats: StatsService, images: ImageService, files: ImageStore, transfer: Transfer, security: Security, audit: Audit = Audit(log)): WebApp = webApp(log) {
    errors = ServerErrors()
    // chi answers HEAD on a GET route with 405 (PLAN.md 1.5).
    autoHead = false
    install(RequestId)
    // HSTS only where HTTPS is guaranteed (PLAN.md S1); a year, this host only unless asked for subdomains.
    val hsts = "max-age=31536000" + if (security.hstsSubdomains) "; includeSubDomains" else ""
    install(SecurityHeaders(extra = if (security.https) listOf("Strict-Transport-Security" to hsts) else emptyList()))
    // API answers hold diary text: no cache keeps them, in the browser or on the way (ASVS 5.0 14.2.2, 14.3.2).
    install(NoStoreForApi)
    install(AccessLog(log.child("access")))
    install(Health())
    val health: (Call) -> Boolean = { it.path == "/healthz" }
    install(Forwarding(if (security.https && security.trustedProxies == null) "https" else "http", security.trustedProxies))
    install(SameOrigin(
        security.hosts,
        badHost = { AuthErrors.badHost().toResponse() },
        crossOrigin = { call ->
            audit.warn(call, "request.cross_origin", "method" to call.method, "path" to call.path)
            AuthErrors.crossOrigin().toResponse()
        },
        requireHttps = security.trustedProxies != null,
        notHttps = { AuthErrors.httpsRequired().toResponse() },
        exempt = health,
    ))
    if (security.auth != null) {
        val cookie = if (security.https) SessionCookie.https("diary_session") else SessionCookie.plain("diary_session")
        install(Sessions(security.sessions, cookie))
        // The login itself has no token yet (a stale cookie may still name a live session); the
        // same-origin check above guards it.
        install(CsrfToken(
            rejected = { call ->
                audit.warn(call, "request.csrf_failed", "method" to call.method, "path" to call.path)
                AuthErrors.csrf().toResponse()
            },
            exempt = { it.path == "/api/auth/login" },
        ))
        install(RequireSession(::needsLogin) { AuthErrors.unauthorized().toResponse() })
    }
    routing {
        authRoutes(security.auth, audit, security.sessions)
        entryRoutes(entries, audit)
        statsRoutes(stats)
        imageRoutes(images, files, audit) { entries.exists(it) }
        transferRoutes(transfer.imports, transfer.exports, transfer.temp, transfer.zipMaxBytes, audit, transfer.gate)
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
    single<Database> {
        val path = get<AppConfig>().dbPath
        Database.open(path).also {
            // The move to the new file format (PLAN.md 2.3) keeps the old file, which has the whole diary up to then.
            for (f in Database.keptV1Files(path)) log.info("the database file from before the move to the new format is still there; delete it once the diary looks right", "path" to f.toString())
        }
    }
    single<DataStore> { openDataStore(get(), clock) }
    single { ImageStore(java.nio.file.Path.of(get<AppConfig>().imageDir)) }
    single { ImageService(get(), get(), clock) }
    single { EntryService(get(), get(), clock) }
    single { StatsService(get(), clock) }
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
    single { Audit(log) }
    single { AuthService(get(), clock) }
    single {
        val c = get<AppConfig>()
        Security(
            auth = if (c.auth) get<AuthService>() else null,
            sessions = SessionStore(SessionLimits(idle = c.sessionIdleMinutes.minutes, absolute = c.sessionMaxHours.hours), clock),
            hosts = c.hosts,
            https = c.mode != Mode.LOCAL,
            trustedProxies = if (c.mode == Mode.PROXY) c.trustedProxies else null,
            hstsSubdomains = c.hstsSubdomains,
        )
    }
    single<WebApp> { buildWebApp(get(), get(), get(), get(), get(), get(), get(), get()) }
}

fun appContainer(config: AppConfig, log: Logger, clock: Clock = Clock.System): Container =
    Container(listOf(appModule(config, log, clock))).start()
