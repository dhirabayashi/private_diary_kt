package diary.lib.json

/** A parsed JSON value (RFC 8259). */
sealed interface JsonValue {
    val kind: JsonKind
}

enum class JsonKind { NULL, BOOLEAN, NUMBER, STRING, ARRAY, OBJECT }

data object JsonNull : JsonValue {
    override val kind get() = JsonKind.NULL
}

data class JsonBoolean(val value: Boolean) : JsonValue {
    override val kind get() = JsonKind.BOOLEAN
}

/** A number kept as its source text (already checked against the RFC 8259 grammar). */
data class JsonNumber(val raw: String) : JsonValue {
    override val kind get() = JsonKind.NUMBER

    /** The value if [raw] is a plain integer (`-?digits`, no fraction or exponent) that fits in a Long. */
    fun toLongOrNull(): Long? {
        val neg = raw.startsWith('-')
        val digits = if (neg) raw.substring(1) else raw
        if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
        var n = 0L
        for (c in digits) {
            val d = c - '0'
            // Accumulate negatively so Long.MIN_VALUE fits.
            if (n < (Long.MIN_VALUE + d) / 10) return null
            n = n * 10 - d
        }
        return if (neg) n else if (n == Long.MIN_VALUE) null else -n
    }
}

data class JsonString(val value: String) : JsonValue {
    override val kind get() = JsonKind.STRING
}

data class JsonArray(val items: List<JsonValue>) : JsonValue {
    override val kind get() = JsonKind.ARRAY
}

/** An object; [members] keeps source order and duplicate keys. */
data class JsonObject(val members: List<Pair<String, JsonValue>>) : JsonValue {
    override val kind get() = JsonKind.OBJECT

    /** The last member named exactly [key] (later duplicates win, as in most decoders). */
    operator fun get(key: String): JsonValue? = members.lastOrNull { it.first == key }?.second
}
