package dev.freedive

private fun ControlTarget.matchesControl(name: String) =
    label.equals(name, true) && (actionable || editor || selected && node.navigationRole())

// The model specifies whether to point or select. Bind only one visible target.
internal fun AgentScreen.namedTarget(goal: String, expected: String, point: Boolean = false): AgentAction? {
    if (source.requiresPerson() || !validAgentGoal(goal) || requestedLabel(expected) == null || app == "Current app") return null
    if (!goal.supplies(app) || !goal.supplies(expected)) return null
    // Count controls beyond the model's row limit too. A caption is not another button.
    val target = source.targets.singleOrNull { it.matchesControl(expected) } ?: return null
    if (!target.available || target.editor || target.right <= target.left || target.bottom <= target.top ||
        !target.clickable && !target.selected) return null
    val row = items.singleOrNull { it.target == target && it.label == target.label } ?: return null
    if (point) return AgentAction.Point(row.id)
    if (!source.tabGroupContains(target)) return null
    if (target.clickable && row.tapDecision(goal, screen = source) != Decision.DIRECT) return null
    return AgentAction.Tap(row.id, finishOnSelection = true)
}

// Suggest only a row ID. The model must still choose the operation.
internal fun AgentScreen.possibleTab(goal: String): Int? {
    if (app.isBlank() || !goal.supplies(app)) return null
    val request = goal.replace(app, " ", ignoreCase = true)
    val tab = source.targets.singleOrNull {
        it.node.navigationRole() && !it.label.equals(app, true) && request.supplies(it.label)
    } ?: return null
    if (tab.selected || !tab.label.safeActionLabel()) return null
    return (namedTarget(goal, tab.label) as? AgentAction.Tap)?.id
}

// A non-clickable heading may repeat a selected tab's name.
internal fun AgentScreen.settledLaunchTarget(
    previous: ControlScreen?, goal: String, open: AgentAction.Open, step: AgentAction
): Boolean {
    val id = when (step) {
        is AgentAction.Tap -> step.id
        is AgentAction.Point -> step.id
        else -> return false
    }
    val expected = open.target ?: return false
    val row = item(id) ?: return false
    val prior = previous?.let(::refreshed) ?: return false
    return previous.canRefresh(source) && prior.sameRows(this) && prior.item(id) == row &&
        prior.namedTarget(goal, expected, open.pointOnly) == step
}

// A launch animation can clip a neighboring tab. A pointer still needs the exact same node.
internal fun AgentScreen.repositionPoint(fresh: ControlScreen?, row: AgentItem, goal: String): AgentScreen? {
    if (fresh == null || !source.canRefresh(fresh) || source.windowBounds != fresh.windowBounds ||
        !row.target.node.navigationRole() || namedTarget(goal, row.label, true) != AgentAction.Point(row.id) ||
        item(row.id) != row || source.targets.size != fresh.targets.size) return null
    for (i in source.targets.indices) {
        val old = source.targets[i]
        val now = fresh.targets[i]
        if (old.available != now.available && (!old.node.navigationRole() || old == row.target)) return null
        if (old.copy(left = now.left, right = now.right, top = now.top, bottom = now.bottom,
                available = now.available) != now) return null
    }
    val screen = refreshed(fresh)
    val point = screen.namedTarget(goal, row.label, true) as? AgentAction.Point ?: return null
    return screen.takeIf { screen.item(point.id)?.target?.node == row.target.node }
}

internal fun AgentScreen.hasLoadingTabs(expected: String? = null): Boolean {
    val tabs = source.targets.filter { it.node.navigationRole() }
    return (expected == null || tabs.any { it.label.equals(expected, true) }) && tabs.any { !it.available }
}

internal fun AgentScreen.sameNamedSelection(before: AgentScreen, goal: String, name: String): Boolean {
    if (!before.source.canRefresh(source)) return false
    fun AgentScreen.selectedTab(): ControlTarget? {
        val action = namedTarget(goal, name) as? AgentAction.Tap ?: return null
        return item(action.id)?.target?.takeIf { it.selected }
    }
    val selected = before.selectedTab() ?: return false
    return selectedTab()?.node == selected.node
}

// A launch can finish resizing the same nodes as a time label blinks.
internal fun ControlScreen.tabBlink(fresh: ControlScreen, allowLayout: Boolean = true): Boolean {
    if (hiddenReadout(fresh) || fresh.hiddenReadout(this)) return true
    if (!allowLayout || targets.size != fresh.targets.size) return false
    val aligned = copy(targets = targets.mapIndexed { i, old ->
        val now = fresh.targets[i]
        old.copy(left = now.left, top = now.top, right = now.right, bottom = now.bottom)
    })
    return aligned.hiddenReadout(fresh) || fresh.hiddenReadout(aligned)
}

internal fun AgentScreen.tabAfterBlink(
    fresh: ControlScreen?, row: AgentItem, goal: String, allowLayout: Boolean = true, elapsed: Long = 0
): AgentScreen? {
    if (fresh == null || !source.canRefresh(fresh) || source.editorSizes.isNotEmpty() ||
        !source.tabGroupContains(row.target, requireCollection = true) ||
        !(source.tabBlink(fresh, allowLayout) || source.separateTick(fresh, row.target, elapsed))) return null
    fun AgentScreen.tab(): AgentItem? {
        val tap = namedTarget(goal, row.label) as? AgentAction.Tap ?: return null
        return item(tap.id)
    }
    if (tab() != row) return null
    return refreshed(fresh).takeIf { it.tab()?.target?.node == row.target.node }
}

// A resource name alone cannot turn an ordinary button into a tab.
internal fun ControlScreen.tabGroupContains(target: ControlTarget, requireCollection: Boolean = false): Boolean {
    val type = target.node.className ?: return false
    if (!type.endsWith("TabView") && type !in setOf("android.widget.FrameLayout", "android.widget.LinearLayout",
            "android.view.View")) return false
    val parent = target.node.path.substringBeforeLast('.', "")
    if (parent.isEmpty()) return false
    val tabs = targets.filter {
        it.node.className == type && it.node.path.substringBeforeLast('.', "") == parent && it.node.navigationRole()
    }
    if (requireCollection) {
        val group = tabRows.singleOrNull { target.node in it } ?: return false
        if (group.filter { it.className != null }.toSet() != tabs.map { it.node }.toSet() ||
            targets.singleOrNull { it.matchesControl(target.label) } != target) return false
    }
    return target in tabs && tabs.size >= 2 && tabs.count { it.selected } == 1 && tabs.all {
        it.available && (it.clickable || it.selected) && !it.editor && it.checked == null &&
            !it.scrollable && !it.longClickable && !it.draggable && it.label.isNotBlank()
    }
}

private val directOpen = Regex(
    """(?:please +)?(?:open|launch|bring up|pull up|switch to) +(.+?)[.!]?|请?(?:打开|启动) *(.+?)[。！]?|""" +
        """(?:(?:아니|그냥|이제|빨리),? +)*(.+?)(?: 앱을?)? *(?:좀 *)?(?:열어|켜|실행해|띄워) *""" +
        """(?:줘|줘요|주세요|줄래|줄래요|봐|봐요|보세요|보라고|달라고)[.!?]?""",
    RegexOption.IGNORE_CASE
)
private val relativeName = Regex(
    """it|this|that|(?:this|that|the other|the previous|the same) (?:one|app|button)|它|这个|那个|另一个应用|""" +
        """[그이저](?:거|것|걸|게)?(?: 앱)?|다른 (?:거|것|앱)""",
    RegexOption.IGNORE_CASE
)

internal fun String.isRelativeName() = relativeName.matches(this)

private val pointRequest = Regex(
    """(?:(?:can|could|would) you )?(?:please )?(?:where is|point (?:at|to)|highlight) (?:the )?(.+)""",
    RegexOption.IGNORE_CASE
)

internal fun String.pointedLabel(): String? {
    val label = pointRequest.matchEntire(this)?.groupValues?.get(1)?.trim('"', '“', '”') ?: return null
    return requestedLabel(label)?.takeUnless(relativeName::matches)
}

// Match the entire command. A partial name, a question or another instruction must go to the model.
internal fun String.requestedLaunchLabel(): String? {
    val match = directOpen.matchEntire(this) ?: return null
    val label = match.groupValues.drop(1).first { it.isNotEmpty() }.withoutObjectMarker()
    return label.takeIf { validAppName(it) && !relativeName.matches(it) && itemPosition() == null }
}

// Korean marks an object with 을 after a final consonant and 를 after a vowel. A name like 마을 keeps its ending.
private fun String.withoutObjectMarker(): String {
    val before = getOrNull(length - 2) ?: return this
    val closed = if (before in '가'..'힣') (before - '가') % 28 != 0 else null
    return if (endsWith('을') && closed != false || endsWith('를') && closed != true) dropLast(1) else this
}

internal fun String.explicitLaunch(app: String) = requestedLaunchLabel()?.equals(app, true) == true

private val correctionStart = Regex("""^actually,? +""", RegexOption.IGNORE_CASE)
private val correctionEnd = Regex(""" +instead[.!?]?$""", RegexOption.IGNORE_CASE)

// Match the whole request with the same language rules as the phone tools.
internal fun String.launchDestination(): Destination? {
    val request = replaceFirst(correctionStart, "").replaceFirst(correctionEnd, "")
    return englishDestination(request.lowercase())
        ?: (multilingualCommand(request) as? Command.Launch)?.destination as? Destination
}

private val tabInstruction = Regex(
    """(?:please +)?(?:open|launch|bring up|pull up) +(.+?)(?:,? (?:and then|and|then) |, )(?:show(?: me)?|display|view|go to|switch to|select|open) (?:the )?(.+?)(?: tab)?[.!]?""",
    RegexOption.IGNORE_CASE
)
private val inApp = Regex(
    """(?:(?:could|can|would) you )?(?:please +)?(?:show(?: me)?|display|view|select|open|go to|(?:take|bring) me to|""" +
        """(?:I want|I need|I'd like|I’d like) to (?:see|view|open)) (?:the )?(.+?)( tab)? (?:in|inside|within) (.+?)[.!?]?""",
    RegexOption.IGNORE_CASE
)
private val appFirst = Regex(
    """(?:(?:could|can|would) you )?(?:please +)?(?:switch (.+?) to (?:the )?(.+?)(?: tab)?|""" +
        """(?:open|launch|start) (.+?) (?:on|at) (?:the )?(.+?) tab)[.!?]?""",
    RegexOption.IGNORE_CASE
)

internal data class VisitTarget(val app: String, val name: String, val tab: Boolean)

internal fun String.visitTarget(): VisitTarget? {
    inApp.matchEntire(this)?.let { match ->
        val (item, tab, app) = match.destructured
        return VisitTarget(app, item.trim('"', '“', '”'), tab.isNotEmpty())
    }
    val match = appFirst.matchEntire(this) ?: return null
    val (app, tab) = match.groupValues.drop(1).filter(String::isNotEmpty)
    if (!validAppName(app) || !validAppName(tab) || !tab.safeActionLabel() || requestedLabel(tab) == null) return null
    return VisitTarget(app, tab, true)
}

// The launch is explicit. A second action still needs its own current row and preview.
internal fun String.localOpen(): AgentAction.Open? {
    requestedLaunchLabel()?.let { return AgentAction.Open(it, launchOnly = true) }
    val request = tabInstruction.matchEntire(this) ?: return null
    val name = request.groupValues[1]
    val tab = request.groupValues[2]
    if (!validAppName(name) || relativeName.matches(name) || !validAppName(tab) || relativeName.matches(tab) || !tab.safeActionLabel() ||
        requestedLabel(tab) == null || needsMoreThanSelection()) return null
    return AgentAction.Open(name, target = tab)
}

// This is only a hint. Android still has to find a unique member of a real tab group.
internal fun String.explicitTab(app: String): String? {
    val forward = tabInstruction.matchEntire(this)
    val label = if (forward != null) {
        if (!forward.groupValues[1].equals(app, true)) return null
        forward.groupValues[2]
    } else visitTarget()?.takeIf { it.tab && it.app.equals(app, true) }?.name ?: return null
    return label.takeIf { validAppName(it) && it.safeActionLabel() }
}

internal data class RequestedScroll(val direction: ScrollDirection, val label: String? = null, val count: Int = 1)

private val scrollTo = Regex(
    """((?:(?:please|can you|could you) )?scroll(?: (?:up|down|left|right))?) (?:to|until(?: you (?:can )?see)?) (.+)""",
    RegexOption.IGNORE_CASE
)
private val missingDestination = Regex("""\bscroll\b.*\b(?:until|to)(?: you (?:can )?see)?[.?!]?$""", RegexOption.IGNORE_CASE)

// Use the same translated directions, counts and literal labels as the command panel.
internal fun String.requestedControls(): List<ControlStep>? {
    val command = scrollTo.matchEntire(this)?.destructured?.let { (scroll, label) -> "$scroll until $label" } ?: this
    return controlSteps(command)
}

internal fun List<ControlStep>.requestedScroll(): RequestedScroll? = when (val first = firstOrNull()) {
    is ControlStep.ScrollUntil -> RequestedScroll(first.direction, first.label).takeIf { size == 1 }
    is ControlStep.Scroll -> RequestedScroll(first.direction, count = size).takeIf { all { it == first } }
    else -> null
}

// Compare only against the current clause, before preview and again before recording progress.
internal fun String.acceptsMovement(page: AgentScreen, action: AgentAction): Boolean {
    val direction: ScrollDirection
    val selected: AgentItem?
    when (action) {
        is AgentAction.Swipe -> {
            if (!mentions("swipe")) return !mentions("scroll")
            direction = action.direction
            selected = action.id?.let(page::item)
        }
        is AgentAction.Scroll -> {
            if (!mentions("scroll")) return !mentions("swipe")
            direction = action.direction
            selected = page.scrollItem(action)
        }
        else -> return true
    }
    val words = controlLiteral.replace(this, " ")
    if (missingDestination.containsMatchIn(words)) return false
    if (ScrollDirection.entries.any { it != direction && words.mentions(it.name) }) return false
    // "Scroll to X" names a destination. "Scroll in X" names the surface that can move.
    val scope = (motionScope.find(this) ?: surfaceFirst.find(this))?.groupValues?.get(1) ?: return true
    if (scope.equals(page.app, true) || scope.equals("screen", true)) {
        if (action is AgentAction.Swipe) return true
        val only = page.source.targets.singleOrNull { direction in it.scrollActions } ?: return false
        return selected?.target == only
    }
    // Disambiguate across lists and their children before accepting a shorter spoken alias.
    if (controlLiteral.containsMatchIn(scope) && !controlLiteral.matches(scope)) return false
    val named = page.source.targets.filter { it.label.isNotBlank() }.namedControl(scope) ?: return false
    val surface = if (action is AgentAction.Scroll) page.paneAt(named, direction) else named
    return surface != null && selected?.target == surface
}

private val motionScope = Regex(
    """\b(?:scroll|swipe)\b.*?\b(?:in|inside|within|on|across|over)\s+(.+?)[.!?]?$""",
    RegexOption.IGNORE_CASE
)
private val surfaceFirst = Regex("""\b(?:scroll|swipe)\s+(.+?)\s+(?:up|down|left|right)[.!?]?$""", RegexOption.IGNORE_CASE)

private val pressControl = Regex("""(\b(?:long[ -]press|press and hold|hold)\b|长按)|\b(?:tap|press|click)\b|点击|点按|轻点""", RegexOption.IGNORE_CASE)
private val spokenPrefix = Regex("""^(?:on )?(?:the )?""", RegexOption.IGNORE_CASE)
private val spokenSuffix = Regex(""" (?:button|control|tab|list|panel)$""", RegexOption.IGNORE_CASE)
private val spokenCourtesy = Regex(""" +please$""", RegexOption.IGNORE_CASE)

internal fun String.requestedPress(): ControlStep.Tap? {
    val words = controlLiteral.replace(this) { " ".repeat(it.value.length) }
    val command = pressControl.find(words) ?: return null
    val label = substring(command.range.last + 1).trim().trimEnd('.', '!', '?', '。')
    return ControlStep.Tap(label, hold = command.groups[1] != null)
}

// A quoted name must match exactly. Try the complete name before removing spoken wrappers.
private fun List<ControlTarget>.namedControl(name: String): ControlTarget? {
    val quoted = controlLiteral.findAll(name).toList()
    if (quoted.isNotEmpty()) {
        val literal = quoted.singleOrNull()?.value?.drop(1)?.dropLast(1) ?: return null
        return singleOrNull { it.label.equals(literal, true) }
    }
    val exact = filter { it.label.equals(name, true) }
    if (exact.isNotEmpty()) return exact.singleOrNull()
    val subject = name.replaceFirst(spokenCourtesy, "")
    val direct = filter { it.label.equals(subject, true) }
    if (direct.isNotEmpty()) return direct.singleOrNull()
    val label = subject.replaceFirst(spokenPrefix, "").replaceFirst(spokenSuffix, "")
    return singleOrNull { it.label.equals(label, true) }
}

internal fun AgentScreen.matchesRequestedControl(name: String, target: ControlTarget) =
    source.targets.filter { !it.editor && (it.clickable || it.longClickable) && it.label.isNotBlank() }
        .namedControl(name) == target

internal fun AgentScreen.matchesOperation(text: String, target: ControlTarget, operation: String): Boolean {
    val buttons = source.targets.filter { !it.editor && it.clickable && it.operation() == operation }
    val subject = text.requestedSubject()?.replaceFirst(spokenPrefix, "")
        ?: return buttons.singleOrNull() == target
    val named = buttons.filter { it.label.operationSubject()?.replaceFirst(spokenPrefix, "").equals(subject, true) }
    if (named.isNotEmpty()) return named.singleOrNull() == target
    // A plain Start needs evidence of what will start. A different subject can never substitute.
    return buttons.singleOrNull() == target && target.label.operationSubject() == null &&
        (app.equals(subject, true) || evidence(subject))
}
