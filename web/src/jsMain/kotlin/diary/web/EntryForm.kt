package diary.web

import diary.framework.ui.Field
import diary.framework.ui.FormState
import diary.framework.ui.Ui
import diary.framework.ui.attr
import diary.framework.ui.await
import diary.framework.ui.bind
import diary.framework.ui.button
import diary.framework.ui.classIf
import diary.framework.ui.cls
import diary.framework.ui.div
import diary.framework.ui.el
import diary.framework.ui.form
import diary.framework.ui.input
import diary.framework.ui.label
import diary.framework.ui.on
import diary.framework.ui.p
import diary.framework.ui.platform
import diary.framework.ui.prop
import diary.framework.ui.queryClient
import diary.framework.ui.router
import diary.framework.ui.scope
import diary.framework.ui.show
import diary.framework.ui.signal
import diary.framework.ui.span
import diary.framework.ui.text
import diary.framework.ui.textarea

const val LEAVE_WARNING = "保存されていない変更があります。このページを離れますか？"

/** The original's validation (zod schema in EntryForm.tsx), with its messages. */
object EntryRules {
    fun date(value: String, today: String): String? = when {
        !isDateShape(value) -> "日付の形式が正しくありません"
        value > today -> "未来の日付は選択できません"
        else -> null
    }

    fun body(value: String): String? = if (value.isBlank()) "本文を入力してください" else null

    private fun isDateShape(s: String) =
        s.length == 10 && s[4] == '-' && s[7] == '-' && (s.substring(0, 4) + s.substring(5, 7) + s.substring(8)).all { it in '0'..'9' }
}

/** What the page tells the form. */
class EntryFormOptions(
    val submitLabel: String,
    val initialDate: String? = null,
    val initialBody: String? = null,
    val dateReadOnly: Boolean = false,
    /** Editing an existing entry: its date and version. */
    val existingDate: String? = null,
    val initialVersion: Long? = null,
    /** The new-entry page watches the chosen date. */
    val onDateChange: (String) -> Unit = {},
    /** After a successful submit; [date] is the entry's date. */
    val onSaved: (date: String) -> Unit,
    /** The message shown when a submit fails for a reason other than an API error. */
    val failureMessage: String,
)

/**
 * The entry form: date, body, the submit button and the autosave state (PLAN.md 4, M3). Returns
 * the [AutoSave] so the new-entry page can ask whether the entry on the server is its own.
 */
fun Ui.entryForm(api: EntriesApi, o: EntryFormOptions): AutoSave {
    val clock = platform().clock
    val today = { todayJst(clock()) }
    val date = Field(o.initialDate ?: today()) { EntryRules.date(it, today()) }
    val body = Field(o.initialBody ?: "") { EntryRules.body(it) }
    val form = FormState(date, body)
    val auto = AutoSave(
        api, queryClient(),
        date = { date.value.peek() }, body = { body.value.peek() },
        existingDate = o.existingDate, initialBody = o.initialBody, initialVersion = o.initialVersion,
    )
    val toast = toaster()
    val dialogs = platform().dialogs
    val scope = scope()

    // PLAN.md 2.5 (router): unsaved text is not lost by leaving the page or closing the tab unasked.
    router().guardLeave { if (auto.hasUnsavedChanges() || auto.status.peek() == AutoSave.Status.SAVING) LEAVE_WARNING else null }

    fun submit() = form.submit {
        try {
            auto.save().await()
        } catch (e: Exception) {
            toast.show((e as? ApiError)?.message ?: o.failureMessage, error = true)
            return@submit
        }
        o.onSaved(auto.createdDate ?: date.value.peek())
    }

    // While the server's text is on its way, saving over it would leave the form with the other text.
    val reloading = signal(false)
    fun reload() = scope.launch {
        reloading.set(true)
        val latest = try {
            auto.reloadFromServer()
        } catch (_: Exception) {
            toast.show("最新の内容を読み込めませんでした", error = true)
            return@launch
        } finally {
            reloading.set(false)
        }
        body.set(latest)
    }

    fun force() {
        if (!body.check()) return
        if (!dialogs.confirm("サーバー上の他の変更を上書きして保存します。よろしいですか？")) return
        // A second conflict shows the banner again; other failures show in the status line.
        auto.forceSave()
    }

    form({ submit() }, cls("entry-form")) {
        div(cls("field")) {
            label(attr("for", "date"), cls("label")) { text("日付"); span(cls("required")) { text("*") } }
            val readOnly = { o.dateReadOnly || auto.creating() || auto.autoCreated() }
            var accepted = date.value.peek()
            input(
                attr("id", "date"), attr("type", "date"), attr("max") { today() }, cls("input"), classIf("readonly") { readOnly() },
                prop("readOnly") { readOnly() },
                bind(date),
                on("input") { e ->
                    // A calendar opened before the input became read-only can still pick a date (Chrome): put it back.
                    if (readOnly()) {
                        date.set(accepted)
                    } else {
                        accepted = e.targetValue ?: ""
                        o.onDateChange(accepted)
                    }
                },
            )
            p(cls("field-error")) { text { date.error() ?: "" } }
        }
        div(cls("field")) {
            label(attr("for", "body"), cls("label")) { text("本文"); span(cls("required")) { text("*") } }
            textarea(attr("id", "body"), attr("rows", "14"), attr("placeholder", "今日の出来事を書いてみましょう..."), cls("input", "textarea"), bind(body))
            p(cls("field-error")) { text { body.error() ?: "" } }
        }
        show({ auto.status() == AutoSave.Status.CONFLICT }) {
            div(cls("conflict"), attr("role", "alert")) {
                p { text("他のタブ/端末での変更を検知しました。このまま保存すると上書きされる可能性があります。") }
                div(cls("conflict-actions")) {
                    button(cls("btn", "btn-secondary", "btn-sm", "reload"), prop("disabled") { reloading() }, on("click") { reload() }) { text("最新の内容を読み込み直す") }
                    button(cls("btn", "btn-ghost", "btn-sm", "force"), prop("disabled") { reloading() }, on("click") { force() }) { text("このまま自分の内容で保存する") }
                }
            }
        }
        div(cls("form-actions")) {
            el(
                "button", attr("type", "submit"), cls("btn", "btn-primary", "btn-lg", "submit"),
                prop("disabled") { auto.status() == AutoSave.Status.CONFLICT || form.submitting() },
            ) { text { if (form.submitting()) "送信中..." else o.submitLabel } }
            span(cls("autosave"), classIf("autosave-error") { auto.status() == AutoSave.Status.ERROR }) {
                text {
                    when (auto.status()) {
                        AutoSave.Status.SAVING -> "自動保存中..."
                        AutoSave.Status.SAVED -> "自動保存しました"
                        AutoSave.Status.ERROR -> "自動保存に失敗しました"
                        else -> ""
                    }
                }
            }
        }
    }
    return auto
}

