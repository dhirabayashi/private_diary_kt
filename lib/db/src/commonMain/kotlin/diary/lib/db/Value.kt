package diary.lib.db

/** Column and expression types (PLAN.md 2.3). Types are checked statically; there is no SQLite-style affinity. */
enum class SqlType {
    INTEGER, TEXT, BLOB, BOOLEAN;

    companion object {
        fun parse(name: String): SqlType? = when (name.lowercase()) {
            "integer" -> INTEGER
            "text" -> TEXT
            "blob" -> BLOB
            "boolean" -> BOOLEAN
            else -> null
        }
    }
}

/** A value stored in or computed by the DB. */
sealed class SqlValue : Comparable<SqlValue> {
    /** The value's type, or null for NULL. */
    abstract val type: SqlType?

    data object Null : SqlValue() {
        override val type: SqlType? get() = null
        override fun toString() = "NULL"
    }

    data class Int(val value: Long) : SqlValue() {
        override val type get() = SqlType.INTEGER
        override fun toString() = value.toString()
    }

    data class Text(val value: String) : SqlValue() {
        override val type get() = SqlType.TEXT
        override fun toString() = value
    }

    class Blob(bytes: ByteArray) : SqlValue() {
        private val data = bytes.copyOf()
        val size: kotlin.Int get() = data.size
        fun bytes(): ByteArray = data.copyOf()
        internal operator fun get(i: kotlin.Int): Byte = data[i]
        internal fun slice(from: kotlin.Int, to: kotlin.Int) = Blob(data.copyOfRange(from, to))
        internal val raw: ByteArray get() = data
        override val type get() = SqlType.BLOB
        override fun equals(other: Any?) = other is Blob && data.contentEquals(other.data)
        override fun hashCode() = data.contentHashCode()
        override fun toString() = "X'" + data.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase() } + "'"
    }

    data class Bool(val value: Boolean) : SqlValue() {
        override val type get() = SqlType.BOOLEAN
        override fun toString() = if (value) "TRUE" else "FALSE"
    }

    val isNull: Boolean get() = this === Null

    /**
     * The total order used for sorting and indexes: NULL first, then BOOLEAN (false < true),
     * INTEGER, TEXT in code point order (the same as UTF-8 byte order, like SQLite's BINARY
     * collation), then BLOB in unsigned byte order. Values of different types meet only when one of
     * them is NULL, because types are checked statically; the cross-type order is just for totality.
     */
    override fun compareTo(other: SqlValue): kotlin.Int {
        val r1 = rank(this)
        val r2 = rank(other)
        if (r1 != r2) return r1.compareTo(r2)
        return when (this) {
            Null -> 0
            is Bool -> value.compareTo((other as Bool).value)
            is Int -> value.compareTo((other as Int).value)
            is Text -> compareCodePoints(value, (other as Text).value)
            is Blob -> compareBytes(raw, (other as Blob).raw)
        }
    }

    companion object {
        val TRUE = Bool(true)
        val FALSE = Bool(false)

        fun of(b: Boolean): Bool = if (b) TRUE else FALSE

        /** Converts a Kotlin value passed to the API: null, Long, Int, String, ByteArray, Boolean or a SqlValue. */
        fun from(v: Any?): SqlValue = when (v) {
            null -> Null
            is SqlValue -> v
            is Long -> Int(v)
            is kotlin.Int -> Int(v.toLong())
            is Short -> Int(v.toLong())
            is Byte -> Int(v.toLong())
            is String -> Text(v)
            is ByteArray -> Blob(v)
            is Boolean -> of(v)
            else -> throw IllegalArgumentException("unsupported parameter type: ${v::class.simpleName}")
        }

        private fun rank(v: SqlValue): kotlin.Int = when (v) {
            Null -> 0
            is Bool -> 1
            is Int -> 2
            is Text -> 3
            is Blob -> 4
        }

        /** Compares strings by code point, which is also the order of their UTF-8 bytes. */
        fun compareCodePoints(a: String, b: String): kotlin.Int {
            val n = minOf(a.length, b.length)
            for (i in 0 until n) {
                val x = a[i]
                val y = b[i]
                if (x != y) return fixup(x) - fixup(y)
            }
            return a.length - b.length
        }

        // UTF-16 order differs from code point order only where a surrogate meets U+E000..U+FFFF.
        // Shift surrogates above that block so the first differing unit decides as code points would.
        private fun fixup(c: Char): kotlin.Int {
            val i = c.code
            return when {
                i >= 0xE000 -> i - 0x800
                i >= 0xD800 -> i + 0x2000
                else -> i
            }
        }

        fun compareBytes(a: ByteArray, b: ByteArray): kotlin.Int {
            val n = minOf(a.size, b.size)
            for (i in 0 until n) {
                val c = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (c != 0) return c
            }
            return a.size - b.size
        }
    }
}

/** Number of code points in [s] (what LENGTH and SUBSTR count). */
internal fun codePointCount(s: String): Int {
    var n = 0
    var i = 0
    while (i < s.length) {
        val c = s[i]
        i += if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) 2 else 1
        n++
    }
    return n
}

/** The UTF-16 index where code point number [cp] starts (or s.length). */
internal fun offsetOfCodePoint(s: String, cp: Long): Int {
    var i = 0
    var n = 0L
    while (i < s.length && n < cp) {
        val c = s[i]
        i += if (c.isHighSurrogate() && i + 1 < s.length && s[i + 1].isLowSurrogate()) 2 else 1
        n++
    }
    return i
}
