package diary.server.auth

import diary.server.entries.Credentials
import diary.framework.data.eq
import diary.lib.security.PasswordHash
import diary.framework.web.IpRange
import diary.lib.security.SessionStore
import diary.framework.web.TestClient
import diary.lib.db.Database
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.Security
import diary.server.openDataStore
import diary.server.testWebApp
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class AuthApiTest {
    private class FakeClock(var now: Instant = Instant.parse("2024-03-15T03:00:00Z")) : Clock {
        override fun now() = now
    }

    private val clock = FakeClock()
    private val store = openDataStore(Database.inMemory(), clock)

    /** Every request must release the DB snapshots it read (storage v2 cannot checkpoint past them). */
    @AfterTest
    fun noSnapshotLeft() = assertEquals(0, store.database.openSnapshots(), "snapshots left acquired")
    private val log = MemoryLogSink()
    private val auth = AuthService(store, clock, cost = PasswordHash.Cost(32, 1, 1)).also { it.setPassword(PASSWORD.toCharArray()) }

    private fun client(https: Boolean = false, proxies: List<String>? = null, remote: String = "test"): TestClient {
        val security = Security(auth, SessionStore(clock = clock), listOf("localhost", "diary.example"), https, proxies?.map { IpRange.parse(it)!! })
        return TestClient(testWebApp(store, clock, security = security, log = Logger("t", log)), remoteAddress = remote)
    }

    private fun TestClient.login(password: String = PASSWORD, vararg headers: Pair<String, String>) =
        request("POST", "/api/auth/login", """{"password":"$password"}""".encodeToByteArray(), listOf("Content-Type" to "application/json") + headers)

    private fun TestClient.Response.cookie() = header("Set-Cookie")!!.substringBefore(';')
    private fun TestClient.Response.token() = Regex("\"csrf_token\":\"([^\"]+)\"").find(text)!!.groupValues[1]
    private fun TestClient.Response.code() = Regex("\"code\":\"([^\"]+)\"").find(text)?.groupValues?.get(1)

    @Test
    fun theApiAndImagesNeedALoginButThePagesDoNot() {
        val c = client()
        assertEquals("""{"data":{"auth_required":true,"authenticated":false}}""" + "\n", c.get("/api/auth/session").text)
        for (path in listOf("/api/entries", "/api/entries/2024-03-15", "/api/stats", "/api/export", "/data/images/x.png")) {
            val r = c.get(path)
            assertEquals(401, r.status, path)
            assertEquals("""{"error":{"code":"UNAUTHORIZED","message":"ログインしてください"}}""" + "\n", r.text)
        }
        assertEquals(401, c.post("/api/entries", """{"date":"2024-03-15","body":"x"}""").status)
        assertEquals(200, c.get("/healthz").status)
        assertEquals(200, c.get("/").status, "the page (with the login form) is public")
        assertEquals(200, c.get("/2024-03-15").status)
    }

    @Test
    fun aLoginOpensTheApiAndChangesNeedTheToken() {
        val c = client()
        val r = c.login()
        assertEquals(200, r.status, r.text)
        assertTrue(r.text.startsWith("""{"data":{"auth_required":true,"authenticated":true,"csrf_token":""""), r.text)
        assertEquals("no-store", r.header("Cache-Control"))
        val set = r.header("Set-Cookie")!!
        assertTrue(set.startsWith("diary_session=") && set.endsWith("; Path=/; HttpOnly; SameSite=Strict"), set)
        val cookie = "Cookie" to r.cookie()
        val token = r.token()
        assertEquals(token, c.get("/api/auth/session", listOf(cookie)).token())
        assertEquals(200, c.get("/api/entries", listOf(cookie)).status)
        val body = """{"date":"2024-03-15","body":"x"}""".encodeToByteArray()
        val json = "Content-Type" to "application/json"
        val noToken = c.request("POST", "/api/entries", body, listOf(json, cookie))
        assertEquals(403 to "CSRF_FAILED", noToken.status to noToken.code())
        assertEquals(201, c.request("POST", "/api/entries", body, listOf(json, cookie, "X-CSRF-Token" to token)).status)
        assertEquals(403, c.request("DELETE", "/api/entries/2024-03-15", headers = listOf(cookie, "X-CSRF-Token" to "x$token")).status)

        val relogin = c.login(PASSWORD, cookie)
        assertEquals(200, relogin.status, "logging in again needs no token")
        assertEquals(401, c.get("/api/entries", listOf(cookie)).status, "and replaces the old session")
        val cookie2 = "Cookie" to relogin.cookie()
        assertEquals(403, c.request("POST", "/api/auth/logout", headers = listOf(cookie2)).status, "logout needs the token")
        val out = c.request("POST", "/api/auth/logout", headers = listOf(cookie2, "X-CSRF-Token" to relogin.token()))
        assertEquals(204, out.status)
        assertTrue(out.header("Set-Cookie")!!.contains("Max-Age=0"))
        assertEquals("\"cache\"", out.header("Clear-Site-Data"), "cached images go too (ASVS 5.0 14.3.1)")
        assertEquals(401, c.get("/api/entries", listOf(cookie2)).status)
    }

    @Test
    fun sessionsTimeOut() {
        val c = client()
        val cookie = "Cookie" to c.login().cookie()
        clock.now += 29.minutes
        assertEquals(200, c.get("/api/entries", listOf(cookie)).status)
        clock.now += 30.minutes
        assertEquals(401, c.get("/api/entries", listOf(cookie)).status)
    }

    @Test
    fun wrongPasswordsAreLimitedPerClient() {
        val c = client()
        assertEquals(400 to "INVALID_REQUEST", c.request("POST", "/api/auth/login", "{}".encodeToByteArray()).let { it.status to it.code() })
        repeat(4) {
            val r = c.login("wrong")
            assertEquals(401 to "INVALID_PASSWORD", r.status to r.code())
            assertNull(r.header("Set-Cookie"))
        }
        val fifth = c.login("wrong")
        assertEquals(401, fifth.status)
        val locked = c.login()
        assertEquals(429 to "TOO_MANY_ATTEMPTS", locked.status to locked.code(), "even the right password waits")
        assertEquals("900", locked.header("Retry-After"))
        assertTrue(log.lines.any { "\"msg\":\"auth.login_failed\"" in it && "\"client\":\"test\"" in it })
        assertFalse(log.lines.any { PASSWORD in it || "wrong" in it }, "passwords never reach the log")
        clock.now += 15.minutes
        assertEquals(200, c.login().status)
    }

    @Test
    fun overHttpsTheCookieIsSecureAndHstsIsSent() {
        val r = client(https = true).login()
        assertTrue(r.header("Set-Cookie")!!.startsWith("__Host-diary_session=") && "; Secure" in r.header("Set-Cookie")!!)
        assertEquals("max-age=31536000", r.header("Strict-Transport-Security"))
        assertNull(client().get("/").header("Strict-Transport-Security"))
        val sub = TestClient(testWebApp(store, clock, security = Security(auth, SessionStore(clock = clock), listOf("localhost"), true, hstsSubdomains = true)))
        assertEquals("max-age=31536000; includeSubDomains", sub.get("/").header("Strict-Transport-Security"))
    }

    @Test
    fun apiAnswersAreNeverCached() {
        // ASVS 5.0 14.2.2, 14.3.2: diary text stays out of every cache; pages may be revalidated.
        val c = client()
        val r = c.login()
        assertEquals("no-store", r.header("Cache-Control"))
        val cookie = "Cookie" to r.cookie()
        assertEquals("no-store", c.get("/api/entries", listOf(cookie)).header("Cache-Control"))
        assertEquals("no-store", c.get("/api/entries/2024-03-15", listOf(cookie)).header("Cache-Control"), "errors too")
        assertEquals("no-store", c.get("/api/entries").header("Cache-Control"), "and the 401")
        assertEquals("no-cache", c.get("/").header("Cache-Control"))
    }

    @Test
    fun otherSitesAndOtherHostNamesAreTurnedAway() {
        val c = client()
        val cross = c.login(PASSWORD, "Origin" to "http://evil.example")
        assertEquals(403 to "CROSS_ORIGIN", cross.status to cross.code())
        assertEquals(200, c.login(PASSWORD, "Origin" to "http://localhost").status)
        // A name that resolves to this server (DNS rebinding) but is not one of its hosts.
        val evil = TestClient(testWebApp(store, clock, security = Security(auth, SessionStore(clock = clock), listOf("diary.example"), false)),
            defaultHeaders = listOf("Host" to "evil.example"))
        assertEquals(400 to "INVALID_HOST", evil.get("/").let { it.status to it.code() })
        assertEquals(400, evil.get("/api/auth/session").status)
    }

    @Test
    fun behindAProxyOnlyHttpsIsAcceptedAndTheClientIsTheForwardedOne() {
        val c = client(https = true, proxies = listOf("10.0.0.1"))
        // TestClient's peer is "test", which is not a trusted proxy: forwarding headers are ignored.
        val direct = c.get("/api/auth/session", listOf("X-Forwarded-Proto" to "https"))
        assertEquals(400 to "HTTPS_REQUIRED", direct.status to direct.code())

        val proxy = client(https = true, proxies = listOf("10.0.0.1"), remote = "10.0.0.1:50000")
        fun from(ip: String) = arrayOf("X-Forwarded-For" to ip, "X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "diary.example")
        assertEquals(400, proxy.get("/api/auth/session", listOf("X-Forwarded-Proto" to "http")).status)
        assertEquals(200, proxy.get("/api/auth/session", from("198.51.100.7").toList()).status)
        repeat(5) { assertEquals(401, proxy.login("wrong", *from("198.51.100.7")).status) }
        assertEquals(429, proxy.login(PASSWORD, *from("198.51.100.7")).status)
        val other = proxy.login(PASSWORD, *from("203.0.113.5"), "Origin" to "https://diary.example")
        assertEquals(200, other.status, "another client behind the same proxy is not locked out")
        assertTrue(log.lines.any { "\"msg\":\"auth.login_failed\"" in it && "198.51.100.7" in it })
    }

    @Test
    fun withoutLoginTheStateSaysSo() {
        val c = TestClient(testWebApp(store, clock))
        assertEquals("""{"data":{"auth_required":false,"authenticated":true}}""" + "\n", c.get("/api/auth/session").text)
        assertEquals(404, c.login().status, "no login endpoint")
        assertEquals(200, c.get("/api/entries").status)
    }

    @Test
    fun aHashOfAnotherCostOrOfAnEarlierVersionIsReplacedAtTheNextLogin() {
        AuthService(store, clock, cost = PasswordHash.Cost(16, 1, 1)).setPassword(PASSWORD.toCharArray())
        val setAt = auth.passwordSetAt()
        clock.now += 1.minutes
        // As written by the versions before Argon2id.
        val b64 = java.util.Base64.getEncoder().withoutPadding()
        val salt = ByteArray(16) { it.toByte() }
        val pbkdf2 = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(javax.crypto.spec.PBEKeySpec(PASSWORD.toCharArray(), salt, 1000, 256)).encoded
        for (old in listOf(auth.storedHash()!!, "pbkdf2-sha256\$1000\$${b64.encodeToString(salt)}\$${b64.encodeToString(pbkdf2)}")) {
            store.transaction { update(Credentials, Credentials.id eq 1L) { it[Credentials.passwordHash] = old } }
            assertEquals(AuthService.Result.Wrong, auth.login("not the password".toCharArray(), "x"))
            assertEquals(old, auth.storedHash())
            assertEquals(AuthService.Result.Ok, auth.login(PASSWORD.toCharArray(), "x"))
            assertTrue(auth.storedHash()!!.startsWith("\$argon2id\$v=19\$m=32,t=1,p=1\$"), auth.storedHash())
            assertEquals(AuthService.Result.Ok, auth.login(PASSWORD.toCharArray(), "x"))
            assertEquals(setAt, auth.passwordSetAt(), "a new way to hash is not a new password")
        }
    }

    // --- at the same time ---

    /** Runs [block] on another thread and says whether it was still waiting after a while. */
    private fun <T> meanwhile(block: () -> T): Pair<Boolean, java.util.concurrent.CompletableFuture<T>> {
        val f = java.util.concurrent.CompletableFuture<T>()
        kotlin.concurrent.thread { try { f.complete(block()) } catch (t: Throwable) { f.completeExceptionally(t) } }
        val waits = try { f.get(200, java.util.concurrent.TimeUnit.MILLISECONDS); false } catch (_: java.util.concurrent.TimeoutException) { true }
        return waits to f
    }

    @Test
    fun aLoginDuringAPasswordChangeCannotUseTheOldPassword() {
        var late: java.util.concurrent.CompletableFuture<AuthService.Result>? = null
        var waited = false
        auth.verifyPassword(PASSWORD.toCharArray(), "x") {
            val (w, f) = meanwhile { auth.login(PASSWORD.toCharArray(), "y") }
            waited = w
            late = f
            auth.setPassword("another long password".toCharArray())
        }
        assertTrue(waited, "one password check at a time")
        assertEquals(AuthService.Result.Wrong, late!!.get())
        assertEquals(AuthService.Result.Ok, auth.login("another long password".toCharArray(), "y"))
    }

    /** Otherwise a change could end all sessions just before one made with the old password starts. */
    @Test
    fun thePasswordCannotChangeWhileASessionStarts() {
        var change: Pair<Boolean, java.util.concurrent.CompletableFuture<Unit>>? = null
        val sessionClock = object : Clock {
            override fun now(): Instant {
                if (change == null) change = meanwhile { auth.setPassword("another long password".toCharArray()) }
                return clock.now
            }
        }
        val security = Security(auth, SessionStore(clock = sessionClock), listOf("localhost"), false, null)
        val c = TestClient(testWebApp(store, clock, security = security, log = Logger("t", log)), remoteAddress = "test")
        assertEquals(200, c.login().status)
        assertTrue(change!!.first, "the change waits for the login")
        change!!.second.get()
        assertEquals(AuthService.Result.Wrong, auth.login(PASSWORD.toCharArray(), "x"))
    }

    @Test
    fun attemptsSentTogetherDoNotGetPastTheLimit() {
        val results = java.util.concurrent.ConcurrentLinkedQueue<AuthService.Result>()
        // All pass the first look at the limit while the password is held.
        val threads = ArrayList<Thread>()
        auth.verifyPassword(PASSWORD.toCharArray(), "x") {
            repeat(20) { threads += kotlin.concurrent.thread { results += auth.login("not the password".toCharArray(), "y") } }
            Thread.sleep(300)
        }
        threads.forEach { it.join() }
        assertEquals(5, results.count { it == AuthService.Result.Wrong })
        assertEquals(15, results.count { it is AuthService.Result.TooMany && !it.busy })
    }

    private fun TestClient.postJson(path: String, json: String, vararg headers: Pair<String, String>) =
        request("POST", path, json.encodeToByteArray(), listOf("Content-Type" to "application/json") + headers)

    @Test
    fun thePasswordChangeNeedsTheCurrentOneAndEndsEverySession() {
        val sessions = SessionStore(clock = clock)
        val security = Security(auth, sessions, listOf("localhost"), false)
        val a = TestClient(testWebApp(store, clock, security = security), remoteAddress = "a")
        val b = TestClient(testWebApp(store, clock, security = security), remoteAddress = "b")
        val la = a.login()
        val lb = b.login()
        val ca = "Cookie" to la.cookie()
        val ta = "X-CSRF-Token" to la.token()
        assertEquals(401, a.postJson("/api/auth/password", """{"current":"x","new":"y"}""").status, "needs a session")
        assertEquals(403, a.postJson("/api/auth/password", """{"current":"$PASSWORD","new":"another strong secret"}""", ca).status, "and the token")
        val wrong = a.postJson("/api/auth/password", """{"current":"wrong","new":"another strong secret"}""", ca, ta)
        assertEquals(401 to "INVALID_PASSWORD", wrong.status to wrong.code())
        val weak = a.postJson("/api/auth/password", """{"current":"$PASSWORD","new":"passwordpassword"}""", ca, ta)
        assertEquals(400 to "WEAK_PASSWORD", weak.status to weak.code())
        assertEquals(200, a.get("/api/entries", listOf(ca)).status, "a refused change ends nothing")
        val ok = a.postJson("/api/auth/password", """{"current":"$PASSWORD","new":"another strong secret"}""", ca, ta)
        assertEquals(200, ok.status, ok.text)
        assertEquals(401, a.get("/api/entries", listOf(ca)).status, "the old ID is gone")
        assertEquals(200, a.get("/api/entries", listOf("Cookie" to ok.cookie())).status, "this browser goes on under a new one")
        assertEquals(401, b.get("/api/entries", listOf("Cookie" to lb.cookie())).status, "other sessions end")
        assertEquals(401, b.login().status)
        assertEquals(200, b.login("another strong secret").status)
        assertTrue(log.lines.isEmpty() || log.lines.none { "another strong secret" in it })
    }

    @Test
    fun sessionsCanBeSeenAndEndedWithThePasswordAgain() {
        val sessions = SessionStore(clock = clock)
        val security = Security(auth, sessions, listOf("localhost"), false)
        val a = TestClient(testWebApp(store, clock, security = security), remoteAddress = "198.51.100.1:5")
        val b = TestClient(testWebApp(store, clock, security = security), remoteAddress = "198.51.100.2:5")
        val la = a.login()
        val lb = b.login()
        val ca = "Cookie" to la.cookie()
        val ta = "X-CSRF-Token" to la.token()
        assertEquals(401, a.get("/api/auth/sessions").status)
        val list = a.get("/api/auth/sessions", listOf(ca))
        assertEquals("no-store", list.header("Cache-Control"))
        val handles = Regex("\"handle\":\"([^\"]+)\"").findAll(list.text).map { it.groupValues[1] }.toList()
        assertEquals(2, handles.size, list.text)
        assertTrue("\"client\":\"198.51.100.2\"" in list.text && "\"current\":true" in list.text, list.text)
        assertFalse(la.cookie().substringAfter('=') in list.text, "the list holds no session ID")
        val mine = Regex("\"handle\":\"([^\"]+)\"[^}]*\"current\":true").find(list.text)!!.groupValues[1]
        val other = handles.single { it != mine }
        val wrong = a.postJson("/api/auth/sessions/end", """{"password":"wrong","handle":"$other"}""", ca, ta)
        assertEquals(401 to "INVALID_PASSWORD", wrong.status to wrong.code())
        assertEquals(200, b.get("/api/entries", listOf("Cookie" to lb.cookie())).status)
        assertEquals(400 to "CURRENT_SESSION", a.postJson("/api/auth/sessions/end", """{"password":"$PASSWORD","handle":"$mine"}""", ca, ta).let { it.status to it.code() })
        assertEquals(404, a.postJson("/api/auth/sessions/end", """{"password":"$PASSWORD","handle":"nope"}""", ca, ta).status)
        val end = a.postJson("/api/auth/sessions/end", """{"password":"$PASSWORD","handle":"$other"}""", ca, ta)
        assertEquals("""{"data":{"ended":1}}""", end.text.trim())
        assertEquals(401, b.get("/api/entries", listOf("Cookie" to lb.cookie())).status)
        assertEquals(200, a.get("/api/entries", listOf(ca)).status)
        val lb2 = b.login()
        val all = a.postJson("/api/auth/sessions/end", """{"password":"$PASSWORD"}""", ca, ta)
        assertEquals("""{"data":{"ended":1}}""", all.text.trim())
        assertEquals(401, b.get("/api/entries", listOf("Cookie" to lb2.cookie())).status)
        assertEquals(200, a.get("/api/entries", listOf(ca)).status, "all others, not this one")
    }

    @Test
    fun withTotpALoginNeedsTheCodeToo() {
        val secret = diary.lib.security.Totp.newSecret()
        auth.setTotp(secret)
        val c = client()
        assertEquals("""{"data":{"auth_required":true,"authenticated":false,"totp_required":true}}""" + "\n", c.get("/api/auth/session").text)
        fun code(offset: Long = 0) = diary.lib.security.Totp.code(secret, diary.lib.security.Totp.step(clock.now.epochSeconds) + offset)
        val none = c.login()
        assertEquals(401, none.status)
        assertTrue("パスワードまたは確認コードが正しくありません" in none.text, none.text)
        val badCode = c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"000000"}""".let { if (code() == "000000") it.replace("000000", "111111") else it })
        val badPassword = c.postJson("/api/auth/login", """{"password":"wrong","code":"${code()}"}""")
        assertEquals(badCode.text, badPassword.text, "a wrong code and a wrong password look the same")
        val ok = c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"${code()}"}""")
        assertEquals(200, ok.status, ok.text)
        assertTrue("\"totp_required\":true" in ok.text)
        val again = c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"${code()}"}""")
        assertEquals(401, again.status, "a code works once (ASVS 5.0 6.5.1)")
        assertEquals(200, c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"${code(1)}"}""").status, "the next step's code still works")
        // The password change asks for the password only (ASVS 5.0 7.5.2: at least one factor).
        val cookie = "Cookie" to ok.cookie()
        clock.now += 5.minutes
        val relogin = c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"${code()}"}""")
        val change = c.postJson("/api/auth/password", """{"current":"$PASSWORD","new":"another strong secret"}""",
            "Cookie" to relogin.cookie(), "X-CSRF-Token" to relogin.token())
        assertEquals(200, change.status, change.text)
        assertTrue(cookie.second.isNotEmpty())
    }

    @Test
    fun wrongCodesCountAgainstTheLimit() {
        auth.setTotp(diary.lib.security.Totp.newSecret())
        val c = client()
        repeat(5) { assertEquals(401, c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"123456"}""").status) }
        assertEquals(429, c.postJson("/api/auth/login", """{"password":"$PASSWORD","code":"123456"}""").status)
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
