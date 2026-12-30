package diary.web

import diary.framework.ui.CancelledException
import diary.framework.ui.QueryClient
import diary.framework.ui.ReadSignal
import diary.framework.ui.Task
import diary.framework.ui.await
import diary.framework.ui.interval
import diary.framework.ui.scope
import diary.framework.ui.signal

/**
 * Saving an entry being written (PLAN.md 4, M3: the original's AUTOSAVE_CONFLICT_DESIGN, both
 * problems). Create this inside the form component; it stops with it.
 *
 * - **One channel**: automatic saves (every [intervalMs]) and the submit button both call [save].
 *   At most one request is in flight; requests made meanwhile join one next round that saves the
 *   latest text. Each caller learns the result of the round its save ran in, and only that one.
 * - **Optimistic locking**: every update sends the version of the last successful save. A 409 stops
 *   the automatic saves and shows the conflict ([Status.CONFLICT]) until [reloadFromServer] or
 *   [forceSave] resolves it.
 * - **Leaving**: the request in flight is cancelled; the rounds waiting for it are dropped.
 * - [autoCreated] tells the new-entry page that the entry on the server is its own (problem A).
 */
class AutoSave(
    private val api: EntriesApi,
    private val queries: QueryClient,
    private val date: () -> String,
    private val body: () -> String,
    existingDate: String? = null,
    initialBody: String? = null,
    initialVersion: Long? = null,
    intervalMs: Int = 30_000,
) {
    enum class Status { IDLE, SAVING, SAVED, ERROR, CONFLICT }

    private val state = signal(Status.IDLE)
    private val created = signal(false)
    private val creatingNow = signal(false)
    private val savedBody = signal(initialBody)

    val status: ReadSignal<Status> get() = state
    val autoCreated: ReadSignal<Boolean> get() = created

    /** True while the request that creates the entry is in flight: its date is already decided. */
    val creating: ReadSignal<Boolean> get() = creatingNow

    /** The date of the entry on the server (null until the first save of a new entry). */
    var createdDate: String? = existingDate
        private set
    var version: Long? = initialVersion
        private set
    private var conflictVersion: Long? = null

    private val scope = scope()
    private var saving = false
    /** The round that has not started yet; everyone who asks for a save meanwhile shares it. */
    private var next: Task<Unit>? = null

    init {
        interval(intervalMs) {
            if (state.peek() != Status.CONFLICT) save()
        }
    }

    /** True while the text differs from what the server has (for the leave warning). */
    fun hasUnsavedChanges(): Boolean {
        val b = body()
        return b.isNotBlank() && b != savedBody()
    }

    /** The only way to save. Returns the result of the round this request runs in. */
    fun save(): Task<Unit> {
        val round = next ?: Task<Unit>().also { next = it }
        if (!saving) scope.launch { runRounds() }
        return round
    }

    private suspend fun runRounds() {
        saving = true
        try {
            // Completing a round may close the page: what waits then is given up, not sent.
            while (scope.active) {
                val round = next ?: break
                next = null
                val result = saveOnce()
                // In a conflict the same old version would only be refused again: those waiting fail too.
                val waiting = if (state.peek() == Status.CONFLICT) next.also { next = null } else null
                round.complete(result)
                waiting?.complete(result)
            }
        } finally {
            saving = false
        }
    }

    private suspend fun saveOnce(): Result<Unit> {
        val currentDate = date()
        val currentBody = body()
        val target = createdDate
        if (currentBody.isBlank() || (target != null && savedBody.peek() == currentBody)) return Result.success(Unit)
        state.set(Status.SAVING)
        creatingNow.set(target == null)
        val entry = try {
            (if (target == null) api.create(currentDate, currentBody) else api.update(target, currentBody, version!!)).await()
        } catch (e: CancelledException) {
            throw e
        } catch (e: Throwable) {
            // Also what is not an Exception (a JS error): the round must end for those waiting for it.
            if (e is ApiError && e.code == "VERSION_CONFLICT") {
                conflictVersion = e.currentVersion
                state.set(Status.CONFLICT)
            } else {
                state.set(Status.ERROR)
            }
            return Result.failure(e)
        } finally {
            creatingNow.set(false)
        }
        version = entry.version
        if (target == null) {
            createdDate = entry.date
            created.set(true)
        }
        // The lists change; the entry itself is put into the cache as saved (no refetch, see QueryClient).
        queries.invalidate(listOf("entries"))
        queries.set(listOf("entry", entry.date), entry)
        savedBody.set(currentBody)
        state.set(Status.SAVED)
        return Result.success(Unit)
    }

    /** "Load the latest": takes the server's text and version; the caller puts the text in the form. */
    suspend fun reloadFromServer(): String {
        val entry = api.get(createdDate ?: date()).await()
        version = entry.version
        savedBody.set(entry.body)
        queries.invalidate(listOf("entries"))
        queries.set(listOf("entry", entry.date), entry)
        conflictVersion = null
        state.set(Status.IDLE)
        return entry.body
    }

    /**
     * "Save mine anyway": adopts the server's version and saves the current text over it. An empty
     * text cannot be saved, so then the conflict stays.
     */
    fun forceSave(): Task<Unit> {
        val v = conflictVersion ?: return Task.failed(IllegalStateException("競合状態ではありません"))
        if (body().isBlank()) return Task.failed(IllegalStateException("本文が空です"))
        version = v
        conflictVersion = null
        // The server has another text now, so ours must be sent even if it equals the last one saved
        // here; and again by the next autosave, should this request fail.
        savedBody.set(null)
        return save()
    }
}
