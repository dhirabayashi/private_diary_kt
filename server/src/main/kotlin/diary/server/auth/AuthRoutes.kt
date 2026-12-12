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
import diary.shared.ApiCodecs
import diary.shared.AuthStatus

/**
 * Errors of S1 (PLAN.md 1.5 "新しく増えるエラー"): new in this version, so not compared with the
 * original, but in its format and its style (Japanese sentences).
 */
object AuthErrors {
    fun unauthorized() = ApiException(401, "UNAUTHORIZED", "ログインしてください")
    fun wrongPassword() = ApiException(401, "INVALID_PASSWORD", "パスワードが正しくありません")
    fun tooManyAttempts() = ApiException(429, "TOO_MANY_ATTEMPTS", "ログインの試行が多すぎます。しばらくしてから試してください")
    fun csrf() = ApiException(403, "CSRF_FAILED", "リクエストを確認できませんでした。ページを読み込み直してください")
    fun crossOrigin() = ApiException(403, "CROSS_ORIGIN", "別のサイトからのリクエストは受け付けません")
    fun badHost() = ApiException(400, "INVALID_HOST", "このホスト名では利用できません")
    fun httpsRequired() = ApiException(400, "HTTPS_REQUIRED", "HTTPS で接続してください")
    fun invalidRequest() = ApiException(400, "INVALID_REQUEST", "リクエストの形式が正しくありません")
}

private val STATUS = ApiCodecs.data(ApiCodecs.AUTH_STATUS)

private fun noStore(r: HttpResponse) = r.withHeaders(true, "Cache-Control" to "no-store")

private fun Call.status(required: Boolean): HttpResponse {
    val s = session
    val status = when {
        !required -> AuthStatus(authRequired = false, authenticated = true, csrfToken = null)
        s == null -> AuthStatus(authRequired = true, authenticated = false, csrfToken = null)
        else -> AuthStatus(authRequired = true, authenticated = true, csrfToken = s.csrfToken)
    }
    return noStore(Responses.json(200, STATUS, status))
}

/**
 * `/api/auth` (PLAN.md S1): the session's state, login and logout. Without [auth] (local mode with
 * DIARY_AUTH=off) only the state exists, and it says that no login is needed.
 */
fun RouteBuilder.authRoutes(auth: AuthService?, audit: Audit) {
    route("/api/auth") {
        get("/session") { status(auth != null) }
        if (auth == null) return@route
        post("/login", options = RouteOptions(bodyLimit = 8 * 1024)) {
            val req = try {
                receiveJson(ApiCodecs.LOGIN, JsonReadMode.STRICT)
            } catch (_: InvalidJsonException) {
                throw AuthErrors.invalidRequest()
            }
            val password = req.password.toCharArray()
            when (val r = auth.login(password, clientAddress)) {
                AuthService.Result.Ok -> {
                    startSession()
                    audit.info(this, "auth.login")
                    status(true)
                }
                AuthService.Result.Wrong -> {
                    audit.warn(this, "auth.login_failed")
                    throw AuthErrors.wrongPassword()
                }
                is AuthService.Result.TooMany -> {
                    audit.warn(this, if (r.busy) "auth.login_busy" else "auth.login_locked", "retry_after_seconds" to r.retryAfter.inWholeSeconds)
                    val seconds = maxOf(1, r.retryAfter.inWholeSeconds + if (r.retryAfter.inWholeMilliseconds % 1000 > 0) 1 else 0)
                    AuthErrors.tooManyAttempts().toResponse().withHeaders(true, "Retry-After" to seconds.toString())
                }
            }.also { password.fill('\u0000') }
        }
        post("/logout") {
            if (session != null) audit.info(this, "auth.logout")
            endSession()
            noStore(Responses.noContent())
        }
    }
}
