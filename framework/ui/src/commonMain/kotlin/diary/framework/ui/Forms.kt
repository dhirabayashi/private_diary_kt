package diary.framework.ui

/*
 * Forms (PLAN.md 2.5): fields bound to inputs both ways, validation by plain functions (so the rules
 * in `shared` are used as they are), and the submitting state.
 */

/** One form value with its validation. [validate] returns a message, or null when the value is fine. */
class Field<T>(initial: T, private val validate: (T) -> String? = { null }) {
    val value = signal(initial)
    private val shown = signal<String?>(null)

    /** The message shown under the field: set by [check], cleared when the value changes. */
    val error: ReadSignal<String?> get() = shown

    fun set(v: T) {
        batch {
            value.set(v)
            shown.set(null)
        }
    }

    /** Validates the current value and shows the result; true when valid. */
    fun check(): Boolean {
        val m = validate(value.peek())
        shown.set(m)
        return m == null
    }
}

/** Binds a text input or textarea to [field]: the field follows typing, the input follows the field. */
fun bind(field: Field<String>): Mod = Mod { ui, n ->
    prop("value") { field.value() }.apply(ui, n)
    on("input") { e -> field.set(e.targetValue ?: "") }.apply(ui, n)
}

/** A form's fields and its submit handling. Create it inside the form's component: a submit ends with it. */
class FormState(private vararg val fields: Field<*>) {
    private val scope = scope()
    private val running = signal(false)
    val submitting: ReadSignal<Boolean> get() = running

    /**
     * Validates every field (all messages show at once) and, if all are valid and no submit is
     * running, runs [action] while [submitting] is true.
     */
    fun submit(action: suspend () -> Unit) {
        if (running.peek()) return
        val ok = fields.map { it.check() }.all { it }
        if (!ok) return
        scope.launch {
            try {
                running.set(true)
                action()
            } finally {
                running.set(false)
            }
        }
    }
}

/** A `<form>` whose submit (button or Enter) calls [onSubmit] instead of reloading the page. */
fun Ui.form(onSubmit: () -> Unit, vararg mods: Mod, body: Ui.() -> Unit) =
    el("form", on("submit") { e -> e.preventDefault(); onSubmit() }, attr("novalidate", ""), *mods, body = body)
