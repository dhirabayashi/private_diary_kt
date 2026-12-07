package diary.web

import diary.framework.ui.ContextKey
import diary.framework.ui.HttpClient
import diary.framework.ui.HttpRequest
import diary.framework.ui.HttpResult
import diary.framework.ui.Task
import diary.framework.ui.Ui
import diary.framework.ui.attr
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.el
import diary.framework.ui.form
import diary.framework.ui.h1
import diary.framework.ui.inject
import diary.framework.ui.input
import diary.framework.ui.label
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.prop
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.text
import diary.lib.json.JsonParser
import diary.lib.json.JsonWriter
import diary.lib.json.decode
import diary.shared.ApiCodecs
import diary.shared.AuthStatus

/**
 * The login state of the app (PLAN.md S1). [status] is null until the server has said whether a
 * login is needed. [expired] is set when the API answers 401 after a login: the page stays as it is
 * (an entry being written is kept) and a login dialog covers it.
 */
class AuthState {
    val status = signal<AuthStatus?>(null)
    val expired = signal(false)
    /** The pages have been shown (a login happened, or none is needed); they are kept while [expired]. */
    val entered = signal(false)

    val token: String? get() = status.peek()?.csrfToken

    fun update(s: AuthStatus) {
        status.set(s)
        if (s.authenticated) { expired.set(false); entered.set(true) }
    }

    fun loggedOut() {
        status.set(AuthStatus(authRequired = true, authenticated = false, csrfToken = null))
        entered.set(false)
        expired.set(false)
    }
}

val AUTH = ContextKey<AuthState>("auth")
val AUTH_API = ContextKey<AuthApi>("authApi")

/**
 * The HTTP client of the app: adds the CSRF token to requests that change something, and turns a
 * 401 from the API into [AuthState.expired].
 */
class AuthHttp(private val inner: HttpClient, private val state: AuthState) : HttpClient {
    override fun send(request: HttpRequest): Task<HttpResult> {
        val token = state.token
        val changes = request.method != "GET" && request.method != "HEAD"
        val req = if (changes && token != null) {
            HttpRequest(request.method, request.url, request.body, request.headers + ("X-CSRF-Token" to token), request.form)
        } else {
            request
        }
        return inner.send(req).map { r ->
            if (r.status == 401 && !request.url.startsWith("/api/auth/") && state.entered.peek()) state.expired.set(true)
            r
        }
    }
}

/** `/api/auth`: the state, login and logout. */
class AuthApi(private val http: HttpClient) {
    private val status = ApiCodecs.data(ApiCodecs.AUTH_STATUS)

    fun session(): Task<AuthStatus> = http.send(HttpRequest("GET", "/api/auth/session")).map { r ->
        if (r.status != 200) throw ApiError("UNKNOWN", "サーバーに接続できませんでした（${r.status}）", r.status)
        status.decode(JsonParser.parse(r.body), diary.lib.json.JsonDecodeOptions.GO)
    }

    fun login(password: String): Task<AuthStatus> {
        val body = JsonWriter().beginObject().name("password").value(password).endObject().toString()
        return http.send(HttpRequest("POST", "/api/auth/login", body, listOf("Content-Type" to "application/json"))).map { r ->
            if (r.status != 200) throw apiError(r)
            status.decode(JsonParser.parse(r.body), diary.lib.json.JsonDecodeOptions.GO)
        }
    }

    fun logout(): Task<Unit> = http.send(HttpRequest("POST", "/api/auth/logout")).map { r ->
        if (r.status != 204 && r.status != 401) throw apiError(r)
    }
}

/** The login form: on a page of its own, or in the dialog over an expired session. */
private fun Ui.loginForm(api: AuthApi, state: AuthState) {
    val password = signal("")
    val error = signal<String?>(null)
    val busy = signal(false)
    form({
        if (busy.peek() || password.peek().isEmpty()) return@form
        busy.set(true)
        error.set(null)
        api.login(password.peek()).onDone { r ->
            busy.set(false)
            r.onSuccess { password.set(""); state.update(it) }
            r.onFailure { e -> error.set((e as? ApiError)?.message ?: "サーバーに接続できませんでした") }
        }
    }, cls("login-form")) {
        label(attr("for", "password"), cls("label")) { text("パスワード") }
        input(attr("id", "password"), attr("type", "password"), attr("autocomplete", "current-password"), attr("required", ""),
            cls("input"), prop("value") { password() }, on("input") { e -> password.set(e.targetValue ?: "") })
        show({ error() != null }) { p(cls("notice", "notice-error"), attr("role", "alert")) { text { error() ?: "" } } }
        el("button", attr("type", "submit"), cls("btn", "btn-primary"), prop("disabled") { busy() }) { text { if (busy()) "確認中..." else "ログイン" } }
    }
}

fun Ui.loginPage(api: AuthApi, state: AuthState) {
    div(cls("app")) {
        el("main", cls("main", "login")) {
            h1(cls("page-title")) { text("📓 私の日記") }
            loginForm(api, state)
        }
    }
}

/** Over the page when the session ran out: logging in again keeps what was on the screen. */
fun Ui.loginDialog(api: AuthApi, state: AuthState) {
    div(cls("overlay")) {
        div(cls("dialog"), attr("role", "dialog"), attr("aria-modal", "true"), attr("aria-labelledby", "login-title")) {
            el("h2", attr("id", "login-title"), cls("dialog-title")) { text("もう一度ログインしてください") }
            p(cls("dialog-text")) { text("一定時間操作がなかったため、ログインが切れました。書きかけの内容は残っています。") }
            loginForm(api, state)
        }
    }
}

fun auth(): AuthState = inject(AUTH)
