// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android

import io.airpilot.android.accessibility.UiElement
import io.airpilot.android.agent.*
import io.airpilot.android.service.needsAccessibilityEvent
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ActionReliabilityTest {
    private fun button(label: String) = UiElement(1, "button", label, 150, 100, 0, 0, 300, 200, true, false, false, false)

    @Test fun contentChangesOnlyWakeAnActiveSession() {
        val change = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        assertFalse(needsAccessibilityEvent(false, false, change))
        assertFalse(needsAccessibilityEvent(false, true, change))
        assertFalse(needsAccessibilityEvent(false, false, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED))
        assertTrue(needsAccessibilityEvent(true, false, change))
        assertTrue(needsAccessibilityEvent(false, true, AccessibilityEvent.TYPE_VIEW_CLICKED))
        for (folder in listOf("xml", "xml-v33")) {
            val xml = java.io.File("src/main/res/$folder/accessibility.xml").readText()
            assertTrue(xml.contains("typeWindowContentChanged"))
            assertTrue(xml.contains("android:notificationTimeout=\"100\""))
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun waitRequiresConsecutiveEvidenceAndStopsEarly() = runTest {
        var samples = 0
        val result = awaitStable {
            samples++
            if (samples == 2 || samples >= 12) "YouTube" else null
        }
        assertEquals("YouTube", result)
        assertEquals(13, samples)
        assertNull(awaitStable<String> { null })
        assertTrue(testScheduler.currentTime in 3950..4050)
    }

    @Test fun noOpWrongPackageAndWrongSubpageFail() {
        val state = UiState("com.android.settings", 7, listOf(button("Anzeige")), "com.android.settings.Settings")
        val display = AgentAction.OpenSettings("Anzeige")
        val tap = AgentAction.FindAndTap("Anzeige")
        assertFalse(state.proves(tap, state, null))
        assertFalse(state.proves(AgentAction.OpenApp("YouTube"), null, YouTubeHome.PACKAGE))
        assertFalse(state.proves(display, null, state.pkg))
        val page = state.copy(activity = "com.android.settings.Settings\$DisplaySettingsActivity")
        assertTrue(page.proves(display, state, state.pkg))
        assertTrue(page.proves(display, page, state.pkg))
        assertFalse(page.proves(AgentAction.OpenSettings("Akku"), state, state.pkg))
        val samsungBattery = UiState(
            "com.samsung.android.lool",
            9,
            listOf(button("Akku").copy(resourceId = "collapsing_appbar_title")),
            "com.samsung.android.sm.battery.ui.BatteryActivity",
        )
        assertTrue(samsungBattery.proves(AgentAction.OpenSettings("Akku"), state, "com.android.settings"))
        val deviceCare = samsungBattery.copy(activity = null,
            elements = listOf(button("Akku und Gerätewartung").copy(resourceId = "collapsing_appbar_title")))
        assertFalse(deviceCare.proves(AgentAction.OpenSettings("Akku"), state, "com.android.settings"))
        val ytState = UiState(YouTubeHome.PACKAGE, 11, listOf(button("Startseite")))
        assertTrue(ytState.proves(AgentAction.OpenApp("YouTube"), ytState, YouTubeHome.PACKAGE))
        assertTrue(state.copy(window = 8).proves(tap, state, null))
        assertTrue(state.copy(elements = listOf(button("100"))).proves(tap, state, null))
        assertFalse(state.copy(elements = emptyList()).proves(tap, state, null))
    }

    @Test fun resourceIdOutranksLabelsAndVoiceSearch() {
        val control = button("Suchfeld").copy(resourceId = "search_src_text")
        val list = listOf(button("Search"), button("Sprachsuche").copy(resourceId = "voice_search"), control)
        assertEquals(control, AppLauncher.findSearchControl(list))
        assertEquals(control, AppLauncher.findBestElement("Suchen", list))
        assertNull(AppLauncher.findSearchControl(listOf(list[1])))
    }

    @Test fun restoreHomeFromPlayerOrStaleTabBeforeSelectingAVideo() {
        val player = button("Videoplayer").copy(resourceId = "watch_player", right = 1080, top = 88, bottom = 696)
        val mini = player.copy(left = 480, right = 1056, top = 1764, bottom = 2088)
        val bottom = button("Startseite").copy(selected = true, centerY = 2140)
        val results = button("results").copy(resourceId = "results")
        val nodes = listOf(button("Startseite").copy(selected = true), bottom, results)
        assertTrue(YouTubeHome.expanded(nodes + player, 1080))
        assertFalse(YouTubeHome.expanded(nodes + mini, 1080))
        val timeline = "watch_while_time_bar_view"
        assertTrue(YouTubeHome.expanded(listOf(player.copy(resourceId = timeline)), 1080))
        assertTrue(YouTubeHome.expanded(listOf(player.copy(resourceId = "watch_list")), 1080))
        assertFalse(YouTubeHome.expanded(nodes + mini.copy(resourceId = timeline), 1080))
        assertEquals(bottom, YouTubeHome.homeTab(nodes, 2400))
        assertNull(YouTubeHome.homeTab(listOf(nodes.first()), 2400))
        assertFalse(YouTubeHome.isHome(listOf(bottom, mini)))
        assertTrue(YouTubeHome.isHome(nodes + mini))
        assertNull(YouTubeHome.firstCard(UiState(YouTubeHome.PACKAGE, 7, nodes + player), 7, 1080))
    }

    @Test fun homeCardSkipsShortsAndAdsAndRejectsSearchResults() {
        val home = button("Startseite").copy(selected = true)
        val card = button("Example video · 32 minutes").copy(role = "View", left = 0, right = 1080, top = 587, bottom = 1554, centerX = 540, centerY = 1070)
        val shorts = card.copy(right = 540, centerX = 270, top = 50)
        val ad = card.copy(label = "Gesponsert", top = 0, bottom = 580, centerY = 290)
        val results = button("results").copy(resourceId = "results")
        val feed = listOf(home, results, card.copy(top = 1600, bottom = 2150), shorts, ad, card)
        val state = UiState(YouTubeHome.PACKAGE, 7, feed)
        val scrolled = state.copy(elements = listOf(button("results").copy(resourceId = "results"), card))
        assertEquals(card.copy(id = 0), YouTubeHome.firstCard(state, 7, 1080))
        assertEquals(card.copy(id = 0), YouTubeHome.firstCard(scrolled, 7, 1080))
        assertNull(YouTubeHome.firstCard(scrolled, 8, 1080))
        assertNull(YouTubeHome.firstCard(scrolled.copy(pkg = "other"), 7, 1080))
        assertNull(YouTubeHome.firstCard(state.copy(elements = feed + button("first video").copy(resourceId = "search_query")), 7, 1080))
        assertNull(YouTubeHome.firstCard(state.copy(elements = listOf(home, results, shorts, ad)), 7, 1080))
        val virtual = card.copy(label = "Learn German | German Podcast | Ep 263", resourceId = "virtual_row")
        val virtualFeed = state.copy(elements = listOf(home, results, virtual, button("In Playlist speichern").copy(centerY = 1420)))
        assertEquals(virtual.label, YouTubeHome.firstCard(virtualFeed, 7, 1080)?.label)
        assertNull(YouTubeHome.firstCard(state.copy(elements = listOf(home, results, card.copy(clickable = false))), 7, 1080))
        val badge = button("Gesponsert").copy(top = 690, bottom = 890, centerY = 790)
        assertNull(YouTubeHome.firstCard(virtualFeed.copy(elements = virtualFeed.elements + badge), 7, 1080))
    }

    @Test fun playbackWithoutStablePlayingIsNotSuccess() = runTest {
        val states = listOf(6, 3, 2, 2)
        var i = 0
        assertNull(awaitStable(1200, 300) { YouTubeHome.playing(states.getOrNull(i++)) })
        assertEquals(3, awaitStable(1200, 300) { YouTubeHome.playing(3) })
        assertNull(YouTubeHome.playing(null))
        assertTrue(YouTubeHome.repeatTap(AgentAction.TapElement(3), 400))
        assertTrue(YouTubeHome.repeatTap(AgentAction.DeviceShortcut("media_control", "play_pause"), 7_100))
        assertFalse(YouTubeHome.repeatTap(AgentAction.OpenSettings("Anzeige"), 100))
        assertFalse(YouTubeHome.repeatTap(AgentAction.TapElement(3), 12_001))
    }

    @Test fun germanSearchIsNotLanguageDependent() {
        for (label in listOf("Suchen", "Suche", "بحث", "Search")) {
            val nodes = listOf(button(label))
            assertEquals(nodes.first(), AppLauncher.findSearchControl(nodes))
            assertEquals(nodes.first(), AppLauncher.findBestElement("بحث", nodes))
        }
    }

    @Test fun samsungSettingsAndApps() {
        for (label in listOf("Anzeige", "Helligkeit", "الشاشة", "Display")) {
            assertEquals("android.settings.DISPLAY_SETTINGS", AppLauncher.resolveSettingsAction(label))
        }
        for (label in listOf("Akku", "Batterie", "Akku und Gerätewartung", "البطارية", "battery")) {
            assertEquals("android.intent.action.POWER_USAGE_SUMMARY", AppLauncher.resolveSettingsAction(label))
        }
        assertEquals("android.settings.WIFI_SETTINGS", AppLauncher.resolveSettingsAction("WLAN"))
        assertEquals("android.settings.SOUND_SETTINGS", AppLauncher.resolveSettingsAction("Lautstärke"))
        assertTrue("com.android.settings" in AppLauncher.resolveFastPackages("Einstellungen"))
        assertTrue("com.sec.android.app.popupcalculator" in AppLauncher.resolveFastPackages("Rechner"))
        assertNull(AppLauncher.matchBestApp("ZerobyteQ404", listOf(AppLauncher.InstalledApp("Rechner", "com.sec.android.app.popupcalculator"))))
    }

    @Test fun firstVideoIsNotASearch() {
        for (utterance in listOf("افتح يوتيوب وشغّل أول فيديو", "شغل أول فيديو على اليوتيوب", "Open YouTube and play the first video")) {
            assertEquals("play_first_youtube_video", InstantCommands.match(utterance)?.single()?.typeName)
        }
        assertEquals("play_first_youtube_video", ActionParser.parseToolCall("play_first_youtube_video", JSONObject())?.typeName)
        val search = AgentAction.SearchInApp("YouTube", "first video")
        assertEquals(AgentAction.PlayFirstYouTubeVideo, YouTubeHome.route(search, "افتح يوتيوب وشغل أول فيديو"))
        assertEquals(search, YouTubeHome.route(search, "Search YouTube for first video"))
        val batch = AgentAction.RunSteps(listOf(search))
        assertEquals(AgentAction.RunSteps(listOf(AgentAction.PlayFirstYouTubeVideo)), YouTubeHome.route(batch, "شغل أول فيديو على يوتيوب"))
        assertEquals(batch, YouTubeHome.route(batch, "ابحث عن first video"))
        val other = search.copy(app = "")
        assertEquals(other, YouTubeHome.route(other, ""))
        assertEquals(AgentAction.SearchInApp("YouTube", "first video"), InstantCommands.match("search youtube for first video")?.single())
        assertNull(InstantCommands.match("افتح يوتيوب وشغل أول فيديو وبعدين افتح الاعدادات"))
    }

    @Test fun promptRequiresEvidenceForTheFinalGoal() {
        val prompt = PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT
        for (rule in listOf("verified=true", "final goal", "PLAYING", "play_first_youtube_video", "one alternative", "شغلته")) {
            assertTrue(rule, prompt.contains(rule))
        }
    }
}
