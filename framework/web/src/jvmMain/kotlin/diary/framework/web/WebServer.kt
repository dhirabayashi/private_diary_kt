package diary.framework.web

import diary.lib.http.HttpServer
import diary.lib.http.HttpServerConfig
import diary.lib.log.Logger
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Runs a [WebApp] on the HTTP server with a graceful shutdown on SIGINT/SIGTERM (PLAN.md 2.5):
 * stop accepting → finish in-flight requests → [onStopped] (e.g. close the DI container).
 */
class WebServer(
    private val app: WebApp,
    private val config: HttpServerConfig,
    private val log: Logger,
    private val grace: Duration = 10.seconds,
    private val onStopped: () -> Unit = {},
    /** Runs once the server listens (before requests are waited for). */
    private val onStarted: () -> Unit = {},
) {
    private val server = HttpServer(config, app, log)
    private val done = CountDownLatch(1)

    val localAddress get() = server.localAddress

    fun start(): WebServer {
        server.start()
        onStarted()
        return this
    }

    fun stop() {
        try {
            server.stop(grace)
        } finally {
            try { onStopped() } finally { done.countDown() }
        }
    }

    /** Starts, then blocks until the process is asked to terminate. */
    fun runUntilShutdown() {
        Runtime.getRuntime().addShutdownHook(Thread {
            log.info("shutting down")
            stop()
        })
        start()
        done.await()
    }
}
