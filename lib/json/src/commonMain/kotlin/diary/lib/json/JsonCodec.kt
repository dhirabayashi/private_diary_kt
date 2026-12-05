package diary.lib.json

/** Path to a value inside a document, e.g. `entries[2].body`. */
class JsonPath private constructor(private val parts: List<Any>) {
    fun key(k: String) = JsonPath(parts + k)
    fun index(i: Int) = JsonPath(parts + i)

    /** The innermost object key, if any (Go names the struct field in its errors). */
    val lastKey: String? get() = parts.lastOrNull { it is String } as String?

    override fun toString(): String = buildString {
        for (p in parts) if (p is Int) append('[').append(p).append(']') else { if (isNotEmpty()) append('.'); append(p) }
    }

    companion object {
        val ROOT = JsonPath(emptyList())
    }
}

/** What a codec expected; [JsonDecodeException] reports it so callers can phrase their own messages. */
enum class JsonExpected { STRING, INT64, INT32, BOOLEAN, ARRAY, OBJECT }

class JsonDecodeException(
    val path: JsonPath,
    val expected: JsonExpected?,
    /** The value found; null when a required member is missing. */
    val actual: JsonValue?,
    message: String,
) : Exception(message)

/** Encodes and decodes one Kotlin type without reflection (PLAN.md 2.5). */
interface JsonCodec<T> {
    fun write(w: JsonWriter, value: T)
    fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): T
}

/**
 * Decoding policy.
 * - [STRICT]: exact key match, `null` only where a codec allows it, unknown keys rejected.
 * - [GO]: Go's `encoding/json` rules (PLAN.md 1.5): keys matched case-insensitively when no exact match,
 *   `null` for a non-nullable member is ignored, unknown keys ignored. Missing members fall back to the
 *   field's default (Go's zero value).
 */
data class JsonDecodeOptions(
    val caseInsensitiveKeys: Boolean,
    val nullAsAbsent: Boolean,
    val rejectUnknownKeys: Boolean,
) {
    companion object {
        val STRICT = JsonDecodeOptions(caseInsensitiveKeys = false, nullAsAbsent = false, rejectUnknownKeys = true)
        val GO = JsonDecodeOptions(caseInsensitiveKeys = true, nullAsAbsent = true, rejectUnknownKeys = false)
    }
}

fun <T> JsonCodec<T>.encodeToString(value: T): String = JsonWriter().also { write(it, value) }.toString()

fun <T> JsonCodec<T>.decode(v: JsonValue, options: JsonDecodeOptions = JsonDecodeOptions.STRICT): T = read(v, JsonPath.ROOT, options)

object JsonCodecs {
    private fun mismatch(path: JsonPath, expected: JsonExpected, v: JsonValue): Nothing =
        throw JsonDecodeException(path, expected, v, "expected ${expected.name.lowercase()} at '$path', found ${v.kind.name.lowercase()}")

    val STRING: JsonCodec<String> = object : JsonCodec<String> {
        override fun write(w: JsonWriter, value: String) { w.value(value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): String =
            (v as? JsonString)?.value ?: mismatch(path, JsonExpected.STRING, v)
    }

    val LONG: JsonCodec<Long> = object : JsonCodec<Long> {
        override fun write(w: JsonWriter, value: Long) { w.value(value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): Long =
            (v as? JsonNumber)?.toLongOrNull() ?: mismatch(path, JsonExpected.INT64, v)
    }

    val INT: JsonCodec<Int> = object : JsonCodec<Int> {
        override fun write(w: JsonWriter, value: Int) { w.value(value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): Int {
            val l = (v as? JsonNumber)?.toLongOrNull()
            return if (l != null && l >= Int.MIN_VALUE && l <= Int.MAX_VALUE) l.toInt() else mismatch(path, JsonExpected.INT32, v)
        }
    }

    val BOOLEAN: JsonCodec<Boolean> = object : JsonCodec<Boolean> {
        override fun write(w: JsonWriter, value: Boolean) { w.value(value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): Boolean =
            (v as? JsonBoolean)?.value ?: mismatch(path, JsonExpected.BOOLEAN, v)
    }

    /** Raw access, for values the caller inspects itself. */
    val VALUE: JsonCodec<JsonValue> = object : JsonCodec<JsonValue> {
        override fun write(w: JsonWriter, value: JsonValue) { w.value(value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): JsonValue = v
    }

    fun <T : Any> nullable(inner: JsonCodec<T>): JsonCodec<T?> = object : JsonCodec<T?> {
        override fun write(w: JsonWriter, value: T?) { if (value == null) w.nullValue() else inner.write(w, value) }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): T? =
            if (v == JsonNull) null else inner.read(v, path, options)
    }

    fun <T> list(inner: JsonCodec<T>): JsonCodec<List<T>> = object : JsonCodec<List<T>> {
        override fun write(w: JsonWriter, value: List<T>) {
            w.beginArray(); value.forEach { inner.write(w, it) }; w.endArray()
        }
        override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): List<T> {
            val a = v as? JsonArray ?: mismatch(path, JsonExpected.ARRAY, v)
            return a.items.mapIndexed { i, x -> inner.read(x, path.index(i), options) }
        }
    }

    /** Builds a codec for a class from a field list; see [ObjectCodecBuilder]. */
    fun <T> obj(build: ObjectCodecBuilder<T>.() -> Unit): JsonCodec<T> = ObjectCodecBuilder<T>().apply(build).build()

    internal fun objectMismatch(path: JsonPath, v: JsonValue): Nothing = mismatch(path, JsonExpected.OBJECT, v)
}

/**
 * Declares an object's fields in order (they are written in this order) and how to construct the value.
 *
 * ```
 * val codec = JsonCodecs.obj<Entry> {
 *     val date = field("date", JsonCodecs.STRING) { it.date }
 *     val body = field("body", JsonCodecs.STRING) { it.body }
 *     constructor { Entry(date.required(), body.orDefault("")) }
 * }
 * ```
 */
class ObjectCodecBuilder<T> internal constructor() {
    private val fields = ArrayList<Field<T, *>>()
    private var construct: (ObjectReader.() -> T)? = null

    class Field<T, F> internal constructor(
        val name: String,
        val codec: JsonCodec<F>,
        val get: (T) -> F,
        val omitWhen: ((F) -> Boolean)?,
    ) {
        internal fun writeTo(w: JsonWriter, obj: T) {
            val v = get(obj)
            if (omitWhen?.invoke(v) == true) return
            w.name(name)
            codec.write(w, v)
        }
    }

    /** [omitWhen] skips the member on output (Go's `omitempty`). */
    fun <F> field(name: String, codec: JsonCodec<F>, omitWhen: ((F) -> Boolean)? = null, get: (T) -> F): Field<T, F> =
        Field(name, codec, get, omitWhen).also { fields += it }

    fun constructor(block: ObjectReader.() -> T) { construct = block }

    internal fun build(): JsonCodec<T> {
        val fs = fields.toList()
        val make = construct ?: error("constructor { } is missing")
        return object : JsonCodec<T> {
            override fun write(w: JsonWriter, value: T) {
                w.beginObject(); fs.forEach { it.writeTo(w, value) }; w.endObject()
            }

            override fun read(v: JsonValue, path: JsonPath, options: JsonDecodeOptions): T {
                val o = v as? JsonObject ?: JsonCodecs.objectMismatch(path, v)
                return ObjectReader(o, fs.map { it.name }, path, options).make()
            }
        }
    }

    /** Gives the constructor block the decoded field values. */
    class ObjectReader internal constructor(
        obj: JsonObject,
        names: List<String>,
        private val path: JsonPath,
        private val options: JsonDecodeOptions,
    ) {
        /** For each declared field name, the raw member chosen for it (later members win). */
        private val chosen = HashMap<String, JsonValue>()

        init {
            for ((key, value) in obj.members) {
                val target = names.firstOrNull { it == key }
                    ?: if (options.caseInsensitiveKeys) names.firstOrNull { it.lowercase() == key.lowercase() } else null
                if (target == null) {
                    if (options.rejectUnknownKeys) {
                        throw JsonDecodeException(path.key(key), null, value, "unknown member '${path.key(key)}'")
                    }
                    continue
                }
                if (value == JsonNull && options.nullAsAbsent) continue
                chosen[target] = value
            }
        }

        fun <F> Field<*, F>.required(): F {
            val v = chosen[name] ?: throw JsonDecodeException(path.key(name), null, null, "missing member '${path.key(name)}'")
            return codec.read(v, path.key(name), options)
        }

        fun <F> Field<*, F>.orDefault(default: F): F {
            val v = chosen[name] ?: return default
            return codec.read(v, path.key(name), options)
        }

        fun Field<*, *>.isPresent(): Boolean = name in chosen
    }
}
