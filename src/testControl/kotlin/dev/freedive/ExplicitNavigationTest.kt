package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitNavigationTest {
    @Test fun aKoreanParticleKeepsTheNameItFollows() {
        for ((words, name) in listOf("파도톡에서 찾아 줘" to "파도톡", "Tides를 열고" to "Tides", "조개 사진을 찾아 줘" to "조개 사진",
            "바다로 가는 길" to "바다", "서울로 가는 길" to "서울", "곧 갈게라고 써 줘" to "곧 갈게", "파도톡에서는" to "파도 톡")) {
            assertTrue(words, words.supplies(name))
        }
        for ((words, name) in listOf("사과 찾아 줘" to "사", "가을 노래" to "가", "파도톡방 열어 줘" to "파도톡", "바다으로" to "바다")) {
            assertFalse(words, words.supplies(name))
        }
        assertTrue("유튜브에서 조개 사진을 찾아 줘".permitsSearchText("조개 사진"))
        assertFalse("유튜브에서 조개 사진을 찾아 줘".permitsSearchText("바다 사진"))
        assertFalse("크롬에서 급여 명세를 찾아 줘".permitsSearchText("급여 명세"))
    }

    @Test fun aSpokenKoreanNameFindsOneLauncherLabel() {
        fun app(label: String, pkg: String) = LaunchableApp(label, pkg, "$pkg.Main", 1, 1, 10_001)
        val apps = listOf(app("YouTube", "example.video"), app("카카오톡", "example.chat"), app("날씨", "example.weather"))
        assertEquals("example.video", apps.uniqueApp("유튜브")?.packageName)
        assertEquals("example.chat", apps.uniqueApp("카톡")?.packageName)
        assertEquals("example.own", (apps + app("유튜브", "example.own")).uniqueApp("유튜브")?.packageName)
        assertNull((apps + app("YouTube", "example.copy")).uniqueApp("유튜브"))
        assertEquals(Decision.DIRECT, AgentProgress("카톡 켜 줘").openDecision("카카오톡", apps.map { it.label }))
        assertEquals(Decision.REVIEW, AgentProgress("카톡 켜 줘").openDecision("날씨", apps.map { it.label }))
        assertTrue("유튜브에서 날씨 찾아 줘".mentionsSpokenName("YouTube"))
        assertFalse("날씨 찾아 줘".mentionsSpokenName("YouTube"))
    }

    @Test fun aKoreanLaunchNamesOneWholeApp() {
        val chat = LaunchableApp("파도톡", "example.chat", "example.chat.Main", 1, 1, 10_001)
        for (request in listOf("파도톡 켜 줘", "파도톡 열어줘", "파도톡을 열어 주세요.", "파도톡 앱 좀 실행해 줘", "아니 파도톡 켜 보라고")) {
            assertEquals(request, "파도톡", request.requestedLaunchLabel())
            assertEquals(request, Decision.DIRECT, AgentProgress(request).openDecision("파도톡", listOf("파도톡", "Tides")))
            assertEquals("파도톡", listOf(chat).launchLabel("PadoTalk", request))
        }
        assertEquals("마을", "마을 켜 줘".requestedLaunchLabel())
        assertEquals("Tides", "Tides를 열어 줘".requestedLaunchLabel())
        for (request in listOf("파도톡 켜지 마", "그거 켜 봐", "파도톡 열고 메시지 보내 줘", "파도톡 열고 Tides 켜 줘",
            "파도톡 삭제 앱 열어 줘", "파도톡에서 Tides 방 열어 줘", "파도톡 켜 줘 그리고 메시지 삭제해 줘")) {
            assertNull(request, request.requestedLaunchLabel())
            assertEquals("PadoTalk", listOf(chat).launchLabel("PadoTalk", request))
        }
        assertEquals("PadoTalk", listOf(chat, chat.copy(packageName = "example.copy")).launchLabel("PadoTalk", "파도톡 켜 줘"))
    }

    @Test fun exactLaunchOnly() {
        assertTrue("Open Field Notes".explicitLaunch("field notes"))
        assertTrue("请打开相册".explicitLaunch("相册"))
        assertTrue("Please launch Cove.".explicitLaunch("Cove"))
        for (request in listOf("Open Cove then send it", "Do not open Cove", "What is Open Cove?",
            "Open Cove or Tide", "Open Cove in private", "Open Cove then delete all", "Open Cove?")) {
            assertNull(request, request.requestedLaunchLabel())
        }
        assertFalse("Open Field Notes".explicitLaunch("Notes"))
    }

    @Test fun aLocalTabRequiresAnExplicitLaunchWithoutOtherSteps() {
        assertEquals(AgentAction.Open("Field Notes", "Charts"),
            "Open Field Notes then show me the Charts".localOpen())
        assertEquals(AgentAction.Open("Bay", "Library"), "Launch Bay, then go to the Library tab".localOpen())
        assertEquals(AgentAction.Open("Tides", launchOnly = true), "Open Tides".localOpen())
        for (reference in listOf("Open it", "Open this", "Open that one", "打开它", "Open the second one",
            "Switch to the other app")) assertNull(reference, reference.localOpen())
        for (goal in listOf("Show me the Charts tab in Bay", "What if I open Bay then select Charts?",
            "Open Bay then show me Charts and save it", "Launch Bay then show me Delete", "Open Bay then select Login",
            "Open Bay then select the Charts or Maps", "Open Bay then show me Charts?", "Open Bay then search for Charts",
            "Open Bay then go to the Charts and start recording")) assertNull(goal, goal.localOpen())
    }

    @Test fun onlyAnExplicitFinalTabIsAUsableHint() {
        assertEquals("Charts", "Launch Bay, then show me the Charts tab".explicitTab("Bay"))
        assertEquals("summer albums", "Open Shops then go to summer albums".explicitTab("Shops"))
        assertEquals("Audio", "Show me the Audio tab in Podcasts.".explicitTab("Podcasts"))
        for (request in listOf("Open Bay then show me Charts and pay", "Select Charts tab in Photos",
            "Open Bay, then start recording", "Do not open Bay then select Charts", "Launch Bay then select Delete",
            "Open Bay then go to new arrivals", "Open Bay then go to Charts or Maps", "Open Bay then show me Charts?")) {
            assertNull(request, request.explicitTab("Bay"))
        }
    }
}
