package diary.framework.web

import diary.lib.http.HttpHandler
import diary.lib.http.HttpIoException
import diary.lib.http.HttpRequest
import diary.lib.http.HttpResponse
import diary.lib.log.Logger
import kotlin.reflect.KClass
import kotlin.time.TimeSource

/** Wraps the rest of the pipeline (auth, CSRF, …). Must call [next] or answer itself. */
fun interface Interceptor {
    fun intercept(call: Call, next: () -> HttpResponse): HttpResponse
}

/** Rewrites every final response, error responses included (security headers, ETag, …). */
fun interface ResponseTransformer {
    fun transform(call: Call, response: HttpResponse): HttpResponse
}

/** Sees every finished call (access log, metrics). Must not throw. */
fun interface CallObserver {
    fun observe(call: Call, response: HttpResponse, elapsedMillis: Long)
}

/** Answers requests no route matched (static files, SPA fallback); null to continue to 404. */
fun interface Fallback {
    fun handle(call: Call): HttpResponse?
}

interface Plugin {
    fun install(app: WebAppBuilder)
}

/**
 * Builds a [WebApp]. Pipeline per request:
 * observers ← transformers ← [errors → interceptors (install order) → route handler | fallback | 404/405].
 */
class WebAppBuilder internal constructor(val log: Logger) {
    internal val interceptors = ArrayList<Interceptor>()
    internal val transformers = ArrayList<ResponseTransformer>()
    internal val observers = ArrayList<CallObserver>()
    internal val fallbacks = ArrayList<Fallback>()
    internal val exceptionMappers = ArrayList<Pair<KClass<out Throwable>, (Call, Throwable) -> HttpResponse>>()
    internal val root = RouteNode()
    var errors: WebErrors = WebErrors()
    var defaultRouteOptions: RouteOptions = RouteOptions()
    /**
     * Whether GET routes also answer HEAD. On by default (RFC 9110); an app that must match a
     * server answering 405 to HEAD (the original's router, PLAN.md 1.5) turns it off.
     */
    var autoHead: Boolean = true

    fun install(plugin: Plugin) = plugin.install(this)
    fun intercept(i: Interceptor) { interceptors += i }
    fun transform(t: ResponseTransformer) { transformers += t }
    fun observe(o: CallObserver) { observers += o }
    fun fallback(f: Fallback) { fallbacks += f }

    fun routing(block: RouteBuilder.() -> Unit) = RouteBuilder("", root, defaultRouteOptions).block()

    /** Maps an exception type to a response; mappers are tried in registration order, first match wins. */
    inline fun <reified E : Throwable> exception(noinline map: (Call, E) -> HttpResponse) = exception(E::class, map)

    @Suppress("UNCHECKED_CAST")
    fun <E : Throwable> exception(type: KClass<E>, map: (Call, E) -> HttpResponse) {
        exceptionMappers += type to (map as (Call, Throwable) -> HttpResponse)
    }

    internal fun build(): WebApp = WebApp(this)
}

fun webApp(log: Logger, block: WebAppBuilder.() -> Unit): WebApp = WebAppBuilder(log).apply(block).build()

class WebApp internal constructor(b: WebAppBuilder) : HttpHandler {
    private val log = b.log
    private val router = Router(b.root, b.autoHead)
    private val interceptors = b.interceptors.toList()
    private val transformers = b.transformers.toList()
    private val observers = b.observers.toList()
    private val fallbacks = b.fallbacks.toList()
    private val mappers = b.exceptionMappers.toList()
    private val errors = b.errors

    override fun handle(request: HttpRequest): HttpResponse {
        val start = TimeSource.Monotonic.markNow()
        val call = Call(request)
        var response = try {
            runChain(call, 0)
        } catch (e: Throwable) {
            mapException(call, e)
        }
        for (t in transformers) {
            response = try { t.transform(call, response) } catch (e: Throwable) { mapException(call, e) }
        }
        val ms = start.elapsedNow().inWholeMilliseconds
        for (o in observers) try { o.observe(call, response, ms) } catch (_: Throwable) {}
        return response
    }

    private fun runChain(call: Call, i: Int): HttpResponse =
        if (i < interceptors.size) interceptors[i].intercept(call) { runChain(call, i + 1) } else dispatch(call)

    private fun dispatch(call: Call): HttpResponse =
        when (val m = router.match(call.method, call.path)) {
            is RouteMatch.Found -> {
                call.pathParams = m.params
                call.options = m.endpoint.options
                m.endpoint.handler(call)
            }
            is RouteMatch.MethodNotAllowed -> errors.methodNotAllowed(call, m.allowed)
            RouteMatch.NotFound -> fallbacks.firstNotNullOfOrNull { it.handle(call) } ?: errors.notFound(call)
        }

    private fun mapException(call: Call, e: Throwable): HttpResponse {
        try {
            mappers.firstOrNull { it.first.isInstance(e) }?.let { return it.second(call, e) }
            return when (e) {
                is ApiException -> e.toResponse()
                is BodyTooLargeException -> errors.payloadTooLarge(call, e.limit)
                is InvalidJsonException -> errors.invalidJson(call, e)
                // The client's doing (it went away mid-upload), not a fault here: no stack trace.
                is HttpIoException -> {
                    log.info("the request body ended early", "method" to call.method, "path" to call.path,
                        "request_id" to call.attributes[RequestId.KEY])
                    errors.incompleteBody(call)
                }
                else -> {
                    log.error("unhandled exception", "method" to call.method, "path" to call.path,
                        "request_id" to call.attributes[RequestId.KEY], "error" to e)
                    errors.internal(call, e)
                }
            }
        } catch (inner: Throwable) {
            log.error("exception while mapping an exception", "error" to inner, "original" to e)
            return HttpResponse.text(500, "Internal Server Error", close = true)
        }
    }
}
