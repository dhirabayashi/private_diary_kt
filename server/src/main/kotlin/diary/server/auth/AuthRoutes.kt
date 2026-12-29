package diary.server.auth

import diary.framework.web.ApiException
import diary.framework.web.Call
import diary.framework.web.InvalidJsonException
import diary.framework.web.JsonReadMode
import diary.framework.web.Responses
import diary.framework.web.RouteBuilder
import diary.framework.web.RouteOptions
import diary.framework.web.clientAddress
import diary.framework.web.endSession
import diary.framework.web.receiveJson
import diary.framework.web.session
import diary.framework.web.startSession
import diary.framework.web.withHeaders
import diary.lib.http.HttpResponse
import diary.server.Audit
import diary.lib.security.SessionStore
import diary.lib.time.DateTime
import diary.shared.SessionInfo
import diary.shared.ApiCodecs
import diary.shared.AuthStatus

/**
 * Errors of S1 (PLAN.md 1.5 "新しく増えるエラー"): new in this version, so not compared with the
 * original, but in its format and its style (Japanese sentences).
 */
object AuthErrors {
    fun unauthorized() = ApiException(401, "UNAUTHORIZED", "ログインしてください")
    fun wrongPassword() = ApiException(401, "INVALID_PASSWORD", "パスワードが正しくありません")
    fun wrongCredentials() = ApiException(401, "INVALID_PASSWORD", "パスワードまたは確認コードが正しくありません")
    fun tooManyAttempts() = ApiException(429, "TOO_MANY_ATTEMPTS", "ログインの試行が多すぎます。しばらくしてから試してください")
    fun csrf() = ApiException(403, "CSRF_FAILED", "リクエストを確認できませんでした。ページを読み込み直してください")
    fun crossOrigin() = ApiException(403, "CROSS_ORIGIN", "別のサイトからのリクエストは受け付けません")
    fun badHost() = ApiException(400, "INVALID_HOST", "このホスト名では利用できません")
    fun httpsRequired() = ApiException(400, "HTTPS_REQUIRED", "HTTPS で接続してください")
    fun invalidRequest() = ApiException(400, "INVALID_REQUEST", "リクエストの形式が正しくありません")
    fun weakPassword(problem: String) = ApiException(400, "WEAK_PASSWORD", problem)
    fun noSuchSession() = ApiException(404, "NOT_FOUND", "そのセッションはありません")
    fun currentSession() = ApiException(400, "CURRENT_SESSION", "今使っているセッションはログアウトで終えてください")
}

private val STATUS = ApiCodecs.data(ApiCodecs.AUTH_STATUS)
private val SESSIONS = ApiCodecs.data(ApiCodecs.SESSIONS)

private fun rfc3339(i: kotlin.time.Instant) = DateTime.ofInstant(i, DateTime.JST).formatRfc3339()

private fun <T> Call.read(codec: diary.lib.json.JsonCodec<T>): T = try {
    receiveJson(codec, JsonReadMode.STRICT)
} catch (_: InvalidJsonException) {
    throw AuthErrors.invalidRequest()
}

/**
 * Checks the password again (ASVS 5.0 7.5.2, 6.2.3), counted against the same limits as logins; the
 * answer for a wrong one or too many is the login's. [accepted] runs while nobody else can change it.
 */
private fun Call.reauthenticate(auth: AuthService, audit: Audit, password: String, what: String, accepted: () -> Unit = {}): HttpResponse? {
    val chars = password.toCharArray()
    try {
        return when (val r = auth.verifyPassword(chars, clientAddress, accepted)) {
            AuthService.Result.Ok -> null
            AuthService.Result.Wrong -> {
                audit.warn(this, "auth.reauthentication_failed", "for" to what)
                throw AuthErrors.wrongPassword()
            }
            is AuthService.Result.TooMany -> {
                audit.warn(this, if (r.busy) "auth.login_busy" else "auth.login_locked", "retry_after_seconds" to r.retryAfter.inWholeSeconds)
                tooMany(r)
            }
        }
    } finally {
        chars.fill('\u0000')
    }
}

private fun tooMany(r: AuthService.Result.TooMany): HttpResponse {
    val seconds = maxOf(1, r.retryAfter.inWholeSeconds + if (r.retryAfter.inWholeMilliseconds % 1000 > 0) 1 else 0)
    return AuthErrors.tooManyAttempts().toResponse().withHeaders(true, "Retry-After" to seconds.toString())
}

private fun noStore(r: HttpResponse) = r.withHeaders(true, "Cache-Control" to "no-store")

private fun Call.status(auth: AuthService?): HttpResponse {
    val s = session
    val status = when {
        auth == null -> AuthStatus(authRequired = false, authenticated = true, csrfToken = null)
        s == null -> AuthStatus(authRequired = true, authenticated = false, csrfToken = null, totpRequired = auth.hasTotp())
        else -> AuthStatus(authRequired = true, authenticated = true, csrfToken = s.csrfToken, totpRequired = auth.hasTotp())
    }
    return noStore(Responses.json(200, STATUS, status))
}

/**
 * `/api/auth` (PLAN.md S1): the session's state, login and logout. Without [auth] (local mode with
 * DIARY_AUTH=off) only the state exists, and it says that no login is needed.
 */
fun RouteBuilder.authRoutes(auth: AuthService?, audit: Audit, sessions: SessionStore? = null) {
    route("/api/auth") {
        get("/session") { status(auth) }
        if (auth == null) return@route
        post("/login", options = RouteOptions(bodyLimit = 8 * 1024)) {
            val req = try {
                receiveJson(ApiCodecs.LOGIN, JsonReadMode.STRICT)
            } catch (_: InvalidJsonException) {
                throw AuthErrors.invalidRequest()
            }
            val password = req.password.toCharArray()
            when (val r = auth.login(password, clientAddress, req.code) { startSession() }) {
                AuthService.Result.Ok -> {
                    audit.info(this, "auth.login")
                    status(auth)
                }
                AuthService.Result.Wrong -> {
                    audit.warn(this, "auth.login_failed")
                    // With TOTP, one answer for both: it does not say which one was wrong (timing: AuthService.login).
                    throw if (auth.hasTotp()) AuthErrors.wrongCredentials() else AuthErrors.wrongPassword()
                }
                is AuthService.Result.TooMany -> {
                    audit.warn(this, if (r.busy) "auth.login_busy" else "auth.login_locked", "retry_after_seconds" to r.retryAfter.inWholeSeconds)
                    tooMany(r)
                }
            }.also { password.fill('\u0000') }
        }
        // The password change (ASVS 5.0 6.2.2, 6.2.3): the current password and a new one that passes the
        // policy. Every session ends, this one included; it goes on under a new ID (7.2.4, 7.4.3).
        post("/password", options = RouteOptions(bodyLimit = 8 * 1024)) {
            if (session == null) throw AuthErrors.unauthorized()
            val req = read(ApiCodecs.PASSWORD_CHANGE)
            val new = req.new.toCharArray()
            var ended = 0
            try {
                reauthenticate(auth, audit, req.current, "password change") {
                    PasswordPolicy.problem(new)?.let { throw AuthErrors.weakPassword(it) }
                    auth.setPassword(new)
                    ended = sessions?.removeAllExcept(session) ?: 0
                    startSession()
                }?.let { return@post it }
            } finally {
                new.fill('\u0000')
            }
            audit.info(this, "auth.password_changed", "other_sessions_ended" to ended)
            status(auth)
        }
        // The sessions of the one user (ASVS 5.0 7.5.2): to see them needs the session; to end one, the password again.
        get("/sessions") {
            val current = session ?: throw AuthErrors.unauthorized()
            val list = sessions?.list().orEmpty().map { s ->
                SessionInfo(s.handle, rfc3339(s.createdAt), rfc3339(s.lastSeen), s.client, s === current)
            }
            noStore(Responses.json(200, SESSIONS, list))
        }
        post("/sessions/end", options = RouteOptions(bodyLimit = 8 * 1024)) {
            val current = session ?: throw AuthErrors.unauthorized()
            val req = read(ApiCodecs.SESSION_END)
            reauthenticate(auth, audit, req.password, "ending sessions")?.let { return@post it }
            val store = sessions ?: throw AuthErrors.noSuchSession()
            val ended = when (val h = req.handle) {
                null -> store.removeAllExcept(current)
                current.handle -> throw AuthErrors.currentSession()
                else -> if (store.removeByHandle(h)) 1 else throw AuthErrors.noSuchSession()
            }
            audit.info(this, "auth.sessions_ended", "count" to ended, "all_others" to (req.handle == null))
            noStore(Responses.json(200, """{"data":{"ended":$ended}}"""))
        }
        post("/logout") {
            if (session != null) audit.info(this, "auth.logout")
            endSession()
            // The browser drops what it cached (images) while logged in (ASVS 5.0 14.3.1).
            noStore(Responses.noContent()).withHeaders(true, "Clear-Site-Data" to "\"cache\"")
        }
    }
}
