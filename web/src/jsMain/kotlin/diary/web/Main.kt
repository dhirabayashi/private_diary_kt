package diary.web

import diary.framework.ui.DomHost
import diary.framework.ui.PLATFORM
import diary.framework.ui.browserPlatform
import diary.framework.ui.provide
import diary.framework.ui.render
import kotlinx.browser.document

/** The browser entry point: the only code that touches the real platform (PLAN.md 2.5). */
fun main() {
    val root = document.getElementById("app") ?: return
    val platform = browserPlatform()
    render(DomHost, root) {
        provide(PLATFORM, platform)
        diaryApp(EntriesApi(platform.http))
    }
}
