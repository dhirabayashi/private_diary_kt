package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.framework.web.WebApp
import diary.framework.web.WebServer
import diary.framework.data.MigrationException
import diary.framework.data.SchemaMismatchException
import diary.lib.db.DbException
import diary.lib.http.HttpServerConfig
import diary.lib.log.LogSink
import diary.lib.log.Logger
import diary.shared.AppInfo
import java.net.InetSocketAddress
import kotlin.system.exitProcess

private object StdoutSink : LogSink {
    override fun write(line: String) = println(line)
}

fun main(args: Array<String>) {
    if (args.firstOrNull() == "sql") {
        val code = SqlShell(System.`in`, System.out, System.err, interactive = System.console() != null).run(args.drop(1), System.getenv())
        exitProcess(code)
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
    val server = WebServer(
        app = container.get<WebApp>(),
        config = HttpServerConfig(InetSocketAddress(config.bindAddress, config.port)),
        log = log.child("http"),
        onStopped = { container.close() },
    )
    server.runUntilShutdown()
}
