package dev.freedive

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock.elapsedRealtime
import android.os.SystemClock.uptimeMillis
import android.provider.AlarmClock
import androidx.core.net.toUri
import java.util.UUID

// Launcher labels are data. The command grammar used for manual shortcuts does not apply to them.
internal fun Context.agentDirectory() = AppDirectory(this) { label, pkg ->
    controlApp(pkg, packageName) && pipAllows(pkg) && label == label.trim() && label.isVisibleValue(80) && safeReplyText(label)
}

// Korean speakers often use a short or transliterated name instead of the launcher label.
private val spokenNames = mapOf(
    "카톡" to "카카오톡", "배민" to "배달의민족", "당근마켓" to "당근", "네이버" to "NAVER", "유튜브" to "YouTube",
    "유튜브 뮤직" to "YouTube Music", "크롬" to "Chrome", "구글" to "Google", "지메일" to "Gmail",
    "플레이스토어" to "Play 스토어", "플레이 스토어" to "Play 스토어", "인스타" to "Instagram", "인스타그램" to "Instagram",
    "페이스북" to "Facebook", "넷플릭스" to "Netflix", "스포티파이" to "Spotify", "틱톡" to "TikTok",
    "디스코드" to "Discord", "텔레그램" to "Telegram", "왓츠앱" to "WhatsApp"
)

internal fun String.isAppName(label: String) = equals(label, true) || spokenNames[this]?.equals(label, true) == true

internal fun String.mentionsSpokenName(label: String) =
    spokenNames.any { (spoken, name) -> name.equals(label, true) && mentions(spoken) }

// An exact label always wins over a spoken name.
internal fun List<LaunchableApp>.uniqueApp(label: String) = singleOrNull { it.label.equals(label, true) }
    ?: spokenNames[label]?.let { name -> singleOrNull { it.label.equals(name, true) } }

// A model can translate an app's name. Only the user's complete launch request can correct it.
internal fun List<LaunchableApp>.launchLabel(proposed: String, goal: String) =
    (uniqueApp(proposed) ?: goal.requestedLaunchLabel()?.let(::uniqueApp))?.label ?: proposed

// Use a handler only inside the selected package. Otherwise just open the app.
internal fun Context.appSearchIntent(app: LaunchableApp, query: String): Intent {
    val search = Intent(Intent.ACTION_SEARCH).setPackage(app.packageName).putExtra(SearchManager.QUERY, query)
    val handler = packageManager.resolveActivity(search, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
    return if (handler?.packageName == app.packageName && handler.exported &&
        handler.applicationInfo?.enabled == true && handler.permission.isNullOrEmpty()) {
        search.setClassName(handler.packageName, handler.name)
    } else Intent.makeMainActivity(ComponentName(app.packageName, app.className))
}

internal fun Context.timerIntent(timer: Command.Timer): Intent? {
    val intent = Intent(AlarmClock.ACTION_SET_TIMER)
        .putExtra(AlarmClock.EXTRA_LENGTH, timer.seconds)
        .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val info = packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo ?: return null
    if (!info.enabled || !info.exported || !info.applicationInfo.enabled ||
        !controlApp(info.packageName, packageName) || !pipAllows(info.packageName) ||
        !info.permission.isNullOrEmpty() && info.permission != "com.android.alarm.permission.SET_ALARM") return null
    return intent.setClassName(info.packageName, info.name)
}

internal class AgentLaunch(
    val label: String,
    val packageName: String,
    val decision: Decision,
    private val intent: Intent,
    val app: LaunchableApp? = null,
    val systemPage: Boolean = false,
    private val handler: AndroidHandler? = null,
    private val resolvedRole: Boolean = false
) {
    val nativeSearch get() = intent.action == Intent.ACTION_SEARCH || intent.action == Intent.ACTION_WEB_SEARCH

    fun usesLauncher(entry: LaunchableApp) = resolvedRole && app == entry && intent.action == Intent.ACTION_MAIN &&
        intent.component == ComponentName(entry.packageName, entry.className)

    private fun sameHandler(context: Context, installed: List<LaunchableApp>): Boolean {
        if (systemPage) {
            val page = context.settingsIntent(intent.action ?: return false) ?: return false
            return intent.filterEquals(page)
        }
        val current = context.defaultLaunch(handler ?: return true, installed, "") ?: return false
        return intent.filterEquals(current.intent) && (!resolvedRole || current.resolvedRole)
    }

    // Revalidate the installed component, even when opening an app's search activity.
    fun checkedIntent(context: Context): Intent? = try {
        val installed = if (app == null) emptyList() else context.agentDirectory().entries()
        if (!context.pipAllows(packageName) || app != null && installed.uniqueApp(app.label) != app) null
        else if (!sameHandler(context, installed)) null
        else intent.takeIf {
            val info = context.packageManager.resolveActivity(it, 0)?.activityInfo
            // Resolution checks runtime overrides. ActivityInfo.enabled is the manifest default.
            info != null && info.applicationInfo?.enabled == true && info.exported && info.permission.isNullOrEmpty() &&
                info.packageName == packageName && it.component == ComponentName(info.packageName, info.name)
        }?.let { Intent(it) }?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // Android ignores query extras when matching a previous task.
            if (nativeSearch) identifier = UUID.randomUUID().toString()
        }
    } catch (_: RuntimeException) {
        null
    }
}

internal fun Context.settingsIntent(action: String): Intent? {
    if (action.isBlank()) return null
    val intent = Intent(action)
    val flags = PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY
    val info = packageManager.resolveActivity(intent, flags)?.activityInfo ?: return null
    if (!info.exported || info.applicationInfo?.enabled != true || info.packageName == "android" || !info.permission.isNullOrEmpty()) return null
    // NEW_TASK alone can restore a different page on top of the requested one.
    return intent.setClassName(info.packageName, info.name).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
}

internal fun Context.isSettingsName(label: String) = SettingsPage.GENERAL.let {
    label.equals(getString(it.label), true) || label.equals(it.tool, true)
}

private fun Context.systemLaunch(
    goal: String, page: SettingsPage, progress: AgentProgress, quickHandoff: Boolean = false
): AgentLaunch? {
    val intent = settingsIntent(page.action) ?: return null
    val name = getString(page.label)
    val request = controlLiteral.replace(goal, " ")
    val tool = page.tool.replace('_', ' ')
    val named = listOf(name, tool, "$name ${getString(SettingsPage.GENERAL.label)}", "$tool settings").any {
        request.supplies(it) && progress.openDecision(it) == Decision.DIRECT
    }
    val suggested = quickHandoff && progress.settingsQuestion && SettingsPage.entries.none {
        it != page && it != SettingsPage.GENERAL &&
            (request.supplies(getString(it.label)) || request.supplies(it.tool.replace('_', ' ')))
    }
    val decision = if (named || suggested) Decision.DIRECT else Decision.REVIEW
    return AgentLaunch(name, checkNotNull(intent.component).packageName, decision, intent, systemPage = true)
}

internal fun Context.agentLaunch(
    goal: String, action: AgentAction.Launch, apps: List<LaunchableApp>, searchDecision: Decision?,
    quickHandoff: Boolean = false, progress: AgentProgress = AgentProgress(goal)
): AgentLaunch? {
    val intent: Intent
    val decision: Decision
    val label: String
    var app: LaunchableApp? = null
    when (action) {
        is AgentAction.Settings -> return systemLaunch(goal, action.page, progress, quickHandoff)
        is AgentAction.Open -> {
            if (isSettingsName(action.app)) return systemLaunch(goal, SettingsPage.GENERAL, progress)
            app = apps.uniqueApp(action.app) ?: return null
            label = app.label
            intent = Intent.makeMainActivity(ComponentName(app.packageName, app.className))
            decision = progress.openDecision(label, apps.map { it.label })
            if (decision == Decision.REVIEW && action.target == null && !action.launchOnly) {
                // A model may name the launcher when the user named its Android role.
                AndroidHandler.entries.asSequence().filter { it.isNamedIn(goal) }
                    .mapNotNull { defaultLaunch(it, apps, goal, progress = progress) }
                    .singleOrNull { it.decision == Decision.DIRECT && it.usesLauncher(app) }
                    ?.let { return it }
            }
        }
        is AgentAction.AppSearch -> {
            if (searchDecision != Decision.DIRECT) return null
            app = apps.uniqueApp(action.app) ?: return null
            if (!goal.supplies(app.label) || !goal.supplies(action.query) || privateControl(action.query)) return null
            label = app.label
            intent = appSearchIntent(app, action.query)
            decision = if (intent.action == Intent.ACTION_SEARCH) progress.queryDecision(action.query) else Decision.DIRECT
        }
        is AgentAction.Search -> {
            decision = searchDecision?.takeIf { it == Decision.DIRECT || it == Decision.REVIEW } ?: return null
            label = action.request.site.label
            intent = if (action.browser) {
                val handler = Intent(Intent.ACTION_VIEW, "https://".toUri()).addCategory(Intent.CATEGORY_BROWSABLE)
                    .resolveActivity(packageManager) ?: return null
                if (!controlApp(handler.packageName, packageName)) return null
                action.request.browserIntent().setPackage(handler.packageName)
            } else action.request.intent(this)
        }
        is AgentAction.DefaultApp -> return defaultLaunch(action.handler, apps, goal,
            verifyRoleName = action.launchOnly && quickHandoff, progress = progress)
    }
    val component = intent.resolveActivity(packageManager) ?: return null
    if (!controlApp(component.packageName, packageName) || app != null && component.packageName != app.packageName) return null
    intent.component = component
    return AgentLaunch(label, component.packageName, decision, intent, app)
}

private const val SEARCH_LOAD_MS = 2_400L

internal class PendingLaunch(val launch: AgentLaunch, val action: AgentAction.Launch, val since: Long) {
    var search = when (action) {
        is AgentAction.Search -> PendingSearch(launch.packageName, action.request.query, action.request,
            resultsOnly = action.resultsOnly)
        is AgentAction.AppSearch -> PendingSearch(launch.packageName, action.query,
            input = if (launch.nativeSearch) PendingSearch.Input.INTENT else PendingSearch.Input.MISSING,
            resultsOnly = action.resultsOnly)
        else -> null
    }
    var firstWindowAt: Long? = null
    private var hiddenWindow: Int? = null
    private var hiddenSince = 0L
    private var announced = false
    private var lastWindow: ControlTree.LaunchWindow? = null
    private var unchangedSince = 0L

    fun stableFor(window: ControlTree.LaunchWindow): Long {
        if (window != lastWindow) {
            lastWindow = window
            unchangedSince = uptimeMillis()
        }
        return uptimeMillis() - unchangedSince
    }

    enum class Interruption { HINT, HANDOFF }

    // A first-run dialog and a cold start can both have a window without a readable root.
    fun interruption(window: ControlTree.LaunchWindow, now: Long = elapsedRealtime()): Interruption? {
        val id = window.inaccessible
        if (hiddenWindow != id) {
            hiddenWindow = id
            hiddenSince = now
        }
        if (id == null) return null
        val elapsed = now - hiddenSince
        val starting = firstWindowAt == null && window.waitingForRoot
        if (elapsed >= if (starting) SETTLE_MS else 1000L) return Interruption.HANDOFF
        if (!starting || announced || elapsed < 500L) return null
        announced = true
        return Interruption.HINT
    }

    private val pendingQuery get() = search?.takeUnless { it.input == PendingSearch.Input.MISSING }
    val rootTimeout get() = if (pendingQuery == null) 1200L else SEARCH_LOAD_MS

    val summary get() = when (action) {
        is AgentAction.Search -> "search ${action.request.site} for ${action.request.query}"
        is AgentAction.AppSearch -> if (launch.nativeSearch) "search ${launch.label} for ${action.query}"
            else "opened ${launch.label} without submitting a query, use the app's search controls"
        else -> "open ${launch.label}"
    }

    data class Sample(val delay: Long, val onChange: Boolean = true)

    fun nextSample(
        goal: String, quick: Boolean, screen: AgentScreen, previous: ControlScreen?, elapsed: Long
    ): Sample? {
        val query = pendingQuery
        if (query != null && elapsed < SEARCH_LOAD_MS) {
            search = query.observe(screen)
            if (!query.verifiedOn(screen)) return Sample(240)
            if (query.resultsOnly) return null
        }
        val open = action as? AgentAction.Open
        if (quick && open?.target != null && elapsed < SETTLE_MS) {
            val step = screen.namedTarget(goal, open.target, open.pointOnly)
            if (step != null) {
                if (step is AgentAction.Point && elapsed < 750 && screen.hasLoadingTabs(open.target)) return Sample(85)
                if (screen.settledLaunchTarget(previous, goal, open, step)) return null
                return Sample(55)
            }
        }
        val budget = if (query == null) SETTLE_MS else SEARCH_LOAD_MS
        if (elapsed < budget && screen.source != previous) {
            return Sample(if (query == null) 85 else 140, onChange = false)
        }
        if (query == null && elapsed < 750 && screen.hasLoadingTabs(open?.target)) return Sample(120)
        return null
    }
}
