package diary.web

import diary.framework.ui.Signal
import diary.framework.ui.Ui
import diary.framework.ui.appScope
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.each
import diary.framework.ui.el
import diary.framework.ui.form
import diary.framework.ui.h2
import diary.framework.ui.input
import diary.framework.ui.label
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.prop
import diary.framework.ui.scope
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.span
import diary.framework.ui.text
import diary.shared.SessionInfo

private fun Ui.passwordField(id: String, title: String, autocomplete: String, value: Signal<String>) {
    div(cls("field")) {
        label(attr("for", id), cls("label")) { text(title) }
        input(attr("id", id), attr("type", "password"), attr("autocomplete", autocomplete), attr("required", ""), cls("input"),
            prop("value") { value() }, on("input") { e -> value.set(e.targetValue ?: "") })
    }
}

private fun message(e: Throwable) = (e as? ApiError)?.message ?: "サーバーに接続できませんでした"

/**
 * The settings of the login (ASVS 5.0): the password change (6.2.2, 6.2.3), and the sessions, which
 * can be ended with the password entered again (7.5.2). Only shown where a login is needed.
 */
fun Ui.settingsPage(api: AuthApi) {
    val state = auth()
    val toast = toaster()
    val here = scope()
    val app = appScope()
    page("設定") {
        // Reached by its URL where no login is needed: there is nothing to set (the server has no such API).
        if (state.status.peek()?.authRequired != true) {
            div(cls("narrow", "stack")) { notice("ログインなしで動かしているので、設定はありません。") }
            return@page
        }
        div(cls("narrow", "stack")) {
            // --- password ---
            val current = signal("")
            val new = signal("")
            val again = signal("")
            val busy = signal(false)
            val error = signal<String?>(null)
            el("section", cls("panel", "stack")) {
                h2(cls("subtitle")) { text("パスワードの変更") }
                p(cls("help")) { text("12文字以上で、よく使われるパスワードやアプリの名前を含むものは使えません。変えると、ほかの端末のログインはすべて切れます。") }
                form({
                    if (busy.peek()) return@form
                    if (new.peek() != again.peek()) { error.set("新しいパスワードが一致しません"); return@form }
                    busy.set(true)
                    error.set(null)
                    // Followed to its end even after leaving: the answer has the new CSRF token.
                    app.launch {
                        val status = try {
                            api.changePassword(current.peek(), new.peek()).await()
                        } catch (e: Exception) {
                            error.set(message(e))
                            return@launch
                        } finally {
                            busy.set(false)
                        }
                        current.set(""); new.set(""); again.set("")
                        state.update(status)
                        toast.show("パスワードを変更しました")
                    }
                }, cls("stack", "password-form")) {
                    passwordField("current-password", "今のパスワード", "current-password", current)
                    passwordField("new-password", "新しいパスワード", "new-password", new)
                    passwordField("new-password-again", "新しいパスワード（確認）", "new-password", again)
                    show({ error() != null }) { p(cls("notice", "notice-error"), attr("role", "alert")) { text { error() ?: "" } } }
                    el("button", attr("type", "submit"), cls("btn", "btn-primary"), prop("disabled") { busy() }) { text { if (busy()) "変更中..." else "変更する" } }
                }
            }

            // --- sessions ---
            val sessions = signal<List<SessionInfo>?>(null)
            val loadError = signal(false)
            val password = signal("")
            val ending = signal(false)
            val endError = signal<String?>(null)
            fun load() = here.launch {
                try {
                    sessions.set(api.sessions().await())
                    loadError.set(false)
                } catch (_: Exception) {
                    loadError.set(true)
                }
            }
            fun end(handle: String?) {
                if (ending.peek()) return
                if (password.peek().isEmpty()) { endError.set("パスワードを入力してください"); return }
                ending.set(true)
                endError.set(null)
                app.launch {
                    val n = try {
                        api.endSessions(password.peek(), handle).await()
                    } catch (e: Exception) {
                        endError.set(message(e))
                        return@launch
                    } finally {
                        ending.set(false)
                    }
                    password.set("")
                    toast.show("${n}件のログインを終了しました")
                    load()
                }
            }
            load()
            el("section", cls("panel", "stack")) {
                h2(cls("subtitle")) { text("ログイン中の端末") }
                show({ loadError() }) { notice("読み込みに失敗しました。", error = true) }
                show({ sessions() == null && !loadError() }) { spinner() }
                show({ sessions() != null }) {
                    el("ul", cls("sessions")) {
                        each({ sessions().orEmpty() }, key = { it.handle }) { s ->
                            el("li", cls("session")) {
                                div(cls("session-info")) {
                                    span(cls("session-client")) { text { s().client.ifEmpty { "不明" } } }
                                    show({ s().current }) { span(cls("badge")) { text("この端末") } }
                                    p(cls("session-times")) { text { "ログイン: ${formatDateTime(s().createdAt)}　最後の操作: ${formatDateTime(s().lastSeen)}" } }
                                }
                                show({ !s().current }) {
                                    el("button", attr("type", "button"), cls("btn", "btn-secondary", "btn-sm", "end-session"), prop("disabled") { ending() },
                                        on("click") { end(s().handle) }) { text("終了する") }
                                }
                            }
                        }
                    }
                    passwordField("session-password", "パスワード（ログインを終了するときに確認します）", "current-password", password)
                    show({ endError() != null }) { p(cls("notice", "notice-error"), attr("role", "alert")) { text { endError() ?: "" } } }
                    el("button", attr("type", "button"), cls("btn", "btn-danger", "end-others"), prop("disabled") { ending() || (sessions()?.size ?: 0) < 2 },
                        on("click") { end(null) }) { text("ほかの端末をすべてログアウト") }
                }
            }
        }
    }
}
