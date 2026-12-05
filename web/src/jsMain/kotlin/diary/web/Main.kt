package diary.web

import diary.shared.AppInfo
import kotlinx.browser.document

/** M1: an empty SPA shell. The UI framework and pages arrive in M3. */
fun main() {
    val root = document.getElementById("app") ?: return
    root.textContent = AppInfo.NAME
}
