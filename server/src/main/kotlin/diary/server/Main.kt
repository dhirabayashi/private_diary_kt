package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.web.WebApp
import diary.framework.web.WebServer
import diary.framework.data.MigrationException
import diary.framework.data.SchemaMismatchException
import diary.lib.db.DbException
import diary.lib.http.HttpServer
import diary.lib.log.LogSink
import diary.lib.log.Logger
import diary.shared.AppInfo
import diary.server.auth.AuthService
import kotlin.system.exitProcess

private object StdoutSink : LogSink {
    override fun write(line: String) = println(line)
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "sql") {
        val code = SqlShell(System.`in`, System.out, System.err, interactive = System.console() != null).run(args.drop(1), System.getenv())
        exitProcess(code)
    }
    if (args.firstOrNull() == "passwd") {
        val console = System.console()
        val prompt: ((String) -> CharArray?)? = if (console == null) null else { p -> console.readPassword("%s", p) }
        exitProcess(PasswordCommand(System.`in`, System.out, System.err, prompt).run(args.drop(1), System.getenv()))
    }
    val log = Logger(AppInfo.NAME, StdoutSink)
    val reader = ConfigReader(ConfigSource(System.getenv(), args.toList()))
    val config = AppConfig(reader)
    try {
        reader.finish()
    } catch (e: ConfigException) {
        System.err.println(e.message)
        exitProcess(2)
    }
    log.info("starting", *reader.describe().toTypedArray())

    val listeners = try {
        Startup.listeners(config, log)
    } catch (e: StartupException) {
        log.error("cannot start", "error" to e.message)
        exitProcess(1)
    }

    val container = try {
        appContainer(config, log)
    } catch (e: DbException) {
        log.error("cannot open the database", "path" to config.dbPath, "error" to e.message)
        exitProcess(1)
    } catch (e: MigrationException) {
        log.error("cannot migrate the database", "path" to config.dbPath, "error" to e.message)
        exitProcess(1)
    } catch (e: SchemaMismatchException) {
        log.error("the database schema does not match this program", "path" to config.dbPath, "problems" to e.problems)
        exitProcess(1)
    }
    // PLAN.md S1: no default password, so a server that needs a login cannot start without one.
    if (config.auth && !container.get<AuthService>().hasPassword()) {
        log.error("no login password is set: run `diary passwd` (or DIARY_AUTH=off to use it on this Mac only, without a login)", "path" to config.dbPath)
        container.close()
        exitProcess(1)
    }
    if (!config.auth) log.warn("login is off (DIARY_AUTH=off): anyone who can use this Mac can read the diary")

    val redirect = listeners.redirect?.let { (cfg, handler) -> HttpServer(cfg, handler, log.child("redirect")) }
    val server = WebServer(
        app = container.get<WebApp>(),
        config = listeners.main,
        log = log.child("http"),
        onStarted = {
            listeners.socket?.let { Startup.restrictSocket(it) }
            redirect?.start()
        },
        onStopped = {
            try { redirect?.stop() } finally { listeners.watcher?.close(); container.close() }
        },
    )
    server.runUntilShutdown()
}
