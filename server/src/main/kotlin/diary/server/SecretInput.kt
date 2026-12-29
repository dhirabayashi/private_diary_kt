package diary.server

import java.io.InputStream

/**
 * Asks for a password or a passphrase: with [prompt] at a terminal (without echo; null if there is
 * none), otherwise one line from [input], for scripts. What went wrong goes to [error], and the result is null.
 */
class SecretInput(private val input: InputStream, private val prompt: ((String) -> CharArray?)?, private val error: (String) -> Unit) {
    /** A new one: at a terminal it is asked for twice. */
    fun new(label: String): CharArray? {
        if (prompt == null) return line()
        val first = prompt.invoke(label) ?: return null
        val second = prompt.invoke("もう一度入力してください: ") ?: return null
        val same = first.contentEquals(second)
        second.fill('\u0000')
        if (!same) {
            first.fill('\u0000')
            error("入力が一致しません")
            return null
        }
        return first
    }

    fun existing(label: String): CharArray? = if (prompt == null) line() else prompt.invoke(label)

    private fun line(): CharArray? {
        val bytes = ArrayList<Byte>()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (bytes.size > 16 * 1024) { error("入力が長すぎます"); return null }
            bytes += b.toByte()
        }
        if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
        return try {
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).toCharArray()
        } catch (_: CharacterCodingException) {
            error("入力が UTF-8 ではありません")
            null
        }
    }
}
