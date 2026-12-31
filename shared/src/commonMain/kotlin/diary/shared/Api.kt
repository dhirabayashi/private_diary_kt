package diary.shared

import diary.lib.json.JsonCodec
import diary.lib.json.JsonCodecs

/** An image of an entry, as the API returns it (PLAN.md 1.5: the original's field names). */
class ImageDto(
    val id: Long,
    val entryId: Long,
    val filename: String,
    val originalName: String,
    val order: Long,
    val createdAt: String,
)

/**
 * An entry as the API returns it. [preview] is only filled in lists; empty [preview] and [images]
 * are left out of the JSON (Go's `omitempty`). Timestamps are RFC 3339 strings.
 */
class EntryDto(
    val id: Long,
    val date: String,
    val body: String,
    val version: Long,
    val preview: String,
    val images: List<ImageDto>,
    val createdAt: String,
    val updatedAt: String,
)

/**
 * Whether the user must log in and is (`GET /api/auth/session`, new in this version, PLAN.md S1).
 * [csrfToken] goes with every request that changes something, in `X-CSRF-Token`.
 */
class AuthStatus(val authRequired: Boolean, val authenticated: Boolean, val csrfToken: String?, val totpRequired: Boolean = false)

/** `{"password": …, "code": …}` for `POST /api/auth/login`; the TOTP [code] when one is set (ASVS 5.0 6.3.3). */
class LoginRequest(val password: String, val code: String? = null)

/** `POST /api/auth/password`: the password now and the new one (ASVS 5.0 6.2.3). */
class PasswordChangeRequest(val current: String, val new: String)

/** `POST /api/auth/sessions/end`: the password again, and the session to end (null: all the others). */
class SessionEndRequest(val password: String, val handle: String?)

/** One logged-in session in `GET /api/auth/sessions` (ASVS 5.0 7.5.2). Times are RFC 3339. */
class SessionInfo(val handle: String, val createdAt: String, val lastSeen: String, val client: String, val current: Boolean)

class EntryPage(val entries: List<EntryDto>, val page: Long, val pageSize: Long, val total: Long)

/** One month with entries: `yyyy-MM`, how many there are, and the code points of their texts. */
data class MonthStats(val month: String, val entries: Long, val characters: Long)

/** Runs of consecutive days with an entry; the dates of the longest are null when there is no entry. */
data class Streaks(val current: Long, val longest: Long, val longestFrom: String?, val longestTo: String?)

/** `GET /api/stats` (new in this version, PLAN.md 2.8). [months] ascending, [weekdays] from Monday.
 * Compared by value, so an unchanged answer does not rebuild the page. */
data class StatsDto(
    val total: Long,
    val characters: Long,
    val firstDate: String?,
    val streaks: Streaks,
    val months: List<MonthStats>,
    val weekdays: List<Long>,
)

object ApiCodecs {
    val IMAGE: JsonCodec<ImageDto> = JsonCodecs.obj {
        val id = field("id", JsonCodecs.LONG) { it.id }
        val entryId = field("entry_id", JsonCodecs.LONG) { it.entryId }
        val filename = field("filename", JsonCodecs.STRING) { it.filename }
        val originalName = field("original_name", JsonCodecs.STRING) { it.originalName }
        val order = field("order", JsonCodecs.LONG) { it.order }
        val createdAt = field("created_at", JsonCodecs.STRING) { it.createdAt }
        constructor { ImageDto(id.required(), entryId.required(), filename.required(), originalName.required(), order.required(), createdAt.required()) }
    }

    val ENTRY: JsonCodec<EntryDto> = JsonCodecs.obj {
        val id = field("id", JsonCodecs.LONG) { it.id }
        val date = field("entry_date", JsonCodecs.STRING) { it.date }
        val body = field("body", JsonCodecs.STRING) { it.body }
        val version = field("version", JsonCodecs.LONG) { it.version }
        val preview = field("preview", JsonCodecs.STRING, omitWhen = { it.isEmpty() }) { it.preview }
        val images = field("images", JsonCodecs.list(IMAGE), omitWhen = { it.isEmpty() }) { it.images }
        val createdAt = field("created_at", JsonCodecs.STRING) { it.createdAt }
        val updatedAt = field("updated_at", JsonCodecs.STRING) { it.updatedAt }
        constructor {
            EntryDto(id.required(), date.required(), body.required(), version.required(), preview.orDefault(""), images.orDefault(emptyList()), createdAt.required(), updatedAt.required())
        }
    }

    val ENTRIES: JsonCodec<List<EntryDto>> = JsonCodecs.list(ENTRY)

    /** `{"entries":[…],"page":…,"page_size":…,"total":…}`: Go writes this map with sorted keys. */
    val PAGE: JsonCodec<EntryPage> = JsonCodecs.obj {
        val entries = field("entries", ENTRIES) { it.entries }
        val page = field("page", JsonCodecs.LONG) { it.page }
        val pageSize = field("page_size", JsonCodecs.LONG) { it.pageSize }
        val total = field("total", JsonCodecs.LONG) { it.total }
        constructor { EntryPage(entries.required(), page.required(), pageSize.required(), total.required()) }
    }

    val AUTH_STATUS: JsonCodec<AuthStatus> = JsonCodecs.obj {
        val required = field("auth_required", JsonCodecs.BOOLEAN) { it.authRequired }
        val authenticated = field("authenticated", JsonCodecs.BOOLEAN) { it.authenticated }
        val token = field("csrf_token", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.csrfToken }
        val totp = field("totp_required", JsonCodecs.BOOLEAN, omitWhen = { !it }) { it.totpRequired }
        constructor { AuthStatus(required.required(), authenticated.required(), token.orDefault(null), totp.orDefault(false)) }
    }

    val LOGIN: JsonCodec<LoginRequest> = JsonCodecs.obj {
        val password = field("password", JsonCodecs.STRING) { it.password }
        val code = field("code", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.code }
        constructor { LoginRequest(password.required(), code.orDefault(null)) }
    }

    val PASSWORD_CHANGE: JsonCodec<PasswordChangeRequest> = JsonCodecs.obj {
        val current = field("current", JsonCodecs.STRING) { it.current }
        val new = field("new", JsonCodecs.STRING) { it.new }
        constructor { PasswordChangeRequest(current.required(), new.required()) }
    }

    val SESSION_END: JsonCodec<SessionEndRequest> = JsonCodecs.obj {
        val password = field("password", JsonCodecs.STRING) { it.password }
        val handle = field("handle", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.handle }
        constructor { SessionEndRequest(password.required(), handle.orDefault(null)) }
    }

    val SESSION_INFO: JsonCodec<SessionInfo> = JsonCodecs.obj {
        val handle = field("handle", JsonCodecs.STRING) { it.handle }
        val createdAt = field("created_at", JsonCodecs.STRING) { it.createdAt }
        val lastSeen = field("last_seen", JsonCodecs.STRING) { it.lastSeen }
        val client = field("client", JsonCodecs.STRING) { it.client }
        val current = field("current", JsonCodecs.BOOLEAN) { it.current }
        constructor { SessionInfo(handle.required(), createdAt.required(), lastSeen.required(), client.required(), current.required()) }
    }

    val SESSIONS: JsonCodec<List<SessionInfo>> = JsonCodecs.list(SESSION_INFO)

    private val MONTH_STATS: JsonCodec<MonthStats> = JsonCodecs.obj {
        val month = field("month", JsonCodecs.STRING) { it.month }
        val entries = field("entries", JsonCodecs.LONG) { it.entries }
        val characters = field("characters", JsonCodecs.LONG) { it.characters }
        constructor { MonthStats(month.required(), entries.required(), characters.required()) }
    }

    private val STREAKS: JsonCodec<Streaks> = JsonCodecs.obj {
        val current = field("current", JsonCodecs.LONG) { it.current }
        val longest = field("longest", JsonCodecs.LONG) { it.longest }
        val from = field("longest_from", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.longestFrom }
        val to = field("longest_to", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.longestTo }
        constructor { Streaks(current.required(), longest.required(), from.orDefault(null), to.orDefault(null)) }
    }

    val STATS: JsonCodec<StatsDto> = JsonCodecs.obj {
        val total = field("total", JsonCodecs.LONG) { it.total }
        val characters = field("characters", JsonCodecs.LONG) { it.characters }
        val first = field("first_date", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.firstDate }
        val streaks = field("streaks", STREAKS) { it.streaks }
        val months = field("months", JsonCodecs.list(MONTH_STATS)) { it.months }
        val weekdays = field("weekdays", JsonCodecs.list(JsonCodecs.LONG)) { it.weekdays }
        constructor { StatsDto(total.required(), characters.required(), first.orDefault(null), streaks.required(), months.required(), weekdays.required()) }
    }

    /** `{"data": …}`, the envelope of every successful response. */
    fun <T> data(inner: JsonCodec<T>): JsonCodec<T> = JsonCodecs.obj {
        val d = field("data", inner) { it }
        constructor { d.required() }
    }
}
