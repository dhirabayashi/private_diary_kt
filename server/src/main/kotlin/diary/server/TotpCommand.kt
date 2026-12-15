package diary.server

import diary.framework.config.ConfigException
import diary.framework.config.ConfigReader
import diary.framework.config.ConfigSource
import diary.lib.db.Database
import diary.lib.db.DbException
import diary.lib.db.DbLockedException
import diary.lib.db.open
import diary.lib.security.Base32
import diary.lib.security.Totp
import diary.server.auth.AuthService
import diary.server.auth.QrCode
import java.io.InputStream
import java.io.OutputStream
import kotlin.time.Clock

/**
 * `diary totp`: sets up the second factor (ASVS 5.0 6.3.3), a TOTP of an authenticator app. It makes
 * a new secret, shows it as a QR code (at a terminal) and as text, and saves it only once a code from
 * the app matches, so a mistyped secret cannot lock the owner out. `--off` removes it. Like
 * `diary passwd`, it opens the DB itself, so the server must be stopped; the password must be set.
 */
class TotpCommand(
    private val input: InputStream,
    private val out: OutputStream,
    private val err: OutputStream,
    /** Whether [out] is a terminal (the QR code is drawn only there). */
    private val terminal: Boolean,
    private val newSecret: () -> ByteArray = Totp::newSecret,
) {
    private fun say(s: String) { out.write((s + "\n").encodeToByteArray()); out.flush() }
    private fun error(s: String) { err.write(("エラー: $s\n").encodeToByteArray()); err.flush() }

    fun run(args: List<String>, env: Map<String, String>, clock: Clock = Clock.System): Int {
        // `--off` is a flag without a value; the rest are settings like the server's.
        val off = "--off" in args
        val reader = ConfigReader(ConfigSource(env, args - "--off"))
        val dbPath = reader.string("DIARY_DB_PATH", cli = "db", default = DataDir.DB)
        try {
            reader.finish()
        } catch (e: ConfigException) {
            error(e.message ?: "invalid arguments")
            return 2
        }
        DataDir.prepare(dbPath)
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
            val auth = AuthService(openDataStore(it, clock), clock)
            if (!auth.hasPassword()) {
                error("先に diary passwd でパスワードを設定してください")
                return 1
            }
            if (off) {
                auth.setTotp(null)
                say("確認コード（TOTP）を外しました。tls と proxy のモードでは、登録し直すまでサーバーは起動しません（$dbPath）")
                return 0
            }
            val secret = newSecret()
            val uri = Totp.uri(secret, "Diary", "owner")
            say("認証アプリ（Google Authenticator、1Password、iOS の「パスワード」など）に、次の鍵を登録してください。")
            if (terminal) {
                say("")
                out.write(QrCode.encode(uri.encodeToByteArray()).toTerminal().encodeToByteArray())
            }
            say("")
            say("鍵: " + Base32.encode(secret).chunked(4).joinToString(" "))
            say("URI: $uri")
            say("")
            out.write("登録したら、アプリに表示された6桁のコードを入力してください: ".encodeToByteArray())
            out.flush()
            val code = readLine()?.filter { !it.isWhitespace() }
            val step = code?.let { c -> Totp.verify(secret, c, clock.now().epochSeconds, lastUsed = null) }
            if (step == null) {
                error("コードが一致しません。登録はしていません。端末の時計が合っているか確かめて、もう一度実行してください")
                return 1
            }
            auth.setTotp(secret, usedStep = step)
            say("確認コード（TOTP）を登録しました。次のログインから、パスワードと確認コードの両方が要ります（$dbPath）")
            return 0
        }
    }

    private fun readLine(): String? {
        val bytes = ArrayList<Byte>()
        while (true) {
            val b = input.read()
            if (b < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().decodeToString()
            if (b == '\n'.code) return bytes.toByteArray().decodeToString()
            if (bytes.size > 64) return null
            bytes += b.toByte()
        }
    }
}
