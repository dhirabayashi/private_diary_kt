package diary.framework.web

import diary.lib.http.HttpResponse
import java.net.InetAddress

/** An IP address or a CIDR range (`192.168.0.0/16`, `::1`, `fd00::/8`). */
class IpRange private constructor(private val network: ByteArray, private val bits: Int, private val text: String) {
    fun contains(address: InetAddress): Boolean {
        val a = normalize(address.address)
        if (a.size != network.size) return false
        var left = bits
        for (i in a.indices) {
            if (left <= 0) return true
            val mask = if (left >= 8) 0xFF else (0xFF shl (8 - left)) and 0xFF
            if ((a[i].toInt() and mask) != (network[i].toInt() and mask)) return false
            left -= 8
        }
        return true
    }

    override fun toString() = text

    companion object {
        /** null if [s] is not an IP literal with an optional prefix length. */
        fun parse(s: String): IpRange? {
            val addr = s.substringBefore('/')
            val ip = parseIp(addr) ?: return null
            val bytes = normalize(ip.address)
            val bits = if ('/' in s) s.substringAfter('/').takeIf { p -> p.isNotEmpty() && p.all { it in '0'..'9' } }?.toIntOrNull() ?: return null
                else bytes.size * 8
            if (bits !in 0..bytes.size * 8) return null
            return IpRange(bytes, bits, s)
        }

        /** IPv4-mapped IPv6 addresses compare as IPv4. */
        private fun normalize(b: ByteArray): ByteArray =
            if (b.size == 16 && (0 until 10).all { b[it] == 0.toByte() } && b[10] == 0xFF.toByte() && b[11] == 0xFF.toByte()) b.copyOfRange(12, 16) else b
    }
}

/** An IP literal (no DNS); brackets around IPv6 are accepted. */
internal fun parseIp(s: String): InetAddress? {
    val t = s.removePrefix("[").removeSuffix("]")
    if (t.isEmpty() || t.any { !(it.isLetterOrDigit() || it == '.' || it == ':') }) return null
    return try {
        InetAddress.ofLiteral(t)
    } catch (_: IllegalArgumentException) {
        null
    }
}

/**
 * Where a request really came from (PLAN.md 2.4 `proxy` mode). Forwarding headers (`Forwarded`, else
 * `X-Forwarded-For` / `-Proto` / `-Host`) are believed only from a connection by a trusted proxy (a
 * Unix domain socket counts as one); from anyone else they are ignored. The client is the rightmost
 * forwarded address that is not a trusted proxy.
 *
 * Without [trusted], the client is the peer and the scheme is [scheme] (`https` behind our own TLS).
 */
class Forwarding(private val scheme: String, private val trusted: List<IpRange>? = null) : Plugin {
    class Info(val client: String, val scheme: String, val host: String?, val viaProxy: Boolean)

    override fun install(app: WebAppBuilder) {
        app.intercept { call, next ->
            val info = resolve(call)
            call.attributes[INFO] = info
            if (info.viaProxy) call.attributes[CLIENT_ADDRESS] = info.client
            next()
        }
    }

    internal fun resolve(call: Call): Info {
        val remote = call.request.remoteAddress
        val unix = remote == "unix" || remote.startsWith("unix:")
        val peerText = if (unix) "unix" else stripPort(remote)
        val peer = parseIp(peerText)
        val fromProxy = trusted != null && (unix || (peer != null && trusted.any { it.contains(peer) }))
        if (!fromProxy) return Info(peerText, scheme, call.headers["Host"], viaProxy = false)

        val forwarded = call.headers.getAll("Forwarded")
        val hops: List<Map<String, String>> = if (forwarded.isNotEmpty()) {
            forwarded.flatMap { parseForwarded(it) }
        } else {
            val fors = call.headers.getAll("X-Forwarded-For").flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() }
            val last = buildMap {
                call.headers.getAll("X-Forwarded-Proto").flatMap { it.split(',') }.lastOrNull()?.trim()?.let { put("proto", it) }
                call.headers.getAll("X-Forwarded-Host").flatMap { it.split(',') }.lastOrNull()?.trim()?.let { put("host", it) }
            }
            fors.mapIndexed { i, f -> if (i == fors.lastIndex) last + ("for" to f) else mapOf("for" to f) }.ifEmpty { listOf(last) }
        }
        // The hop the trusted proxy added is the last one: its proto and host are the ones it saw.
        val nearest = hops.lastOrNull() ?: emptyMap()
        var client = peerText
        for (hop in hops.asReversed()) {
            val f = hop["for"] ?: break
            val addr = stripPort(f)
            client = addr
            val ip = parseIp(addr)
            if (ip == null || trusted.none { it.contains(ip) }) break
        }
        return Info(client, nearest["proto"]?.lowercase() ?: "http", nearest["host"] ?: call.headers["Host"], viaProxy = true)
    }

    internal companion object {
        val INFO = AttributeKey<Info>("forwarding")

        /** `1.2.3.4:5`, `[::1]:5`, `::1:5` (as the server writes peers) → the address. */
        fun stripPort(s: String): String = when {
            s.startsWith("[") -> s.substringBefore(']').removePrefix("[")
            s.count { it == ':' } == 1 -> s.substringBefore(':')
            s.count { it == ':' } > 1 && parseIp(s) == null -> s.substringBeforeLast(':')
            else -> s
        }

        /** RFC 7239: `for=1.2.3.4;proto=https, for="[::1]:80"` → one map per element. */
        fun parseForwarded(value: String): List<Map<String, String>> {
            val out = ArrayList<Map<String, String>>()
            var current = HashMap<String, String>()
            var i = 0
            fun finishPair(pair: String) {
                val eq = pair.indexOf('=')
                if (eq > 0) current.putIfAbsent(pair.substring(0, eq).trim().lowercase(), pair.substring(eq + 1).trim())
            }
            val pair = StringBuilder()
            while (i < value.length) {
                val c = value[i]
                when {
                    c == '"' -> {
                        i++
                        while (i < value.length && value[i] != '"') {
                            if (value[i] == '\\' && i + 1 < value.length) i++
                            pair.append(value[i]); i++
                        }
                    }
                    c == ';' -> { finishPair(pair.toString()); pair.clear() }
                    c == ',' -> { finishPair(pair.toString()); pair.clear(); out += current; current = HashMap() }
                    else -> pair.append(c)
                }
                i++
            }
            finishPair(pair.toString())
            out += current
            return out
        }
    }
}

private fun Call.forwarding(): Forwarding.Info =
    attributes[Forwarding.INFO] ?: Forwarding.Info(Forwarding.stripPort(request.remoteAddress), "http", headers["Host"], false)

/** The client's address (for logs and rate limits): the peer, or what a trusted proxy said. */
val Call.clientAddress: String get() = forwarding().client

/** `http` or `https`, as the client used it. */
val Call.scheme: String get() = forwarding().scheme

/** The host the client asked for (`Host`, or a trusted proxy's forwarded host). */
val Call.requestHost: String? get() = forwarding().host

/**
 * Same-origin rules (PLAN.md S1):
 *  - The requested host must be one of [allowedHosts] (port ignored). This stops DNS rebinding, where
 *    a hostile name resolves to this server and the browser treats it as that site's origin.
 *  - A request that changes something must not come from another origin: its `Origin`, when sent,
 *    must be this server's own (`scheme://host`); without `Origin`, `Sec-Fetch-Site` (when sent) must
 *    say same-origin. Clients that send neither (curl) pass; tokens guard sessions on top of this.
 * [requireHttps] turns away requests that did not arrive over HTTPS (behind a proxy, PLAN.md 2.4).
 */
class SameOrigin(
    allowedHosts: Collection<String>,
    private val badHost: (Call) -> HttpResponse,
    private val crossOrigin: (Call) -> HttpResponse,
    private val requireHttps: Boolean = false,
    private val notHttps: (Call) -> HttpResponse = crossOrigin,
    private val exempt: (Call) -> Boolean = { false },
) : Plugin {
    private val hosts = allowedHosts.map { normalizeHost(it) }.toSet()

    override fun install(app: WebAppBuilder) {
        app.intercept { call, next ->
            if (exempt(call)) return@intercept next()
            if (requireHttps && call.scheme != "https") return@intercept notHttps(call)
            val host = call.requestHost
            if (host == null || hostName(host) !in hosts) return@intercept badHost(call)
            if (!isSafe(call.method) && !sameOrigin(call, host)) return@intercept crossOrigin(call)
            next()
        }
    }

    private fun sameOrigin(call: Call, host: String): Boolean {
        val origin = call.headers["Origin"]
        if (origin != null) return origin.lowercase() == ownOrigin(call.scheme, host)
        val site = call.headers["Sec-Fetch-Site"] ?: return true
        return site == "same-origin" || site == "none"
    }

    internal companion object {
        /** `Host` → its name in lower case, without the port (IPv6 keeps its brackets). */
        fun hostName(host: String): String {
            val h = host.trim().lowercase()
            return if (h.startsWith("[")) h.substringBefore(']') + "]" else h.substringBefore(':')
        }

        fun normalizeHost(h: String): String = hostName(if (parseIp(h)?.address?.size == 16 && !h.startsWith("[")) "[$h]" else h)

        /** The origin a browser would send for this scheme and Host (default ports dropped). */
        fun ownOrigin(scheme: String, host: String): String {
            val h = host.trim().lowercase()
            val default = if (scheme == "https") ":443" else ":80"
            return "$scheme://" + h.removeSuffix(default)
        }
    }
}

/**
 * The plain-HTTP side of a TLS server (PLAN.md 2.4): a request for a page is sent to the same path
 * over HTTPS on [httpsPort]. Only [allowedHosts] are redirected to, so this is no open redirect.
 *
 * Only what [redirects] picks (by default GET and HEAD) is redirected; anything else is refused, so
 * that a client sending API calls in plain text notices instead of being quietly moved to HTTPS
 * (ASVS 5.0 4.1.2): what it sent has already crossed the network unencrypted.
 */
class HttpsRedirect(
    allowedHosts: Collection<String>,
    private val httpsPort: Int,
    private val redirects: (diary.lib.http.HttpRequest) -> Boolean = { it.method == "GET" || it.method == "HEAD" },
) : diary.lib.http.HttpHandler {
    private val hosts = allowedHosts.map { SameOrigin.normalizeHost(it) }.toSet()

    override fun handle(request: diary.lib.http.HttpRequest): HttpResponse {
        val name = request.headers["Host"]?.let { SameOrigin.hostName(it) }
        if (name == null || name !in hosts) return HttpResponse.text(400, "400 Bad Request", close = true)
        if (!redirects(request)) return HttpResponse.text(400, "400 Bad Request: use HTTPS", close = true)
        val port = if (httpsPort == 443) "" else ":$httpsPort"
        val target = "https://$name$port" + request.path + (request.query?.let { "?$it" } ?: "")
        return HttpResponse(308, diary.lib.http.Headers.of("Location" to target), closeConnection = true)
    }
}
