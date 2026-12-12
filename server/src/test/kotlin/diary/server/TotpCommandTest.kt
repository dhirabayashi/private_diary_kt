package diary.server

import diary.lib.db.Database
import diary.lib.db.open
import diary.lib.security.Totp
import diary.server.auth.AuthService
import java.io.ByteArrayOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

/** `diary totp` (ASVS 5.0 6.3.3): saved only once the app's code matches; `--off` removes it. */
class TotpCommandTest {
    private val dir = createTempDirectory("totp")
    private val db = dir.resolve("diary.db").toString()
    private val secret = ByteArray(20) { it.toByte() }

    private fun run(input: String, vararg args: String, terminal: Boolean = false): Triple<Int, String, String> {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val code = TotpCommand(input.encodeToByteArray().inputStream(), out, err, terminal) { secret.copyOf() }
            .run(listOf("--db", db) + args, emptyMap())
        return Triple(code, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun <T> auth(block: (AuthService) -> T): T = Database.open(db).use { block(AuthService(openDataStore(it, Clock.System))) }

    private fun now() = Totp.code(secret, Totp.step(Clock.System.now().epochSeconds))

    @Test
    fun setsUpAfterACodeMatchesAndComesOff() {
        val (noPassword, _, err0) = run("123456\n")
        assertEquals(1, noPassword)
        assertTrue("diary passwd" in err0, err0)
        auth { it.setPassword("a long enough password".toCharArray()) }

        val (wrong, _, err) = run("000000\n".let { if (now() == "000000") "111111\n" else it })
        assertEquals(1, wrong)
        assertTrue("登録はしていません" in err, err)
        assertFalse(auth { it.hasTotp() })

        val (ok, out, _) = run(now().chunked(3).joinToString(" ") + "\n")
        assertEquals(0, ok, out)
        assertTrue("otpauth://totp/Diary:owner?secret=AAAQEAYEAUDAOCAJBIFQYDIOB4IBCEQT" in out, out)
        assertTrue("鍵: AAAQ EAYE" in out)
        assertFalse("\u001b[" in out, "no QR code when not at a terminal")
        assertContentEquals(secret, auth { it.totpSecret() })
        val code = now()
        assertEquals(AuthService.Result.Wrong, auth { it.login("a long enough password".toCharArray(), "x", code) },
            "the code that confirmed the setup does not log in afterwards")

        assertTrue("\u001b[" in run(now() + "\n", terminal = true).second, "a QR code at a terminal")
        assertEquals(0, run("", "--off").first)
        assertNull(auth { it.totpSecret() })
        assertTrue(auth { it.totpSetAt() } != null)
    }
}
