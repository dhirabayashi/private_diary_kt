package diary.framework.web

import diary.lib.http.HttpResponse
import diary.lib.security.Secrets
import diary.lib.security.Session
import diary.lib.security.SessionStore

/** The session cookie: `__Host-` prefixed and Secure over HTTPS (PLAN.md S1); see [plain] for loopback HTTP. */
class SessionCookie(val name: String, val secure: Boolean) {
    init {
        require(!name.startsWith("__Host-") || secure) { "__Host- cookies must be Secure" }
    }

    companion object {
        fun https(name: String) = SessionCookie("__Host-$name", secure = true)

        /**
         * For plain HTTP on the loopback interface. Browsers disagree on Secure cookies for
         * `http://localhost` (Safari has refused them), so this one is neither Secure nor prefixed.
         */
        fun plain(name: String) = SessionCookie(name, secure = false)
    }
}

/**
 * Reads the session cookie of each request (PLAN.md 2.5 plugins); handlers use [Call.session],
 * [Call.startSession] and [Call.endSession]. The cookie is HttpOnly and SameSite=Strict, and lives as
 * long as the browser session (the server's timeouts decide the rest).
 */
class Sessions(val store: SessionStore, val cookie: SessionCookie) : Plugin {
    override fun install(app: WebAppBuilder) {
        app.intercept { call, next ->
            call.attributes[PLUGIN] = this
            Cookies.parse(call.headers.getAll("Cookie"))[cookie.name]?.let { id -> store.find(id)?.let { call.attributes[SESSION] = it } }
            val response = next()
            val set = call.attributes[SET_COOKIE] ?: return@intercept response
            response.withHeaders(true, "Set-Cookie" to set, "Cache-Control" to "no-store")
        }
    }

    internal fun start(call: Call): Session {
        call.attributes[SESSION]?.let { store.remove(it) }
        val (id, s) = store.create(call.clientAddress)
        call.attributes[SESSION] = s
        call.attributes[SET_COOKIE] = Cookies.format(cookie.name, id, secure = cookie.secure)
        return s
    }

    internal fun end(call: Call) {
        call.attributes[SESSION]?.let { store.remove(it) }
        call.attributes.remove(SESSION)
        call.attributes[SET_COOKIE] = Cookies.format(cookie.name, "", secure = cookie.secure, maxAgeSeconds = 0)
    }

    internal companion object {
        val PLUGIN = AttributeKey<Sessions>("sessions")
        val SESSION = AttributeKey<Session>("session")
        val SET_COOKIE = AttributeKey<String>("setCookie")
    }
}

/** The request's live session, if any. */
val Call.session: Session? get() = attributes[Sessions.SESSION]

private fun Call.sessions(): Sessions = attributes[Sessions.PLUGIN] ?: error("the Sessions plugin is not installed")

/** Starts a new session (replacing any current one, so an ID is never reused across logins). */
fun Call.startSession(): Session = sessions().start(this)

/** Ends the current session and deletes the cookie. */
fun Call.endSession() = sessions().end(this)

/**
 * Requires a session for the calls [protect] selects; others pass. [unauthorized] answers the rest
 * (an app's 401 in its own error format).
 */
class RequireSession(private val protect: (Call) -> Boolean, private val unauthorized: (Call) -> HttpResponse) : Plugin {
    override fun install(app: WebAppBuilder) {
        app.intercept { call, next -> if (call.session == null && protect(call)) unauthorized(call) else next() }
    }
}

/**
 * CSRF tokens (PLAN.md S1): a request that changes something (not GET, HEAD or OPTIONS) with a
 * session must carry the session's token in [header]. Requests without a session have nothing to
 * forge; [RequireSession] turns them away where a session is needed.
 */
class CsrfToken(
    private val rejected: (Call) -> HttpResponse,
    private val header: String = "X-CSRF-Token",
    private val exempt: (Call) -> Boolean = { false },
) : Plugin {
    override fun install(app: WebAppBuilder) {
        app.intercept { call, next ->
            val s = call.session
            if (s == null || isSafe(call.method) || exempt(call)) return@intercept next()
            val sent = call.headers[header]
            if (sent != null && Secrets.equal(sent, s.csrfToken)) next() else rejected(call)
        }
    }
}

internal fun isSafe(method: String) = method == "GET" || method == "HEAD" || method == "OPTIONS"
