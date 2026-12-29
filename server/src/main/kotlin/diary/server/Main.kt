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
import java.io.IOException
import kotlin.system.exitProcess

private object StdoutSink : LogSink {
    override fun write(line: String) = println(line)
}

/** Asks at the terminal without echo; null if there is none. */
private fun terminalPrompt(): ((String) -> CharArray?)? = System.console()?.let { console -> { p -> console.readPassword("%s", p) } }

fun main(args: Array<String>) {
    if (args.firstOrNull() == "sql") {
        val code = SqlShell(System.`in`, System.out, System.err, interactive = System.console() != null).run(args.drop(1), System.getenv())
        exitProcess(code)
    }
    if (args.firstOrNull() == "totp") {
        exitProcess(TotpCommand(System.`in`, System.out, System.err, terminal = System.console() != null).run(args.drop(1), System.getenv()))
    }
    if (args.firstOrNull() == "backup") exitProcess(BackupCommand(System.out, System.err, System.`in`, terminalPrompt()).run(args.drop(1), System.getenv()))
    if (args.firstOrNull() == "restore") exitProcess(RestoreCommand(System.out, System.err, System.`in`, terminalPrompt()).run(args.drop(1), System.getenv()))
    if (args.firstOrNull() == "passwd") {
        exitProcess(PasswordCommand(System.`in`, System.out, System.err, terminalPrompt()).run(args.drop(1), System.getenv()))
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

    DataDir.prepare(config.dbPath)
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
        log.error("no login password is set: run `diary passwd` first", "path" to config.dbPath)
        container.close()
        exitProcess(1)
    }
    // ASVS 5.0 6.3.3: where the server is reachable from other machines, a second factor too.
    if (config.auth && config.mode != Mode.LOCAL && !container.get<AuthService>().hasTotp()) {
        log.error("no TOTP is set: run `diary totp` first (tls and proxy modes need a second factor)", "path" to config.dbPath)
        container.close()
        exitProcess(1)
    }
    log.info("login", "required" to config.auth)
    // `diary passwd` runs with the server stopped, so a changed password shows here, as a new time.
    val audit = container.get<Audit>()
    audit.info("server.started", "mode" to config.mode.name.lowercase(), "login_required" to config.auth,
        "password_set_at" to if (config.auth) container.get<AuthService>().passwordSetAt() else null,
        "totp" to (config.auth && container.get<AuthService>().hasTotp()),
        "totp_set_at" to if (config.auth) container.get<AuthService>().totpSetAt() else null)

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
            audit.info("server.stopped")
            try { redirect?.stop() } finally { listeners.watcher?.close(); container.close() }
        },
    )
    try {
        server.runUntilShutdown()
    } catch (e: IOException) {
        // The main or the redirect port cannot be listened on. Exiting runs the shutdown hook, which stops
        // the other server and closes the database.
        log.error("cannot start", "error" to e.message)
        exitProcess(1)
    }
}
