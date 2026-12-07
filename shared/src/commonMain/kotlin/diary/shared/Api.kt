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
class AuthStatus(val authRequired: Boolean, val authenticated: Boolean, val csrfToken: String?)

/** `{"password": …}` for `POST /api/auth/login`. */
class LoginRequest(val password: String)

class EntryPage(val entries: List<EntryDto>, val page: Long, val pageSize: Long, val total: Long)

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

    /** `{"entries":[…],"page":…,"page_size":…,"total":…}`: Go writes this map with sorted keys. */
    val PAGE: JsonCodec<EntryPage> = JsonCodecs.obj {
        val entries = field("entries", JsonCodecs.list(ENTRY)) { it.entries }
        val page = field("page", JsonCodecs.LONG) { it.page }
        val pageSize = field("page_size", JsonCodecs.LONG) { it.pageSize }
        val total = field("total", JsonCodecs.LONG) { it.total }
        constructor { EntryPage(entries.required(), page.required(), pageSize.required(), total.required()) }
    }

    val AUTH_STATUS: JsonCodec<AuthStatus> = JsonCodecs.obj {
        val required = field("auth_required", JsonCodecs.BOOLEAN) { it.authRequired }
        val authenticated = field("authenticated", JsonCodecs.BOOLEAN) { it.authenticated }
        val token = field("csrf_token", JsonCodecs.nullable(JsonCodecs.STRING), omitWhen = { it == null }) { it.csrfToken }
        constructor { AuthStatus(required.required(), authenticated.required(), token.orDefault(null)) }
    }

    val LOGIN: JsonCodec<LoginRequest> = JsonCodecs.obj {
        val password = field("password", JsonCodecs.STRING) { it.password }
        constructor { LoginRequest(password.required()) }
    }

    /** `{"data": …}`, the envelope of every successful response. */
    fun <T> data(inner: JsonCodec<T>): JsonCodec<T> = JsonCodecs.obj {
        val d = field("data", inner) { it }
        constructor { d.required() }
    }
}
