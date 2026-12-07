package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.lib.db.Database
import diary.lib.db.DbException
import diary.lib.db.DbLockedException
import diary.lib.db.open
import diary.lib.log.LogSink
import diary.lib.log.Logger
import diary.server.auth.AuthService
import diary.server.auth.PasswordPolicy
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.Clock

/**
 * `diary passwd`: sets the login password (PLAN.md S1: there is no default password). At a terminal
 * it asks twice without echo; otherwise it reads one line from standard input (for scripts). Like
 * the SQL shell it opens the DB itself, so the server must be stopped; starting it again ends every
 * session made with the old password.
 */
class PasswordCommand(
    private val input: InputStream,
    private val out: OutputStream,
    private val err: OutputStream,
    /** Reads a password without echo, or null when there is no terminal. */
    private val prompt: ((String) -> CharArray?)?,
) {
    private fun say(s: String) { out.write((s + "\n").encodeToByteArray()); out.flush() }
    private fun error(s: String) { err.write(("エラー: $s\n").encodeToByteArray()); err.flush() }

    fun run(args: List<String>, env: Map<String, String>, clock: Clock = Clock.System): Int {
        val reader = ConfigReader(ConfigSource(env, args))
        val dbPath = reader.string("DIARY_DB_PATH", cli = "db", default = "./diary.db")
        try {
            reader.finish()
        } catch (e: ConfigException) {
            error(e.message ?: "invalid arguments")
            return 2
        }
        val password = read() ?: return 1
        try {
            PasswordPolicy.problem(password)?.let { error(it); return 1 }
            val db = try {
                Database.open(dbPath)
            } catch (_: DbLockedException) {
                error("DB を開けません: サーバー（または SQL シェル）が使用中です。サーバーを止めてから実行してください（$dbPath）")
                return 1
            } catch (e: DbException) {
                error("DB を開けません: ${e.message}")
                return 1
            }
            db.use {
                AuthService(openDataStore(it, clock), Logger("diary", object : LogSink { override fun write(line: String) {} }), clock).setPassword(password)
            }
            say("パスワードを設定しました（$dbPath）")
            return 0
        } finally {
            password.fill('\u0000')
        }
    }

    private fun read(): CharArray? {
        if (prompt != null) {
            val first = prompt.invoke("新しいパスワード: ") ?: return null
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
