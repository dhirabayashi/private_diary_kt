package diary.web

import diary.shared.AppInfo
import kotlinx.browser.document

fun main() {
    document.body?.textContent = AppInfo.greeting("web")
}
