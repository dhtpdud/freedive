package dev.freedive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplicitNavigationTest {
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
            "파도톡 삭제 앱 열어 줘", "파도톡 켜 줘 그리고 메시지 삭제해 줘")) {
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
