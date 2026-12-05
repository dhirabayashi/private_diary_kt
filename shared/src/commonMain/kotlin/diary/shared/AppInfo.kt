package diary.shared

/** Placeholder shared between server (JVM) and web (JS) to prove the module wiring (M0). */
object AppInfo {
    const val NAME: String = "private_diary_kt"

    fun greeting(platform: String): String = "$NAME: hello from $platform"
}
