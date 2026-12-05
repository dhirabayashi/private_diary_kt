package diary.lib.http

import diary.lib.text.Ascii

/** Header fields in received/insertion order; names compare case-insensitively. Values are Latin-1 text. */
class Headers(private val fields: List<Pair<String, String>>) : Iterable<Pair<String, String>> {
    operator fun get(name: String): String? = fields.firstOrNull { Ascii.equalsIgnoreCase(it.first, name) }?.second
    fun getAll(name: String): List<String> = fields.filter { Ascii.equalsIgnoreCase(it.first, name) }.map { it.second }
    fun contains(name: String): Boolean = fields.any { Ascii.equalsIgnoreCase(it.first, name) }
    val size: Int get() = fields.size
    override fun iterator(): Iterator<Pair<String, String>> = fields.iterator()
    override fun toString(): String = fields.joinToString(", ") { "${it.first}: ${it.second}" }

    companion object {
        val EMPTY = Headers(emptyList())
        fun of(vararg fields: Pair<String, String>) = Headers(fields.toList())
    }
}

/** Mutable header list for building responses. `set` replaces, `add` appends. */
class HeadersBuilder {
    private val fields = ArrayList<Pair<String, String>>()

    fun set(name: String, value: String): HeadersBuilder {
        checkField(name, value)
        fields.removeAll { Ascii.equalsIgnoreCase(it.first, name) }
        fields += name to value
        return this
    }

    fun add(name: String, value: String): HeadersBuilder {
        checkField(name, value)
        fields += name to value
        return this
    }

    fun setIfAbsent(name: String, value: String): HeadersBuilder {
        if (fields.none { Ascii.equalsIgnoreCase(it.first, name) }) add(name, value)
        return this
    }

    fun remove(name: String): HeadersBuilder { fields.removeAll { Ascii.equalsIgnoreCase(it.first, name) }; return this }
    operator fun get(name: String): String? = fields.firstOrNull { Ascii.equalsIgnoreCase(it.first, name) }?.second
    fun build(): Headers = Headers(fields.toList())

    private fun checkField(name: String, value: String) {
        // Response splitting guard: no CR/LF/NUL or other controls may reach the wire.
        require(name.isNotEmpty() && name.all(HttpSyntax::isTokenChar)) { "invalid header name" }
        require(value.all { it == '\t' || it in ' '..'~' || it.code in 0x80..0xFF }) { "invalid header value for $name" }
    }
}

internal object HttpSyntax {
    fun isTokenChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "!#$%&'*+-.^_`|~"
}
