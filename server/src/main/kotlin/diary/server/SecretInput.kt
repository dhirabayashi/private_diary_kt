package diary.server

import java.io.InputStream

/** Why no password or passphrase was read, in words for the user. */
class SecretInputException(message: String) : Exception(message)

/**
 * Asks for a password or a passphrase: with [prompt] at a terminal (without echo; null if there is
 * none), otherwise one line from [input], for scripts. Throws [SecretInputException].
 */
class SecretInput(private val input: InputStream, private val prompt: ((String) -> CharArray?)?) {
    /** A new one: at a terminal it is asked for twice. */
    fun new(label: String): CharArray {
        val first = existing(label)
        if (prompt == null) return first
        val second = existing("もう一度入力してください: ")
        val same = first.contentEquals(second)
        second.fill('\u0000')
        if (!same) {
            first.fill('\u0000')
            throw SecretInputException("入力が一致しません")
        }
        return first
    }

    fun existing(label: String): CharArray =
        if (prompt == null) line() else prompt.invoke(label) ?: throw SecretInputException("入力がありませんでした")

    private fun line(): CharArray {
        val bytes = ArrayList<Byte>()
        while (true) {
            val b = input.read()
            if (b < 0 || b == '\n'.code) break
            if (bytes.size > 16 * 1024) throw SecretInputException("入力が長すぎます")
            bytes += b.toByte()
        }
        if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
        return try {
            bytes.toByteArray().decodeToString(throwOnInvalidSequence = true).toCharArray()
        } catch (_: CharacterCodingException) {
            throw SecretInputException("入力が UTF-8 ではありません")
        }
    }

    companion object {
        /**
         * The prompt of this process, or null when [input] is not typed. Java has a console only if the
         * output is a terminal too. With `diary … | tee log` the line would be typed in plain sight, once,
         * and without being asked for: that is refused.
         */
        fun terminal(): ((String) -> CharArray?)? {
            val console = System.console()
            if (console != null) return { console.readPassword("%s", it) }
            if (!typed()) return null
            return { throw SecretInputException("出力を画面以外へつなぐと、入力を隠して尋ねられません。つながずに実行してください") }
        }

        private fun typed(): Boolean = try {
            ProcessBuilder("/bin/test", "-t", "0").redirectInput(ProcessBuilder.Redirect.INHERIT).start().waitFor() == 0
        } catch (_: java.io.IOException) {
            false
        }
    }
}
