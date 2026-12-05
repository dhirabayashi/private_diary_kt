package diary.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class AppInfoTest {
    @Test
    fun greeting() {
        assertEquals("private_diary_kt: hello from test", AppInfo.greeting("test"))
    }
}
