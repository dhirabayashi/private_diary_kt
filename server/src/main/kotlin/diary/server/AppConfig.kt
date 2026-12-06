package diary.server

import diary.framework.config.ConfigReader
import java.net.InetAddress

/**
 * Settings (PLAN.md 1.4): the original's environment variables and defaults, plus DIARY_BIND, whose
 * default is the loopback address instead of every interface.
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

    val bindAddress: InetAddress get() = InetAddress.ofLiteral(bind)

    private companion object {
        /** IP literals only: a host name would need a DNS lookup at startup. */
        fun isIpLiteral(s: String): Boolean = try {
            InetAddress.ofLiteral(s); true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
