package diary.server.entries

import diary.framework.web.ApiException
import diary.lib.json.JsonNumber

/**
 * The API's error codes and messages in one place (PLAN.md 1.5). The texts are the original's,
 * character for character; the compatibility tests compare them with the Go version's responses.
 */
object Messages {
    const val FUTURE_DATE = "未来日には投稿できません"
    const val DUPLICATE_DATE = "その日付にはすでに日記が存在します"
    const val NOT_FOUND = "日記が見つかりません"
    const val INVALID_DATE = "日付の形式が正しくありません"
    const val VERSION_CONFLICT = "他の変更と競合しました。最新の内容を確認してください"

    /** Not the original's (it returned internal error strings); details go to the log only (PLAN.md 1.5). */
    const val INTERNAL_ERROR = "内部エラーが発生しました"

    /** New in this version (PLAN.md 2.6): the ZIP import checks for room first. */
    const val INSUFFICIENT_STORAGE = "ディスクの空き容量が足りません"

    /** New in this version: request bodies have a size limit (PLAN.md S0). */
    fun requestTooLarge(limitBytes: Long) = "リクエストが大きすぎます（上限${limitBytes / (1024 * 1024)}MB）"
}

object ApiErrors {
    fun futureDate() = ApiException(400, "FUTURE_DATE", Messages.FUTURE_DATE)
    fun duplicateDate() = ApiException(409, "DUPLICATE_DATE", Messages.DUPLICATE_DATE)
    fun notFound() = ApiException(404, "NOT_FOUND", Messages.NOT_FOUND)
    fun invalidDate() = ApiException(400, "INVALID_DATE", Messages.INVALID_DATE)
    fun invalidRequest(message: String) = ApiException(400, "INVALID_REQUEST", message)
    fun versionConflict(current: Long) =
        ApiException(409, "VERSION_CONFLICT", Messages.VERSION_CONFLICT, listOf("current_version" to JsonNumber(current.toString())))
}
