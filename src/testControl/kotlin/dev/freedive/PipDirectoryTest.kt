package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PipDirectoryTest {
    private fun app(label: String, pkg: String) = LaunchableApp(label, pkg, "$pkg.Main", 1, 1, 10_001)
    private val apps = listOf(app("Chrome", "example.browser"), app("YouTube", "example.video"),
        app("날씨", "example.weather"), app("파도톡", "example.chat"))

    private fun named(goal: String) = PipDirectory(apps, goal, RuntimeEnvironment.getApplication()).labels

    @Test fun koreanTasksNameTheirApps() {
        assertEquals(setOf("Chrome", "날씨"), named("크롬에서 내일 날씨 알아봐 줘"))
        assertEquals(setOf("YouTube"), named("유튜브에서 조개 영상을 찾아 줘"))
        assertEquals(setOf("파도톡"), named("파도톡에서 조개 방을 열어 줘"))
        assertEquals(emptySet<String>(), named("파도톡방 열어 줘"))
    }
}
