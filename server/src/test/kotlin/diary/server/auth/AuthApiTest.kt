package diary.server.auth

import diary.framework.web.IpRange
import diary.lib.security.SessionStore
import diary.framework.web.TestClient
import diary.lib.db.Database
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.server.Security
import diary.server.openDataStore
import diary.server.testWebApp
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
    private val log = MemoryLogSink()
    private val auth = AuthService(store, clock, iterations = 1000).also { it.setPassword(PASSWORD.toCharArray()) }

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
        for (path in listOf("/api/entries", "/api/entries/2024-03-15", "/api/export", "/data/images/x.png")) {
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
    fun aStrongerWorkFactorIsAppliedAtTheNextLogin() {
        val weak = AuthService(store, clock, iterations = 500)
        weak.setPassword(PASSWORD.toCharArray())
        val setAt = auth.passwordSetAt()
        clock.now += 1.minutes
        assertTrue(auth.storedHash()!!.startsWith("pbkdf2-sha256$500$"))
        assertEquals(AuthService.Result.Ok, auth.login(PASSWORD.toCharArray(), "x"))
        assertTrue(auth.storedHash()!!.startsWith("pbkdf2-sha256$1000$"))
        assertEquals(setAt, auth.passwordSetAt(), "a new work factor is not a new password")
    }

    private companion object {
        const val PASSWORD = "correct horse battery"
    }
}
