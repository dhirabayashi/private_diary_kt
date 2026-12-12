package diary.server

import diary.framework.config.ConfigReader
import diary.framework.web.IpRange
import java.net.InetAddress

/** How the server is reached (PLAN.md 2.4 "動作モード"). */
enum class Mode { LOCAL, TLS, PROXY }

/**
 * Settings (PLAN.md 1.4): the original's environment variables and defaults, plus DIARY_BIND, whose
 * default is the loopback address instead of every interface, and the security settings of S1
 * (PLAN.md 2.4). Settings that do not fit the chosen mode are errors, so that no setting is quietly
 * ignored.
 */
class AppConfig(r: ConfigReader) {
    val port: Int = r.int("DIARY_PORT", cli = "port", default = 8080, range = 1..65535)
    val bind: String = r.string("DIARY_BIND", cli = "bind", default = "127.0.0.1", validate = ::isIpLiteral)
    val dbPath: String = r.string("DIARY_DB_PATH", cli = "db", default = "./diary.db")
    val imageDir: String = r.string("DIARY_IMAGE_DIR", cli = "image-dir", default = "./data/images")

    /** Largest ZIP upload for the import (PLAN.md 2.6): 2 GiB unless set. */
    val zipMaxBytes: Long = r.long("DIARY_ZIP_MAX_BYTES", cli = "zip-max-bytes", default = 2L * 1024 * 1024 * 1024, range = 1L..(64L shl 30))

    /** Most entries a ZIP may have (PLAN.md 2.6). */
    val zipMaxEntries: Int = r.int("DIARY_ZIP_MAX_ENTRIES", cli = "zip-max-entries", default = 100_000, range = 1..10_000_000)

    val mode: Mode = r.choice("DIARY_MODE", cli = "mode", default = Mode.LOCAL, values = Mode.entries)

    /**
     * Login required (S1). Off by default in `local` mode, where only this Mac can connect (turn it
     * on with DIARY_AUTH=on); always on in the other modes.
     */
    val auth: Boolean = r.choice("DIARY_AUTH", cli = "auth", default = if (mode == Mode.LOCAL) Switch.OFF else Switch.ON, values = Switch.entries) == Switch.ON

    /**
     * Host names the server answers to (the port is not compared). Required outside `local`, where
     * the loopback names are the default.
     */
    val hosts: List<String> = list(r.string("DIARY_HOSTS", cli = "hosts", default = "", validate = { s -> list(s).all(::isHostName) }))
        .ifEmpty { if (mode == Mode.LOCAL) listOf("localhost", "127.0.0.1", "[::1]") else emptyList() }

    val tlsCert: String = r.string("DIARY_TLS_CERT", cli = "tls-cert", default = "")
    val tlsKey: String = r.string("DIARY_TLS_KEY", cli = "tls-key", default = "")

    /** TLS 1.2 (AEAD suites only) besides 1.3; off unless set (PLAN.md 2.4). */
    val tls12: Boolean = r.boolean("DIARY_TLS12", cli = "tls12", default = false)

    /** A plain-HTTP port that only redirects to HTTPS (`tls` mode); 0 for none. */
    val httpRedirectPort: Int = r.int("DIARY_HTTP_REDIRECT_PORT", cli = "http-redirect-port", default = 0, range = 0..65535)

    /** A Unix domain socket to listen on instead of TCP (`proxy` mode). */
    val socket: String = r.string("DIARY_SOCKET", cli = "socket", default = "")

    /** Proxies whose forwarding headers are believed (`proxy` mode over TCP): IPs or CIDR ranges. */
    val trustedProxies: List<IpRange> = list(r.string("DIARY_TRUSTED_PROXIES", cli = "trusted-proxies", default = "",
        validate = { s -> list(s).all { IpRange.parse(it) != null } })).mapNotNull(IpRange::parse)

    /** `includeSubDomains` in HSTS (tls and proxy modes). */
    val hstsSubdomains: Boolean = r.boolean("DIARY_HSTS_SUBDOMAINS", cli = "hsts-subdomains", default = false)
    val sessionIdleMinutes: Int = r.int("DIARY_SESSION_IDLE_MINUTES", cli = "session-idle-minutes", default = 30, range = 1..24 * 60)
    val sessionMaxHours: Int = r.int("DIARY_SESSION_MAX_HOURS", cli = "session-max-hours", default = 12, range = 1..24 * 30)

    val bindAddress: InetAddress get() = InetAddress.ofLiteral(bind)

    init {
        val loopback = isIpLiteral(bind) && InetAddress.ofLiteral(bind).isLoopbackAddress
        fun notIn(name: String, set: Boolean) = r.check(!set) { "$name is not used in ${mode.name.lowercase()} mode" }
        when (mode) {
            Mode.LOCAL -> {
                // PLAN.md 2.4: no plain HTTP beyond this machine, and no setting to allow it.
                r.check(loopback) { "DIARY_BIND must be a loopback address in local mode (use DIARY_MODE=tls or proxy to serve other machines)" }
                notIn("DIARY_TLS_CERT", tlsCert.isNotEmpty()); notIn("DIARY_TLS_KEY", tlsKey.isNotEmpty())
                notIn("DIARY_HTTP_REDIRECT_PORT", httpRedirectPort != 0); notIn("DIARY_SOCKET", socket.isNotEmpty())
                notIn("DIARY_TRUSTED_PROXIES", trustedProxies.isNotEmpty()); notIn("DIARY_TLS12", tls12)
                notIn("DIARY_HSTS_SUBDOMAINS", hstsSubdomains)
            }
            Mode.TLS -> {
                r.check(tlsCert.isNotEmpty() && tlsKey.isNotEmpty()) { "tls mode needs DIARY_TLS_CERT and DIARY_TLS_KEY (PEM files)" }
                r.check(httpRedirectPort != port) { "DIARY_HTTP_REDIRECT_PORT must differ from DIARY_PORT" }
                notIn("DIARY_SOCKET", socket.isNotEmpty()); notIn("DIARY_TRUSTED_PROXIES", trustedProxies.isNotEmpty())
            }
            Mode.PROXY -> {
                r.check(socket.isNotEmpty() || loopback) { "DIARY_BIND must be a loopback address in proxy mode (or use DIARY_SOCKET)" }
                r.check(socket.isNotEmpty() || trustedProxies.isNotEmpty()) { "proxy mode over TCP needs DIARY_TRUSTED_PROXIES (the proxy's address)" }
                notIn("DIARY_TLS_CERT", tlsCert.isNotEmpty()); notIn("DIARY_TLS_KEY", tlsKey.isNotEmpty())
                notIn("DIARY_HTTP_REDIRECT_PORT", httpRedirectPort != 0); notIn("DIARY_TLS12", tls12)
            }
        }
        if (mode != Mode.LOCAL) {
            r.check(auth) { "DIARY_AUTH=off is only allowed in local mode" }
            r.check(hosts.isNotEmpty()) { "${mode.name.lowercase()} mode needs DIARY_HOSTS (the host names clients use, e.g. diary.example.com)" }
        }
    }

    enum class Switch { ON, OFF }

    private companion object {
        /** IP literals only: a host name would need a DNS lookup at startup. */
        fun isIpLiteral(s: String): Boolean = try {
            InetAddress.ofLiteral(s); true
        } catch (_: IllegalArgumentException) {
            false
        }

        fun list(s: String): List<String> = s.split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** A DNS name or an IP literal (IPv6 in brackets), without a port. */
        fun isHostName(s: String): Boolean =
            (s.startsWith("[") && s.endsWith("]") && isIpLiteral(s.substring(1, s.length - 1))) ||
                (s.isNotEmpty() && s.length <= 253 && s.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '.' } && !s.startsWith(".") && !s.startsWith("-"))
    }
}
