package diary.framework.web

import diary.lib.http.Headers
import diary.lib.http.HttpRequest
import diary.lib.http.HttpResponse
import diary.lib.http.HttpVersion
import diary.lib.http.RequestBody
import diary.lib.http.RequestHead
import diary.lib.log.Logger
import diary.lib.log.MemoryLogSink
import diary.lib.security.SessionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class SecurityTest {
    private class FakeClock(var now: Instant = Instant.fromEpochSeconds(1_700_000_000)) : Clock {
        override fun now() = now
        fun advance(d: Duration) { now += d }
    }

    private object NoBody : RequestBody {
        override val length = 0L
        override fun read(buf: ByteArray, off: Int, len: Int) = -1
    }

    /** Sends a request as if from [remote] (the socket's peer). */
    private fun WebApp.send(method: String, path: String, remote: String = "127.0.0.1:5000", vararg headers: Pair<String, String>): HttpResponse =
        handle(HttpRequest(RequestHead(method, path, HttpVersion.HTTP_1_1, Headers(headers.toList())), NoBody, remote))

    private fun HttpResponse.text(): String {
        val out = java.io.ByteArrayOutputStream()
        body.writeTo(object : diary.lib.http.ByteSink { override fun write(buf: ByteArray, off: Int, len: Int) = out.write(buf, off, len) })
        return out.toString(Charsets.UTF_8)
    }

    // --- cookies ---

    @Test
    fun cookiesAreParsedStrictlyAndWrittenWithTheirAttributes() {
        assertEquals(mapOf("a" to "1", "b" to "x", "c" to "q"), Cookies.parse(listOf("a=1; b=x; a=2", "c=\"q\"; bad; =v; d=a b")))
        assertEquals("__Host-s=abc; Path=/; Secure; HttpOnly; SameSite=Strict", Cookies.format("__Host-s", "abc", secure = true))
        assertEquals("s=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict", Cookies.format("s", "", secure = false, maxAgeSeconds = 0))
        assertFailsWith<IllegalArgumentException> { Cookies.format("__Host-s", "abc", secure = false) }
        assertFailsWith<IllegalArgumentException> { Cookies.format("s", "a;b", secure = true) }
    }



    private fun sessionApp(clock: Clock = Clock.System, secure: Boolean = false) = webApp(Logger("t", MemoryLogSink())) {
        install(Sessions(SessionStore(clock = clock), if (secure) SessionCookie.https("s") else SessionCookie.plain("s")))
        install(CsrfToken(rejected = { HttpResponse.text(403, "csrf") }, exempt = { it.path == "/login" }))
        install(RequireSession({ it.path.startsWith("/api/") }) { HttpResponse.text(401, "login") })
        routing {
            post("/login") { val s = startSession(); HttpResponse.text(200, s.csrfToken) }
            post("/logout") { endSession(); HttpResponse.text(204, "") }
            get("/api/x") { HttpResponse.text(200, "x") }
            post("/api/x") { HttpResponse.text(200, "changed") }
            get("/public") { HttpResponse.text(200, if (session == null) "anon" else "user") }
        }
    }

    private fun cookieOf(r: HttpResponse) = r.headers["Set-Cookie"]!!.substringBefore(';')

    @Test
    fun aSessionNeedsItsCookieAndItsTokenForChanges() {
        val app = sessionApp()
        assertEquals(401, app.send("GET", "/api/x").status)
        assertEquals("anon\n", app.send("GET", "/public").text())
        val login = app.send("POST", "/login")
        val token = login.text().trim()
        val cookie = cookieOf(login)
        assertTrue(login.headers["Set-Cookie"]!!.endsWith("; Path=/; HttpOnly; SameSite=Strict"))
        assertEquals("no-store", login.headers["Cache-Control"])
        assertEquals(200, app.send("GET", "/api/x", "x", "Cookie" to cookie).status)
        assertEquals(403, app.send("POST", "/api/x", "x", "Cookie" to cookie).status, "no token")
        assertEquals(403, app.send("POST", "/api/x", "x", "Cookie" to cookie, "X-CSRF-Token" to token + "x").status)
        assertEquals(200, app.send("POST", "/api/x", "x", "Cookie" to cookie, "X-CSRF-Token" to token).status)
        val again = app.send("POST", "/login", "x", "Cookie" to cookie)
        assertTrue(cookieOf(again) != cookie, "a new login gets a new ID")
        assertEquals(401, app.send("GET", "/api/x", "x", "Cookie" to cookie).status, "the old ID is gone")
        val c2 = cookieOf(again)
        val out = app.send("POST", "/logout", "x", "Cookie" to c2, "X-CSRF-Token" to again.text().trim())
        assertTrue(out.headers["Set-Cookie"]!!.contains("Max-Age=0"))
        assertEquals(401, app.send("GET", "/api/x", "x", "Cookie" to c2).status)
    }

    @Test
    fun overHttpsTheCookieIsHostPrefixedAndSecure() {
        val r = sessionApp(secure = true).send("POST", "/login")
        assertTrue(r.headers["Set-Cookie"]!!.startsWith("__Host-s="))
        assertTrue(r.headers["Set-Cookie"]!!.contains("; Secure"))
    }

    // --- origins and proxies ---

    private fun originApp(trusted: List<String>? = null, https: Boolean = false) = webApp(Logger("t", MemoryLogSink())) {
        install(Forwarding(if (https) "https" else "http", trusted?.map { IpRange.parse(it)!! }))
        install(SameOrigin(listOf("diary.example", "127.0.0.1", "::1"), { HttpResponse.text(400, "host") }, { HttpResponse.text(403, "origin") },
            requireHttps = trusted != null, notHttps = { HttpResponse.text(400, "https") }, exempt = { it.path == "/healthz" }))
        routing {
            get("/who") { HttpResponse.text(200, "$clientAddress $scheme $requestHost") }
            post("/who") { HttpResponse.text(200, "ok") }
            get("/healthz") { HttpResponse.text(200, "ok") }
        }
    }

    @Test
    fun onlyTheConfiguredHostsAreServed() {
        val app = originApp()
        assertEquals(200, app.send("GET", "/who", "1.2.3.4:5", "Host" to "diary.example:8080").status)
        assertEquals(200, app.send("GET", "/who", "1.2.3.4:5", "Host" to "DIARY.EXAMPLE").status)
        assertEquals(200, app.send("GET", "/who", "1.2.3.4:5", "Host" to "[::1]:80").status)
        assertEquals(400, app.send("GET", "/who", "1.2.3.4:5", "Host" to "evil.example").status, "DNS rebinding")
        assertEquals(400, app.send("GET", "/who", "1.2.3.4:5").status)
        assertEquals(200, app.send("GET", "/healthz", "1.2.3.4:5", "Host" to "evil.example").status)
    }

    @Test
    fun changesMustComeFromTheSameOrigin() {
        val app = originApp()
        fun post(vararg h: Pair<String, String>) = app.send("POST", "/who", "1.2.3.4:5", "Host" to "diary.example:8080", *h).status
        assertEquals(200, post("Origin" to "http://diary.example:8080"))
        assertEquals(403, post("Origin" to "http://diary.example"), "another port is another origin")
        assertEquals(403, post("Origin" to "https://diary.example:8080"))
        assertEquals(403, post("Origin" to "http://evil.example"))
        assertEquals(403, post("Origin" to "null"))
        assertEquals(200, post(), "curl")
        assertEquals(200, post("Sec-Fetch-Site" to "same-origin"))
        assertEquals(403, post("Sec-Fetch-Site" to "cross-site"))
        assertEquals(403, post("Sec-Fetch-Site" to "same-site"))
        assertEquals(200, app.send("GET", "/who", "1.2.3.4:5", "Host" to "diary.example", "Origin" to "http://evil.example").status, "reads are not changes")
        assertEquals(200, originApp(https = true).send("POST", "/who", "x", "Host" to "diary.example", "Origin" to "https://diary.example").status)
        assertEquals(200, originApp(https = true).send("POST", "/who", "x", "Host" to "diary.example:443", "Origin" to "https://diary.example").status)
    }

    @Test
    fun forwardingHeadersAreBelievedOnlyFromTrustedProxies() {
        val app = originApp(trusted = listOf("127.0.0.1", "10.0.0.0/8"))
        fun who(remote: String, vararg h: Pair<String, String>) = app.send("GET", "/who", remote, "Host" to "127.0.0.1", *h).text().trim()
        val https = arrayOf("X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "diary.example")
        assertEquals("203.0.113.9 https diary.example", who("127.0.0.1:4000", "X-Forwarded-For" to "203.0.113.9", *https))
        assertEquals("203.0.113.9 https diary.example", who("127.0.0.1:4000", "X-Forwarded-For" to "6.6.6.6, 203.0.113.9, 10.1.2.3", *https),
            "the rightmost untrusted address; the client's own claim to the left is not believed")
        assertEquals("https", app.send("GET", "/who", "8.8.8.8:1", "Host" to "diary.example", "X-Forwarded-For" to "1.1.1.1", *https).text().trim(),
            "an untrusted peer's headers are ignored, so it is not HTTPS")
        assertEquals("2001:db8::1 https diary.example", who("[::ffff:127.0.0.1]:4000",
            "X-Forwarded-For" to "192.0.2.60, [2001:db8::1]:4711", "X-Forwarded-Proto" to "http, https", "X-Forwarded-Host" to "diary.example"))
        assertEquals("203.0.113.9 https diary.example", who("127.0.0.1:4000", "X-Forwarded-For" to "203.0.113.9", *https,
            "Forwarded" to "for=1.2.3.4;proto=https;host=diary.example"), "Forwarded may be the client's own claim, passed on by the proxy")
        assertEquals("unix https diary.example", who("unix", *https), "a Unix socket's peer is the proxy, and no client was named")
        assertEquals("https", app.send("GET", "/who", "127.0.0.1:4000", "Host" to "diary.example", "X-Forwarded-Proto" to "http").text().trim())
        assertEquals(400, app.send("GET", "/who", "127.0.0.1:4000", "Host" to "evil.example", "X-Forwarded-Proto" to "https", "X-Forwarded-Host" to "evil.example").status)
    }

    @Test
    fun portsAreStrippedFromAddresses() {
        assertEquals("1.2.3.4", Forwarding.stripPort("1.2.3.4:5"))
        assertEquals("::1", Forwarding.stripPort("[::1]:5"))
        assertEquals("::1", Forwarding.stripPort("::1"))
    }

    @Test
    fun ipRangesMatchByPrefix() {
        val net = IpRange.parse("192.168.0.0/16")!!
        assertTrue(net.contains(java.net.InetAddress.ofLiteral("192.168.255.1")))
        assertFalse(net.contains(java.net.InetAddress.ofLiteral("192.169.0.1")))
        assertTrue(IpRange.parse("fd00::/8")!!.contains(java.net.InetAddress.ofLiteral("fd12::1")))
        assertFalse(IpRange.parse("fd00::/8")!!.contains(java.net.InetAddress.ofLiteral("192.168.0.1")))
        assertTrue(IpRange.parse("10.0.0.1/31")!!.contains(java.net.InetAddress.ofLiteral("10.0.0.0")))
        for (bad in listOf("", "x", "10.0.0.0/33", "10.0.0.0/", "localhost", "10.0.0.0/-1", "1.2.3.4/8x")) assertNull(IpRange.parse(bad), bad)
    }

    @Test
    fun httpsRedirectStaysOnAllowedHosts() {
        val r = HttpsRedirect(listOf("diary.example"), 8443)
        fun req(host: String?) = r.handle(HttpRequest(RequestHead("GET", "/a/b?c=d", HttpVersion.HTTP_1_1,
            Headers(listOfNotNull(host?.let { "Host" to it }))), NoBody, "1.2.3.4:5"))
        assertEquals(308, req("diary.example:8080").status)
        assertEquals("https://diary.example:8443/a/b?c=d", req("diary.example:8080").headers["Location"])
        assertEquals(400, req("evil.example").status)
        assertEquals(400, req(null).status)
        assertEquals("https://diary.example/a/b?c=d", HttpsRedirect(listOf("diary.example"), 443).handle(
            HttpRequest(RequestHead("GET", "/a/b?c=d", HttpVersion.HTTP_1_1, Headers.of("Host" to "diary.example")), NoBody, "x")).headers["Location"])
    }

    @Test
    fun onlyPagesAreRedirectedSoPlainApiCallsAreNoticed() {
        // ASVS 5.0 4.1.2: a POST (or what the predicate leaves out) in plain text is refused, not moved.
        val r = HttpsRedirect(listOf("diary.example"), 8443) { it.method == "GET" && !it.path.startsWith("/api/") }
        fun req(method: String, path: String) = r.handle(HttpRequest(RequestHead(method, path, HttpVersion.HTTP_1_1,
            Headers.of("Host" to "diary.example")), NoBody, "1.2.3.4:5"))
        assertEquals(308, req("GET", "/2024-03-15").status)
        assertEquals(400, req("GET", "/api/entries").status)
        assertEquals(400, req("POST", "/api/auth/login").status)
        assertEquals(400, HttpsRedirect(listOf("diary.example"), 8443).handle(HttpRequest(RequestHead("POST", "/", HttpVersion.HTTP_1_1,
            Headers.of("Host" to "diary.example")), NoBody, "x")).status, "by default only GET and HEAD")
    }

}
