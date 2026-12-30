// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.agent

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import io.airpilot.android.accessibility.UiElement
import io.airpilot.android.notifications.AirPilotNotificationListener
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal data class UiState(
    val pkg: String,
    val window: Int,
    val elements: List<UiElement>,
    val activity: String? = null,
) {
    fun changedFrom(before: UiState): Boolean = pkg != before.pkg ||
        window != before.window || (activity != null && before.activity != null && activity != before.activity) ||
        (elements.isNotEmpty() && elements != before.elements)

    fun proves(action: AgentAction, before: UiState?, expected: String?): Boolean {
        if (elements.isEmpty()) return false
        if (action is AgentAction.OpenSettings) {
            // A menu item on the main Settings screen is not proof of the subpage.
            // Samsung One UI redirects ACTION_POWER_USAGE_SUMMARY from com.android.settings to com.samsung.android.lool.
            val screen = activity.orEmpty().substringAfterLast('$')
            val title = elements.firstOrNull { it.resourceId in setOf("collapsing_appbar_title", "action_bar_title", "toolbar_title") }?.label
            return when (AppLauncher.resolveSettingsAction(action.section)) {
                Settings.ACTION_DISPLAY_SETTINGS -> pkg == "com.android.settings" &&
                    (screen.contains("DisplaySettings") || title in setOf("Anzeige", "Display", "الشاشة"))
                Intent.ACTION_POWER_USAGE_SUMMARY -> pkg in setOf("com.android.settings", "com.samsung.android.lool") &&
                    (screen.contains("PowerUsageSummary") || screen.contains("BatteryActivity") ||
                        title in setOf("Akku", "Battery", "البطارية"))
                else -> (expected == null || pkg == expected) &&
                    (before != null && changedFrom(before) || before == null && expected != null)
            }
        }
        if (expected != null && pkg != expected) return false
        if (action is AgentAction.OpenApp && expected != null) return true
        if ((before == null && expected == null) || (before != null && !changedFrom(before))) return false
        if (action is AgentAction.SearchInApp && expected == YouTubeHome.PACKAGE) {
            return elements.any { it.resourceId == "search_query" && it.label.trim().equals(action.query.trim(), true) }
        }
        return true
    }
}

// Require two consistent observations. Poll only while an action is pending, including on OEMs
// where accessibility events can arrive before the corresponding window and root become readable.
internal suspend fun <T : Any> awaitStable(timeoutMs: Long = 2_800, intervalMs: Long = 100, observe: () -> T?): T? =
    withTimeoutOrNull(timeoutMs) {
        var last = observe()
        var next: T?
        do {
            delay(intervalMs)
            next = observe()
            if (next != null && next == last) break
            last = next
        } while (true)
        next
    }

internal object YouTubeHome {
    const val PACKAGE = "com.google.android.youtube"
    private val first = Regex("(?:اول فيديو|الفيديو الاول|(?:the )?first video|(?:das )?erste[s]? video)")
    private val request = Regex(
        "(?:افتح (?:ال)?يوتيوب و ?شغل (?:لي )?(?:اول فيديو|الفيديو الاول)|" +
            "شغل (?:لي )?(?:اول فيديو|الفيديو الاول) علي (?:ال)?يوتيوب|" +
            "(?:open youtube and play (?:the )?first video|play (?:the )?first video on youtube))",
    )

    fun isFirstRequest(text: String) = request.matches(AppLauncher.normalizeText(text).replace("يو تيوب", "يوتيوب"))
    fun ordinal(query: String) = first.matches(AppLauncher.normalizeText(query))

    fun route(action: AgentAction, task: String): AgentAction {
        if (action is AgentAction.RunSteps) return action.copy(steps = action.steps.map { route(it, task) })
        if (action !is AgentAction.SearchInApp || !ordinal(action.query)) return action
        if (action.app.isBlank() && !isFirstRequest(task)) return action
        if (action.app.isNotBlank() && action.app != PACKAGE && PACKAGE !in AppLauncher.resolveFastPackages(action.app)) return action
        if (Regex("(?i)(search|ابحث|دور|suche)").containsMatchIn(task)) return action
        return AgentAction.PlayFirstYouTubeVideo
    }

    fun playing(state: Int?): Int? = state?.takeIf { it == PlaybackState.STATE_PLAYING }

    fun repeatTap(action: AgentAction, elapsedMs: Long): Boolean = elapsedMs in 0 until 12_000 &&
        (action is AgentAction.TapPoint || action is AgentAction.TapElement || action is AgentAction.FindAndTap ||
            action is AgentAction.PlayFirstYouTubeVideo || action is AgentAction.DeviceShortcut &&
            action.kind == "media_control" && action.value in setOf("play", "play_pause"))

    private val homeLabels = setOf("startseite", "home", "الرئيسية", "الصفحة الرئيسية")

    // Android's compressed accessibility tree omits watch_player but retains its timeline.
    private val playerIds = setOf("watch_player", "watch_while_time_bar_view", "watch_list")
    fun expanded(nodes: List<UiElement>, width: Int) = nodes.any {
        it.resourceId in playerIds && it.right - it.left >= width * .8
    }

    fun homeTab(nodes: List<UiElement>, height: Int) = nodes.firstOrNull {
        it.clickable && it.centerY > height * .8 && it.label.lowercase() in homeLabels
    }

    fun isHome(nodes: List<UiElement>): Boolean = nodes.any { it.resourceId == "results" } &&
        nodes.none { it.resourceId == "search_query" } && nodes.any { it.selected && it.label.lowercase() in homeLabels }

    private val videoMetadata = Regex("(?i)(views|aufrufe|مشاهد|minuten|minutes|دقائق|\\d+:\\d{2})")
    private val excluded = Regex("(?i)\\b(shorts|sponsored|gesponsert|anzeige|ad|إعلان|برعاية|playlist|wiedergabeliste)\\b")
    private val adBadge = Regex("(?i)(sponsored|gesponsert|anzeige|ad|إعلان|برعاية)")

    fun firstCard(state: UiState, homeWindow: Int, width: Int): UiElement? {
        val nodes = state.elements
        if (state.pkg != PACKAGE || state.window != homeWindow || expanded(nodes, width) ||
            nodes.any { it.resourceId == "search_query" || it.resourceId == "search_box" && it.editable } ||
            nodes.none { it.resourceId == "results" }
        ) return null
        return nodes.asSequence().filter {
            val w = it.right - it.left
            val h = it.bottom - it.top
            // YouTube exposes virtual clickable Views with the title in contentDescription.
            // A nearby "save to playlist" control is not the type of this card.
            it.clickable && w >= width * .85 && h in (w * .50).toInt()..(w * 1.12).toInt() &&
                (it.resourceId == "thumbnail" || videoMetadata.containsMatchIn(it.label) ||
                    (it.role == "View" && it.label.length >= 24 && h >= w * .68)) &&
                !excluded.containsMatchIn(it.label) &&
                nodes.none { child -> child.centerY in it.top..it.bottom && adBadge.matches(child.label.trim()) }
        }.minByOrNull { it.top }?.copy(id = 0) // Element numbers shift as preview controls appear.
    }

    fun playback(context: Context, pkg: String): Int? {
        val manager = context.getSystemService(MediaSessionManager::class.java) ?: return null
        val listener = ComponentName(context, AirPilotNotificationListener::class.java)
        return try {
            manager.getActiveSessions(listener).firstOrNull { it.packageName == pkg }?.playbackState?.state
                ?: PlaybackState.STATE_NONE
        } catch (_: SecurityException) {
            null // No notification access. Never infer playback from a tap or an audio focus change.
        }
    }
}
