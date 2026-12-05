package diary.server

import diary.framework.di.Container
import diary.framework.di.get
import diary.framework.di.module
import diary.framework.web.AccessLog
import diary.framework.web.Health
import diary.framework.web.RequestId
import diary.framework.web.SecurityHeaders
import diary.framework.web.StaticResources
import diary.framework.web.WebApp
import diary.framework.web.webApp
import diary.lib.db.Database
import diary.lib.db.open
import diary.lib.log.Logger

/** Builds the web application. The API routes arrive in M2b; M1 serves the embedded SPA only. */
fun buildWebApp(log: Logger): WebApp = webApp(log) {
    install(RequestId)
    install(SecurityHeaders())
    install(AccessLog(log.child("access")))
    install(Health())
    install(StaticResources(root = "static", excludedPrefixes = listOf("/api/", "/data/")))
}

fun appModule(config: AppConfig, log: Logger) = module {
    single { config }
    single { log }
    // Opened at startup so that a locked DB or an SQLite file at DIARY_DB_PATH stops the server at once.
    // Closed (with a final checkpoint) when the container closes on shutdown.
    single<Database> { Database.open(get<AppConfig>().dbPath) }
    single<WebApp> { buildWebApp(get()) }
}

fun appContainer(config: AppConfig, log: Logger): Container = Container(listOf(appModule(config, log))).start()
