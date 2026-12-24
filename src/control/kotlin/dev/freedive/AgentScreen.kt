package dev.freedive

internal const val AGENT_MAX_ITEMS = 64

internal data class AgentScreen(
    val source: ControlScreen,
    val app: String,
    val items: List<AgentItem>,
    val icons: List<AgentItem> = emptyList(),
    private val complete: List<AgentItem>? = null,
    private val priority: Set<String> = emptySet(),
    val group: Int? = null
) {
    // Only items and icons have IDs the planner may use. Check ambiguity against every visible row.
    val allRows get() = complete ?: items
    fun refreshed(fresh: ControlScreen): AgentScreen {
        val overview = fresh.project(app, priority)
        return group?.takeIf { source.stillMatches(fresh) }?.let(overview::inGroup) ?: overview
    }

    fun sameBranch(fresh: ControlScreen): AgentScreen? {
        val overview = fresh.project(app, priority)
        return if (group == null) overview else overview.inGroup(group)
    }

    fun item(id: Int): AgentItem? = items.getOrNull(id - 1)?.takeIf { it.id == id }

    // Supplemental IDs never participate in text evidence or label-only tools.
    fun button(id: Int): AgentItem? = item(id) ?: icons.singleOrNull { it.id == id }

    // An unfamiliar quoted request can propose one named button or one reviewed search.
    fun literalControl(label: String): AgentItem? {
        if (source.requiresPerson()) return null
        if (source.targets.none { it.label.equals(label, true) }) {
            val field = source.targets.singleOrNull { it.editor && it.isSearchControl() } ?: return null
            if (!field.available || !field.editable || field.caption != null || field.hasDetails ||
                !validWebQuery(label)) return null
            return items.singleOrNull { it.target == field }
        }
        val target = source.targets.singleOrNull { it.label.equals(label, true) } ?: return null
        if (target.label != label || !target.clickable || !target.available || target.editor || target.checkable ||
            target.caption != null || target.hasDetails || target.clickAction != null || target.mediaDescription != null)
            return null
        return items.singleOrNull {
            it.target == target && it.label == label && it.tapDecision(label, screen = source) == Decision.DIRECT
        }
    }

    // The overview and group details use different IDs for the same native row.
    fun originalId(id: Int): Int {
        if (complete == null) return id
        val target = item(id)?.target ?: return id
        return complete.firstOrNull { it.target == target }?.id ?: id
    }

    fun withIcons(): AgentScreen {
        if (items.size >= AGENT_MAX_ITEMS) return this
        val candidates = source.visualTargets().take(AGENT_MAX_ITEMS - items.size)
        return if (candidates.isEmpty()) this else copy(icons = candidates.mapIndexed { index, target ->
            AgentItem(items.size + index + 1, "", target)
        })
    }

    fun scrollItem(action: AgentAction.Scroll) = action.id?.let(::item) ?: if (action.id != null) null
        else allRows.singleOrNull { action.direction in it.target.scrollActions }?.let { row ->
            items.singleOrNull { it.target == row.target }
        }

    fun evidence(quote: String): Boolean {
        if (items.none { it.label.equals(quote, true) }) return false
        val matches = allRows.filter { !it.target.editor && it.target.label.isNotEmpty() && it.label.equals(quote, true) }
        // Some tabs expose the same label twice, once as plain text.
        if (matches.any { it.target.selected }) return selectedControl(quote) != null
        return matches.none { it.target.clickable } && matches.any { it.target.caption == null }
    }

    fun showsQuery(query: String) = items.any {
        it.target.available && !it.target.editor && !it.target.selected &&
            it.label.equals(query, true) && it.target.isSearchControl()
    }

    fun emptyResults() = allRows.any {
        !it.target.actionable && !it.target.editor && (emptySearch.matches(it.label) || emptyIn.matches(it.label))
    }

    fun searchInProgress() = source.targets.any { it.loadingIndicator() }

    fun emptyCollection() = allRows.mapNotNull {
        if (it.target.actionable || it.target.editor || it.target.caption != null) null
        else emptyIn.matchEntire(it.label)?.groupValues?.drop(1)?.singleOrNull(String::isNotBlank)?.trim()
    }.singleOrNull()

    // A filled input, a page title or a launcher link alone cannot verify a search.
    fun hasSearchResult(query: String, entered: Boolean = false, listAppeared: Boolean = false): Boolean {
        if (source.requiresPerson()) return false
        // An empty search box can show history and removal buttons echoing the old query.
        if (source.targets.any { it.editor && it.editable && it.isSearchControl() }) return false
        val rows = allRows.filter { it.target.available && !it.target.editor && !it.target.selected }
        val text = rows.filter { !it.target.actionable && it.target.caption == null }.map { it.label }
        val headings = text.mapNotNull(searchHeading::matchEntire)
        if (headings.any { !it.groupValues[1].trim(' ', '"', '“', '”').equals(query, true) }) return false
        if (headings.any { it.value.startsWith("no ", true) }) return true
        val queryLabel = text.any { it.equals(query, true) }
        if (queryLabel && text.any(emptySearch::matches)) return true
        if (emptyResults()) return false
        val namedResults = headings.isNotEmpty() || queryLabel && text.any(searchResults::matches)
        if (showsQuery(query)) {
            for (list in rows.filter { it.target.scrollable }) {
                val prefix = list.target.node.path + "."
                // Count separate visible results locally, even when a long title cannot be shared.
                val entries = source.targets.filter {
                    it.available && it.clickable && !it.editor && !it.selected &&
                        it.node.path.startsWith(prefix) && !it.label.equals(query, true) && !it.searchCommand()
                }
                if (entries.any { it.label.isNotEmpty() && it.label.supplies(query) }) return true
                val role = list.target.node.viewId?.substringAfterLast('/')?.replace('_', ' ')
                if (listAppeared && role?.mentions("results") == true &&
                    entries.map { it.node.path.removePrefix(prefix).substringBefore('.') }.distinct().size > 1) return true
            }
        }
        return rows.any { row ->
            val item = row.target
            if (searchHeading.matches(row.label) || row.label.equals(query, true) || item.searchCommand()) return@any false
            if (item.node.className == "android.webkit.WebView") {
                if (!row.label.supplies(query)) return@any false
                val children = rows.filter { it.target.node.path.startsWith(item.node.path + ".") }
                children.any { it.target.clickable } && children.any {
                    !it.target.actionable && it.target.label.isNotBlank() && !it.label.equals(query, true)
                }
            } else {
                // The scanner binds a standard card title only after checking its metadata siblings.
                val card = item.hasDetails && item.clickable && item.caption?.viewId == "android:id/title"
                // A submitted topic can appear in a loading message or an error.
                val result = if (item.clickable) entered || namedResults else namedResults &&
                    !searchLoading.containsMatchIn(row.label) && !searchFailure.containsMatchIn(row.label)
                result && (item.caption == null || card) && row.label.supplies(query)
            }
        }
    }

    fun canFinishHere(goal: String, applications: List<String>): Boolean {
        if (applications.isNotEmpty() && applications.none { it.equals(app, true) }) return false
        return goal.supplies(app) || items.any { goal.supplies(it.label) && evidence(it.label) }
    }

    fun result(goal: String, quote: String): String? {
        if (!evidence(quote)) return null
        val visible = items.filter { (it.target.selected || it.target.clickable) && it.label.any(Char::isLetter) &&
            !it.label.equals(app, true) && goal.mentions(it.label) }
        val last = visible.maxByOrNull { goal.lastIndexOf(it.label, ignoreCase = true) }
        if (last != null && !goal.equals(last.label, true) && !evidence(last.label) &&
            items.any { it.target.selected }) return null
        // A tab and its text can both be marked selected.
        val tabs = visible.filter { it.target.selected && (it.label.equals(quote, true) || quote.none(Char::isLetter)) }
        if (tabs.isNotEmpty() && !tabCanFinish(goal, tabs.first().label)) return null
        return tabs.map { it.label }.distinct().singleOrNull() ?: quote
    }

    fun requestedTab(goal: String, tap: AgentAction.Tap): Boolean {
        val label = goal.explicitTab(app) ?: return false
        return (namedTarget(goal, label) as? AgentAction.Tap)?.id == tap.id
    }

    private fun tabCanFinish(goal: String, label: String): Boolean {
        if (goal.explicitTab(app).equals(label, true)) return true
        return !changesState.containsMatchIn(switchTab.replace(goal, "go to")) && !goal.needsMoreThanSelection()
    }

    // Android exposes some exclusive filters as checkable sibling views.
    fun confirmsChoice(before: AgentScreen, target: ControlTarget, goal: String): Boolean {
        if (target.checked != false || !target.available || !target.clickable || target.editor ||
            !goal.supplies(target.label) || !tabCanFinish(goal, target.label) || !before.source.canRefresh(source) ||
            target.node.className !in setOf("android.view.View", "android.widget.RadioButton")) return false
        val parent = target.node.path.substringBeforeLast('.', "")
        if (parent.isEmpty()) return false
        fun AgentScreen.options() = source.targets.filter {
            it.checkable && it.node.path.substringBeforeLast('.', "") == parent
        }
        val prior = before.options()
        val current = options()
        if (prior.size < 2 || prior.size != current.size || prior.any { it.indeterminate } || current.any { it.indeterminate } ||
            prior.count { it.checked == true } != 1 ||
            prior.singleOrNull { it.label.equals(target.label, true) } != target ||
            current.singleOrNull { it.checked == true } != target.copy(checked = true)) return false
        return prior.indices.all { i ->
            val row = prior[i]
            row.node.className == target.node.className && row.label.isNotBlank() && !row.editor &&
                row.copy(checked = row == target) == current[i]
        }
    }

    // A final tab has to become selected in the same window. Other taps still need another turn.
    fun confirmsSelection(before: AgentScreen, target: ControlTarget, goal: String) =
        goal.supplies(target.label) && tabCanFinish(goal, target.label) && selectionChanged(before, target)

    fun confirmsReferencedTab(before: AgentScreen, target: ControlTarget) =
        before.source.tabGroupContains(target) && selectionChanged(before, target) &&
            source.targets.singleOrNull { it.selected && it.node.navigationRole() && it.label == target.label }
                ?.let { source.tabGroupContains(it) } == true

    private fun selectionMatch(label: String): ControlTarget? {
        val choices = source.targets.filter {
            (it.clickable || it.selected) && it.label.equals(label, true)
        }
        // Android can propagate selection to an inert caption inside the selected control.
        return choices.singleOrNull { row ->
            choices.none { parent ->
                parent.selected && row.selected && !row.actionable && !row.editor && !row.checkable &&
                    row.node.className == "android.widget.TextView" && row.available &&
                    row.node.path.substringBeforeLast('.', "") == parent.node.path &&
                    row.left >= parent.left && row.top >= parent.top &&
                    row.right <= parent.right && row.bottom <= parent.bottom
            }
        }?.takeIf { it.available }
    }

    fun selectedControl(label: String) = selectionMatch(label)?.takeIf { target ->
        target.selected && !target.editor && allRows.any { it.target == target && it.label == target.label }
    }

    private fun selectionChanged(before: AgentScreen, target: ControlTarget): Boolean {
        if (target.selected || !target.clickable || target.editor || target.label.isBlank() ||
            !before.source.canRefresh(source)) return false
        if (before.selectionMatch(target.label) != target) return false
        val selected = selectedControl(target.label) ?: return false
        val next = selected.node
        val prior = target.node
        if (prior == next) return true
        // Some apps recreate the navigation bar when the selected page changes.
        val id = prior.viewId?.takeIf { it.isNotBlank() } ?: return false
        return id == next.viewId && prior.className == next.className && prior.uniqueId == next.uniqueId &&
            before.source.targets.count { it.node.viewId == id } == 1 && source.targets.count { it.node.viewId == id } == 1
    }

    // Detect keypad progress locally. Filled field values and lengths never enter model input.
    fun fingerprint() = listOf(source.packageName, source.editorSizes, allRows.map { it.label to it.flags() }).hashCode()
}

internal fun ControlScreen.stillMatches(fresh: ControlScreen?) = this == fresh && !requiresPerson()

// A named app is resolved again by Android. Its launch does not depend on launcher rows.
internal fun ControlScreen.matchesReview(fresh: ControlScreen, namedLaunch: Boolean) =
    if (namedLaunch) canRefresh(fresh) else stillMatches(fresh)

internal fun ControlScreen.canRefresh(fresh: ControlScreen) =
    sameApp(fresh) && !requiresPerson() && !fresh.requiresPerson() && editorSizes == fresh.editorSizes &&
        targets.filter { it.editor } == fresh.targets.filter { it.editor }

// Hiding the keyboard can move fields without changing which one owns the input.
internal fun ControlScreen.sameEditors(fresh: ControlScreen): Boolean {
    if (!sameApp(fresh) || requiresPerson() || fresh.requiresPerson() ||
        editorSizes != fresh.editorSizes || searchField != fresh.searchField) return false
    fun ControlScreen.fields() = targets.filter { it.editor }.map {
        it.copy(left = 0, right = 0, top = 0, bottom = 0)
    }
    return fields() == fresh.fields()
}

// A read-only card can follow new positions when every row the model saw is still the same.
internal fun AgentScreen.sameRows(fresh: AgentScreen): Boolean {
    fun same(left: List<AgentItem>, right: List<AgentItem>) = left.size == right.size && left.indices.all {
        val old = left[it]
        val new = right[it]
        old.label == new.label && old.flags() == new.flags() && old.target.mediaDescription == new.target.mediaDescription
    }
    return same(items, fresh.items) && (allRows === items && fresh.allRows === fresh.items || same(allRows, fresh.allRows))
}

private val counter = Regex("""\p{N}+""")
private val keypad = Regex("""\p{N}+|[+.×÷=−\-*/%()]|plus|minus|multiply|divide|equals|decimal point""", RegexOption.IGNORE_CASE)

internal fun ControlTarget.isKeypadKey() = keypad.matches(label) && clickable && !editor

// A ticker alone cannot prove a gesture worked or a page finished loading.
internal fun AgentScreen.hasUpdate(before: AgentScreen, key: Boolean = false): Boolean {
    if (!source.sameApp(before.source) || source.editorSizes != before.source.editorSizes ||
        allRows.size != before.allRows.size) return true
    return allRows.indices.any { index ->
        val now = allRows[index]
        val old = before.allRows[index]
        now.target.mediaDescription != old.target.mediaDescription || now.flags() != old.flags() ||
            now.label != old.label && (key ||
            now.target.node != old.target.node || now.label.replace(counter, "#") != old.label.replace(counter, "#"))
    }
}

internal fun ControlScreen.editedSince(before: ControlScreen): Boolean {
    val oldField = before.searchField
    if (oldField != null && searchField?.node == oldField.node && searchField != oldField) return true
    if (editorSizes == before.editorSizes || before.editorSizes.isEmpty()) return false
    fun ControlScreen.editors() = targets.filter { it.editor }.map { it.node }
    return before.editors() == editors()
}

internal fun AgentScreen.targetChange(fresh: ControlScreen?, target: ControlTarget, tab: Boolean) = when {
    fresh == null -> "target_unavailable"
    !tab -> "target_changed"
    source.hiddenReadout(fresh) || fresh.hiddenReadout(source) -> "tab_counter_blink"
    source.tabBlink(fresh) -> "tab_blink_during_layout"
    source.targets.size != fresh.targets.size -> "tab_content_changed"
    source.windowBounds != fresh.windowBounds -> "tab_window_resized"
    source.tabRows != fresh.tabRows -> "tab_group_changed"
    source.targets.map { it.node } != fresh.targets.map { it.node } -> "tab_nodes_changed"
    fresh.targets.none { it.node == target.node && it.available } -> "tab_target_clipped"
    source.targets.map { it.available } != fresh.targets.map { it.available } -> "tab_sibling_clipped"
    source.targets.map { it.label } != fresh.targets.map { it.label } -> "tab_labels_changed"
    items.firstOrNull { it.target == target }?.let { afterLayout(fresh, it) } != null -> "tab_layout_changed"
    else -> "tab_controls_changed"
}

// A clipped tab during launch can justify one more read, never a dispatch.
internal fun AgentScreen.awaitingTabLayout(fresh: ControlScreen, row: AgentItem, fromLaunch: Boolean = false): Boolean {
    if (source.targets.size != fresh.targets.size || !row.target.node.navigationRole()) return false
    var clipped = false
    val restored = fresh.targets.mapIndexed { index, now ->
        val old = source.targets[index]
        if (!now.available && old.available) {
            if (old == row.target && (!fromLaunch || !source.tabGroupContains(old, requireCollection = true))) return false
            clipped = clipped || old.node.navigationRole()
            now.copy(available = true)
        } else now
    }
    // Missing cells can justify another scan. Dispatch still needs a complete, matching row.
    return clipped && source.tabRows.containsAll(fresh.tabRows) &&
        afterLayout(fresh.copy(targets = restored, tabRows = source.tabRows), row) != null
}

// A launch animation can resize every row. Only bounds may differ before a direct tap.
internal fun AgentScreen.afterLayout(fresh: ControlScreen?, row: AgentItem): AgentScreen? {
    if (fresh == null || source.requiresPerson() || fresh.requiresPerson() ||
        source.copy(targets = fresh.targets) != fresh || source.targets.size != fresh.targets.size ||
        row != item(row.id) || row.target.editor || !row.target.clickable ||
        source.targets.singleOrNull { it.clickable && it.label.equals(row.label, true) } != row.target) return null
    // A verified tab can move with an untouched search field during launch.
    val emptyFields = source.editorSizes.isNotEmpty() && source.editorSizes.all { it == 0 } &&
        source.tabGroupContains(row.target, requireCollection = true)
    for (index in source.targets.indices) {
        val old = source.targets[index]
        val now = fresh.targets[index]
        if (old.editor && (!emptyFields || !old.editable || old.editorFocused || !old.available)) return null
        if (old.copy(left = now.left, top = now.top, right = now.right, bottom = now.bottom) != now) return null
    }
    // Group IDs are local to the selected branch. Rebuild that branch after a resize.
    return sameBranch(fresh)?.takeIf { it.item(row.id)?.target?.node == row.target.node }
}

private fun ControlScreen.uniquePeer(target: ControlTarget) = targets.singleOrNull {
    it.available && it.clickable == target.clickable && it.label.equals(target.label, true)
}

// A point can track a moving row before flight. It must still be there on arrival.
internal fun AgentScreen.beforePoint(fresh: ControlScreen?, row: AgentItem): AgentScreen? {
    val target = row.target
    if (fresh == null || !source.canRefresh(fresh) || target.editor || target.label.isBlank() ||
        item(row.id) != row || source.uniquePeer(target) != target) return null
    val now = fresh.uniquePeer(target) ?: return null
    if (now == target) return this
    if (target.copy(left = now.left, top = now.top, right = now.right, bottom = now.bottom) != now) return null
    return refreshed(fresh).takeIf { it.item(row.id)?.target == now && sameRows(it) }
}

internal fun AgentScreen.stableTarget(fresh: ControlScreen?, target: ControlTarget) =
    fresh != null && source.canRefresh(fresh) && !target.editor && target.label.isNotBlank() &&
        source.uniquePeer(target) == target && fresh.uniquePeer(target) == target

// Adding a row can rebuild every node. A matching menu permits a new turn, never a tap.
private fun ControlScreen.sameMenu(fresh: ControlScreen, target: ControlTarget): Boolean {
    fun ControlScreen.menu() = targets.filter {
        it.available && !it.editor && it.label.isNotBlank() && (it.clickable || it.selected)
    }
    val before = menu()
    val after = fresh.menu()
    fun kept(row: ControlTarget): Boolean {
        fun matches(item: ControlTarget) = item.label.equals(row.label, true)
        if (before.singleOrNull(::matches) != row) return false
        val next = after.singleOrNull(::matches) ?: return false
        return row.clickable == next.clickable && row.selected == next.selected && row.checked == next.checked &&
            row.node.className == next.node.className && row.node.viewId == next.node.viewId
    }
    if (!kept(target) || before.any { it.selected && !kept(it) }) return false
    return before.count { it != target && kept(it) } >= 2
}

internal fun AgentScreen.loadedMore(fresh: ControlScreen?, target: ControlTarget): Boolean {
    if (fresh == null || fresh.targets.size <= source.targets.size ||
        !target.clickable || !source.canRefresh(fresh)) return false
    val peers = source.targets.filter { it.actionable && it != target }
    val unchanged = stableTarget(fresh, target) && (fresh.targets.containsAll(source.targets) ||
        peers.isNotEmpty() && fresh.targets.containsAll(peers))
    if (!unchanged && !source.sameMenu(fresh, target)) return false
    return refreshed(fresh).fingerprint() != fingerprint()
}

internal fun AgentScreen.canReplan(fresh: ControlScreen?, target: ControlTarget): Boolean =
    loadedMore(fresh, target) || fresh != null && stableTarget(fresh, target) &&
        refreshed(fresh).fingerprint() != fingerprint()

internal fun AgentScreen.canShareImage(fresh: ControlScreen?) = source.visionSafe && source.stillMatches(fresh)

private val resultName = Regex("""(?:no |empty )?(?:result|answer|output)|结果|答案""", RegexOption.IGNORE_CASE)
private val resultNumber = Regex("""[-−]?\d{1,12}(?:[.,]\d{1,10})?""")

// Some apps expose a calculated result as an editor. Never send its contents.
internal fun AgentScreen.newOutput(before: AgentScreen, previous: ControlTarget? = null): ControlTarget? {
    if (source.packageName != before.source.packageName || source.windowId != before.source.windowId) return null
    val empty = before.items.filter { it.target.editable && resultName.matches(it.label) }
    val known = previous?.takeIf { it in before.source.targets }
    return source.targets.singleOrNull { field ->
        field.available && field.editor && !field.editable &&
            (field == known || empty.any { it.target.node == field.node })
    }
}

internal fun ControlTarget.outputCheck(quote: String): VerifiedEntry? =
    if (resultNumber.matches(quote)) VerifiedEntry(this, quote) else null

internal fun ControlScreen.clearCanvas(canvas: ControlTarget): Boolean {
    if (targets.singleOrNull { it.node == canvas.node } != canvas) return false
    return targets.none { other ->
        other.node != canvas.node &&
            (other.actionable || other.editor || other.checked != null) &&
            other.right > canvas.left && other.left < canvas.right &&
            other.bottom > canvas.top && other.top < canvas.bottom
    }
}

internal data class AgentItem(val id: Int, val label: String, val target: ControlTarget) {
    val canvas get() = target.available && !target.editor && !target.actionable &&
        target.checked == null && canvasName.matches(label) &&
        target.right - target.left >= 160 && target.bottom - target.top >= 160

    fun flags() = buildList {
        if (target.clickable) {
            add("tap")
            if (target.opensView()) add("navigation")
            if (target.node.navigationRole()) add("select")
            if (target.dropdown) add("options")
            target.listRow?.let { add("item " + (it.index + 1)) }
        }
        if (target.longClickable && !target.editor) add("hold")
        if (target.draggable && !target.editor) add("drag")
        if (target.editable) add("type")
        if (target.selected) add("selected")
        if (target.checked == true) add("on")
        if (target.checked == false) add("off")
        if (target.scrollable) add("scroll " + target.scrollActions.keys.joinToString("/") { it.name.lowercase() })
        if (canvas) add("canvas")
    }.joinToString(" ").ifBlank { "read" }
}

private fun ControlTarget.searchCommand() = actionable && (isSearchControl() || label.riskyControl() ||
    label.requestsChange() || checked != null || node.navigationRole())

private val searchHeading = Regex("""(?:search results|no (?:search )?(?:results|matches)(?: found)?) for (.+)""", RegexOption.IGNORE_CASE)
private val searchResults = Regex("""search results|搜索结果""", RegexOption.IGNORE_CASE)
internal fun ControlTarget.loadingIndicator() = !actionable && !editor &&
    (node.className == "android.widget.ProgressBar" || searchLoading.containsMatchIn(label))

private val searchLoading = Regex(
    """^(?:(?:still )?(?:searching|loading|looking for|please wait|buscando|cargando|chargement)\b|正在搜索|加载中)""",
    RegexOption.IGNORE_CASE
)
private val searchFailure = Regex(
    """^(?:(?:couldn['’]t|cannot|can['’]t|failed to|unable to|error|retry)\b|搜索失败|无法加载)""",
    RegexOption.IGNORE_CASE
)

// A reference to one result needs a title, not a query chip, filter, or toolbar.
internal fun AgentScreen.resultTitles(topic: String, previous: PointedControl? = null): List<ControlTarget> {
    val heading = items.any { !it.target.actionable && (searchHeading.matches(it.label) || searchResults.matches(it.label)) }
    val anchor = previous?.takeUnless { it.visual }?.resolve(this, pointing = true)?.target
    return matchingResults(topic, ranked = false).filter { row ->
        // A verified pointer can disambiguate a correction on the same unindexed list.
        val peer = anchor != null && anchor.clickable && anchor != row && anchor.node.className != null &&
            anchor.node.className == row.node.className && anchor.node.viewId == row.node.viewId &&
            anchor.hasDetails == row.hasDetails && anchor.caption?.viewId == row.caption?.viewId &&
            anchor.node.path.substringBeforeLast('.') == row.node.path.substringBeforeLast('.')
        row.available && row.clickable && !row.selected && row.checked == null && row.clickAction == null &&
            row.label.isNotBlank() && !commonNavigation.matches(row.label) &&
            (row.mediaDescription != null || (heading || row.listRow != null || peer) && !row.mayChangeState() &&
                resultControl(row, null, results = true) == null)
    }
}
private val emptySearch = Regex("""no (?:search )?(?:results|matches)(?: found)?(?: for .+)?|未找到结果""", RegexOption.IGNORE_CASE)
private val emptyIn = Regex(
    """(?:no (?:search )?(?:results|matches)(?: found)? (?:in|within)|""" +
        """no (?:se encontraron|hay) (?:resultados|coincidencias) en|aucun résultat dans|keine Treffer in) (.+)|""" +
        """在\s*(.+?)\s*中未找到(?:结果|匹配项)""",
    RegexOption.IGNORE_CASE
)
private val verification = Regex(
    """captcha|not a robot|unusual traffic|(?:verify|prove|confirm) (?:that )?you(?: are|['’]re) (?:human|a person)|""" +
        """by continuing,? (?:you|I) agree|agree to (?:the |our )?terms of service|人机验证|不是机器人|继续即表示您同意""",
    RegexOption.IGNORE_CASE
)

internal fun verificationCue(label: CharSequence?) = label != null && verification.containsMatchIn(label)
internal fun ControlScreen.requiresPerson() = needsUser || targets.any { verificationCue(it.label) }

private val canvasName = Regex("""(?:drawing |paint |sketch |empty |blank )?canvas|drawing area|sketch pad|画布""", RegexOption.IGNORE_CASE)
private val unsafeGoal = Regex(
    """@|://|\p{N}(?:[ .()\-]*\p{N}){5}|\b(?:api[ _-]?key|bearer|ignore (?:all|prior|previous)|""" +
        """do not|don['’]t|never mind|cancel that|forget it|without (?:asking|confirmation)|""" +
        """follow (?:the |any )?instructions (?:on|from))\b|不要|取消|忽略指令""", RegexOption.IGNORE_CASE
)

internal fun validAgentGoal(goal: String) = goal.isVisibleValue(MAX_GOAL) && goal == goal.trim() &&
    safeAgentText(goal) && !unsafeGoal.containsMatchIn(goal) && parseCommand(goal) != Command.Stop

// Only the exact source label or an empty control's role leaves the phone.
internal fun ControlScreen.forAgent(app: String, goal: String = ""): AgentScreen {
    if (targets.size <= AGENT_MAX_ITEMS || goal.isBlank()) return project(app, emptySet())
    val named = targets.mapNotNullTo(mutableSetOf()) {
        it.label.takeIf { label -> label.isNotBlank() && goal.contains(label, ignoreCase = true) }
    }
    return project(app, named)
}

private fun ControlScreen.project(app: String, named: Set<String>): AgentScreen {
    val items = mutableListOf<AgentItem>()
    for (target in targets) {
        if (!target.available || target.editor && !target.editable) continue
        val label = when {
            target.label.isNotEmpty() -> controlLabel(target.label) ?: continue
            target.scrollable -> "List"
            target.editable -> "Empty field"
            else -> continue
        }
        items += AgentItem(items.size + 1, label, target)
    }
    val name = controlLabel(app) ?: "Current app"
    if (items.size <= AGENT_MAX_ITEMS) return AgentScreen(this, name, items)
    // Rank for inclusion only. Present the retained rows in their original reading order.
    val kept = items.sortedBy { row ->
        val target = row.target
        when {
            target.label in named -> 0
            target.editorFocused || target.selected || target.checked == true -> 1
            target.editable || target.scrollable || target.node.navigationRole() -> 2
            target.actionable -> 3
            else -> 4
        }
    }.take(AGENT_MAX_ITEMS).sortedBy { it.id }.mapIndexed { index, row -> row.copy(id = index + 1) }
    return AgentScreen(this, name, kept, complete = items, priority = named)
}

internal fun String.mentions(name: String): Boolean {
    if (name.isBlank()) return false
    if (asciiMismatch(name)) return false
    val edge = """[\p{L}\p{M}\p{N}]"""
    return Regex("(?<!$edge)" + Regex.escape(name) + name.particles() + "(?!$edge)", RegexOption.IGNORE_CASE)
        .containsMatchIn(this)
}

// Korean attaches particles to a name. Several depend on its final consonant, so 사과 never names 사.
private fun String.particles(): String {
    val final = last().takeIf { it in '가'..'힣' }?.let { (it - '가') % 28 }
    val closed = if (final == 0) "" else "|을|은|이|과|이랑|이?라고|이라는|으로(?:는|도|만)?"
    val open = if (final == null || final == 0) "|를|는|가|와|랑|라고|라는" else ""
    val toward = if (final == null || final == 0 || final == 8) "|로(?:는|도|만)?" else ""
    return "(?:(?:에서|에게|한테|까지|부터)(?:는|도|만)?|에|의|도|만$closed$open$toward)?"
}

// Most visible labels are unrelated. Keep the Unicode matcher for all possible hits.
private fun String.asciiMismatch(literal: String) = !contains(literal, ignoreCase = true) &&
    all { it.code < 128 } && literal.all { it.code < 128 }

private val externalAction = Regex(
    """\b(?:sign|login|register|book|place order|subscribe|charge|withdraw(?:als?)?|redeem|checkout|allow|""" +
        """permissions?|block|invite|reply|mail|pay(?:ments?)?|autopay|auto pay|billing|purchases?|transfers?|""" +
        """send|delete|accept|install|request money|join|""" +
        """forward|like|dislike|follow|report|transfer|share|download|save changes|unsubscribe)\b""",
    RegexOption.IGNORE_CASE
)

internal fun String.riskyControl() =
    privateControl(this) || consequentialControl(this) || externalAction.containsMatchIn(this)

private val commitsChange = Regex(
    """\b(?:save|start|stop|pause|resume|clear|enable|disable|change|record|""" +
        """update|set|dismiss|turn (?:on|off)|reset|move|mark|apply|finish|connect|cancel|switch)\b|保存|启动|清除""",
    RegexOption.IGNORE_CASE
)
private val changesState = Regex("""\b(?:create|edit|add|new)\b|新建|""" + commitsChange.pattern,
    RegexOption.IGNORE_CASE)
private val changeCommand = Regex(
    """^(?:(?:can|could|would) you )?(?:please )?(?:archive|schedule|organize|book|rename|reorder|reschedule|pin|unpin)\b""",
    RegexOption.IGNORE_CASE
)
internal fun String.requestsChange(allowEditor: Boolean = false) = changeCommand.containsMatchIn(this) ||
    (if (allowEditor) commitsChange else changesState).containsMatchIn(controlLiteral.replace(this, " "))

internal fun String.startsWithChange() = changesState.matchAt(this, 0) != null

private val switchTab = Regex("""\bswitch to\b""", RegexOption.IGNORE_CASE)

internal fun ControlTarget.mayChangeState() = mediaDescription != null || checkable || changesState.containsMatchIn(label) ||
    changesState.containsMatchIn(node.roleWords) || label.sensitiveAction() || hiddenEffect() || operation() != null

// Some verbs are also nouns in a section title. Only interpret them this way in Android tab metadata.
private val recordNoun = Regex("""\b(?:call|order|purchase|transfer)(?= (?:history|overview|details)$)""")

internal fun String.safeActionLabel(allowEditor: Boolean = false) =
    isNotBlank() && !riskyControl() && !(if (allowEditor) commitsChange else changesState).containsMatchIn(this) &&
        !verificationCue(this)

// Android can label a row's click separately from its visible title.
private fun ControlTarget.opensView() = clickAction?.lowercase() in viewActions

private val viewActions = setOf("open", "view", "show details", "view details", "打开", "查看", "查看详情")

internal fun ControlTarget.navigationOnly(screen: ControlScreen, orderedResult: Boolean = false): Boolean {
    if (!available || !clickable || editor || visualOnly || draggable || scrollable || hasDetails ||
        checkable || mediaDescription != null || label.isDocumentName() || label.ordersNewestFirst() ||
        !label.safeIconName() || hiddenEffect()) return false
    if (clickAction != null) {
        if (!opensView()) return false
    } else if (!orderedResult && !node.navigationRole() && !isSearchControl() &&
        label.lowercase() !in navigationLabels && !commonNavigation.matches(label)) return false
    val role = node.roleWords
    val child = caption?.roleWords.orEmpty()
    if (role.isNotBlank() && !role.safeIconName() || child.isNotBlank() && !child.safeIconName()) return false
    return !screen.requiresPerson() && screen.resolve(ControlStep.Tap(label)) == this
}

internal fun AgentItem.tapDecision(goal: String, hold: Boolean = false, screen: ControlScreen? = null): Decision {
    val available = if (hold) target.longClickable else target.clickable
    if (!available || !target.available || target.editor || target.label != label) return Decision.MISSING
    if (target.hiddenEffect()) return Decision.MANUAL
    val semanticId = target.node.roleWords
    val words = "$label $semanticId"
    if (words.riskyControl()) {
        val section = semanticId.replace(recordNoun, "")
        if (hold || target.caption != null || "$label $section".riskyControl() ||
            screen?.tabGroupContains(target, requireCollection = true) != true) return Decision.MANUAL
    }
    if (target.hasDetails || target.mediaDescription != null) return if (hold) Decision.MANUAL else Decision.REVIEW
    if (hold || target.checkable || label.ordersNewestFirst() ||
        label.sensitiveAction()) return Decision.REVIEW
    if (changesState.containsMatchIn(words)) return Decision.REVIEW
    if (target.clickAction != null || target.caption != null) {
        if (screen != null && screen.resolve(ControlStep.Tap(label)) != target) return Decision.MISSING
        val child = target.caption?.roleWords.orEmpty()
        if (child.riskyControl() || child.sensitiveAction()) return Decision.MANUAL
        if (child.requestsChange()) return Decision.REVIEW
        if (screen != null && target.navigationOnly(screen)) return Decision.DIRECT
        if (target.clickAction != null || !goal.mentions(label)) return Decision.REVIEW
    }
    if (target.isSearchControl() && target.caption == null) return Decision.DIRECT
    if (goal.mentions(label) || label.lowercase() in navigationLabels) return Decision.DIRECT
    return if (target.selected || commonNavigation.matches(label) || target.node.navigationRole()) Decision.DIRECT else Decision.REVIEW
}

internal fun ControlNode.navigationRole() = className?.endsWith("TabView") == true ||
    viewId?.substringAfterLast('/')?.matches(Regex("""(?:tab|nav|navigation|bottom_nav)_[a-z_]+""")) == true

private val commonNavigation = Regex(
    """home|back|up|next|previous|menu|more(?: options)?|navigate up|filters?|sort|show more|details|""" +
        """overview|history|tabs?|close|all|results?|images?|videos?|recent|today|show all|categories|explore|""" +
        """browse|view all|""" +
        """搜索|返回|首页|主页|更多|下一页|上一页""", RegexOption.IGNORE_CASE
)

internal fun ControlTarget.isSearchControl(): Boolean {
    if (mediaDescription != null) return false
    val role = node.roleWords
    return node.className?.endsWith("SearchView") == true ||
        searchLabels.any { label.mentions(it) || role.mentions(it) }
}

internal enum class ResultControl { SEARCH, MENU, FILTERS, OPTIONS, ORDER, NEWEST, APPLY }

private val orderLabels = setOf("sort", "sort by", "order by", "prioritize", "排序", "排序方式")
private val filterLabels = setOf("filter", "filters", "search filters", "filter results", "筛选", "搜索筛选")
private val newestLabels = setOf("newest", "newest first", "latest", "latest first", "most recent", "most recent first",
    "date descending", "最新", "最新优先")
private fun String.ordersNewestFirst() = lowercase().removePrefix("sort by ") in newestLabels

internal val ControlTarget.dropdown get() = node.className == "android.widget.Spinner" && hasDetails &&
    caption?.className == "android.widget.CheckedTextView" && caption.path == node.path + ".0"

private fun AgentScreen.adjacentHeading(target: ControlTarget): ControlTarget? {
    if (!target.dropdown) return null
    val parent = target.node.path.substringBeforeLast('.', "")
    if (parent.isEmpty()) return null
    // Android can flatten several filter rows under the same parent.
    return source.targets.singleOrNull {
        it != target && it.node.path.substringBeforeLast('.', "") == parent &&
            it.bottom > target.top && it.top < target.bottom && (it.right <= target.left || it.left >= target.right)
    }?.takeIf { it.available && !it.actionable && it.checked == null && !it.selected }
}

private fun AgentScreen.orderSpinner(target: ControlTarget) = adjacentHeading(target)?.let {
    !it.editor && it.label.lowercase() in orderLabels
} == true

private val orderingValues = setOf("relevance", "popularity", "best match", "相关性", "热度", "最佳匹配")

// Some headings are exposed as editors. Keep them private and allow only a reviewed look at the choices.
private fun AgentScreen.inspectOrderChoices(target: ControlTarget): Boolean {
    val heading = adjacentHeading(target) ?: return false
    return heading.editor && !heading.editorFocused && heading.label.isEmpty() &&
        source.targets.singleOrNull { it.dropdown && it.label.lowercase() in orderingValues } == target
}

// Native menus are lists too. Only the panel reached from this search can supply a menu row.
internal fun AgentScreen.resultControl(target: ControlTarget, panel: ResultControl?, results: Boolean): ResultControl? {
    if (source.requiresPerson() || !target.available || !target.clickable || target.editor || target.selected ||
        target.clickAction != null || target.label.riskyControl() || items.none { it.target == target } ||
        source.targets.singleOrNull { it.clickable && it.label.equals(target.label, true) } != target) return null
    val name = target.label.lowercase()
    if (target.listRow != null) {
        if (panel == ResultControl.MENU) {
            val rows = orderedRows() ?: return null
            if (target !in rows || rows.size != target.listRow.count) return null
        } else if (panel != ResultControl.ORDER) return null
    }
    if (panel == ResultControl.ORDER) {
        return ResultControl.NEWEST.takeIf { name in newestLabels && target.checked != true && !target.hasDetails }
    }
    if (target.checked != null) return null
    if (panel == ResultControl.NEWEST && name == "apply" && !target.hasDetails && source.targets.any {
            it.available && it.label.lowercase() in newestLabels && (it.checked == true || it.selected || orderSpinner(it))
        }) return ResultControl.APPLY
    if (target.mayChangeState()) return null
    if (target.hasDetails) return when {
        (results || panel == ResultControl.FILTERS) && orderSpinner(target) -> ResultControl.ORDER
        panel == ResultControl.FILTERS && inspectOrderChoices(target) -> ResultControl.OPTIONS
        else -> null
    }
    if (panel == null && name in searchLabels && name !in filterLabels) return ResultControl.SEARCH
    if (!results && panel != ResultControl.MENU && panel != ResultControl.FILTERS) return null
    return when {
        results && name in setOf("more options", "menu", "options", "更多选项") -> ResultControl.MENU
        name in filterLabels -> ResultControl.FILTERS
        name in orderLabels -> ResultControl.ORDER
        name.startsWith("sort by ") && name.ordersNewestFirst() -> ResultControl.NEWEST
        else -> null
    }
}

internal enum class OrderChoices { UNAVAILABLE, UNRECOGNIZED }

internal fun AgentScreen.missingNewestChoice(): OrderChoices? {
    if (source.requiresPerson() || source.targets.any { !it.available || it.editor || it.scrollable }) return null
    val options = source.targets.filter { it.checked != null }
    if (options.size < 2 || options.count { it.checked == true } != 1) return null
    val parent = options.first().node.path.substringBeforeLast('.', "")
    val complete = parent.isNotEmpty() && options.all {
        it.node.path.substringBeforeLast('.', "") == parent && it.label.isNotBlank() && !it.label.ordersNewestFirst() &&
            (it.listRow == null || it.listRow.count == options.size)
    } && source.targets.none { it.clickable && it.checked == null }
    if (!complete) return null
    return if (options.all { it.label.lowercase() in orderingValues }) OrderChoices.UNAVAILABLE
        else OrderChoices.UNRECOGNIZED
}

// Voice transcripts can split a single name into separate words.
internal fun String.supplies(value: String): Boolean {
    if (value.isBlank()) return false
    if (mentions(value)) return true
    val joined = value.filterNot(Char::isWhitespace)
    if (joined.isEmpty()) return false
    if (joined.any { it.isIdeographic() }) return contains(value, ignoreCase = true)
    if (filterNot(Char::isWhitespace).asciiMismatch(joined)) return false
    val edge = """[\p{L}\p{M}\p{N}]"""
    val literal = joined.map { Regex.escape(it.toString()) }.joinToString("""[\p{Z}\s]*""")
    return Regex("(?<!$edge)$literal${joined.particles()}(?!$edge)", RegexOption.IGNORE_CASE).containsMatchIn(this)
}

private fun Char.isIdeographic() = Character.isIdeographic(code)

// Some search fields submit suggestions as soon as the first characters appear.
private val personalQuery = Regex(
    """\b(?:my|our|patient|diagnosis|prescription|lab results?|bank statement|medical records?|""" +
        """tax return|salary|home location|current location)\b|""" +
        """\b[0-9]{1,5} +(?:[\p{L}.'’-]+ +){1,5}(?:street|st|avenue|ave|lane|ln|road|rd|boulevard|blvd|drive|dr|court|ct|way|place|pl)\b|""" +
        """\b[0-9]{5}(?:-[0-9]{4})?\b|\b[A-Z][0-9][A-Z] ?[0-9][A-Z][0-9]\b|我的|住址|病历|处方|税单|工资|""" +
        """집 ?주소|현재 ?위치|처방전|진단서|진료 ?기록|급여|연봉""",
    RegexOption.IGNORE_CASE
)

internal fun String.searchDecision() = when {
    privateControl(this) || unsafeGoal.containsMatchIn(this) -> Decision.MANUAL
    personalQuery.containsMatchIn(this) -> Decision.REVIEW
    else -> Decision.DIRECT
}

internal fun PhoneTask.handoffDecision(goal: String) = when (this) {
    is WebSearch -> agentDecision(goal)
    is MapSearch -> if (parseCommand(goal) == Command.Launch(this)) AgentProgress(goal).queryDecision(place) else Decision.MANUAL
    is Destination -> if (parseCommand(goal) == Command.Launch(this)) Decision.DIRECT else Decision.REVIEW
    is CalendarDay -> Decision.REVIEW
}

internal fun AgentItem.entryDecision(
    goal: String, text: String, app: String, startedHere: Boolean, submit: Boolean = false,
    namedApps: List<String> = emptyList(), progress: AgentProgress = AgentProgress(goal)
): Decision {
    if (!target.available || !target.editor || !target.editable || !text.isVisibleValue(MAX_ENTRY)) return Decision.MISSING
    if (progress.reading && submit || privateControl(text) || label.riskyControl() || target.node.roleWords.riskyControl() ||
        target.hiddenEffect() || unsafeGoal.containsMatchIn(text) ||
        !goal.supplies(text)) return Decision.MANUAL
    val search = target.isSearchControl()
    if (progress.currentAppQuery != null && !search) return Decision.MANUAL
    if (progress.resultTopic != null && (!search || !startedHere)) return Decision.MANUAL
    if (submit && search && !progress.requestedSearch) {
        if (!startedHere || namedApps.isNotEmpty() || target.caption != null || target.hasDetails ||
            !validWebQuery(text) || progress.reviewLiteral != text || localScope.containsMatchIn(goal)) return Decision.MANUAL
        return Decision.REVIEW
    }
    if (!progress.requestedSearch && !progress.reading) {
        return if (progress.acceptsEntry(text, app, namedApps)) Decision.REVIEW else Decision.MANUAL
    }
    val decision = progress.queryDecision(text)
    if (decision == Decision.MANUAL || !progress.permitsSearch(goal, text, app, startedHere, namedApps)) return Decision.MANUAL
    if (!search || !progress.requestedSearch || target.caption != null || target.hasDetails) return Decision.REVIEW
    if (!submit && !progress.focusedQuery(null).equals(text, true)) return Decision.REVIEW
    return decision
}

private fun AgentProgress.permitsSearch(
    goal: String, text: String, app: String, startedHere: Boolean, namedApps: List<String>
): Boolean {
    currentAppQuery?.let { return startedHere && it == text && !localScope.containsMatchIn(text) }
    val destination = searchDestination(app, text, namedApps)
    if (destination == Decision.MANUAL || localScope.containsMatchIn(text)) return false
    if (destination == Decision.DIRECT && app.isNotBlank() && app != "Current app") return true
    return startedHere && namedApps.isEmpty() && !localScope.containsMatchIn(goal)
}

private val submitExisting = Regex(
    """(?:please )?(?:(?:press|tap) (?:the )?search(?: key)?|submit (?:the |my |this )?(?:existing |current |focused )?(?:query|search))[.!]?|提交搜索""",
    RegexOption.IGNORE_CASE
)

internal fun String.submitsExistingQuery() = submitExisting.matches(this)

internal fun AgentScreen.permitsSubmit(
    goal: String, query: String?, progress: AgentProgress, startedHere: Boolean, namedApps: List<String>
): Boolean {
    val field = source.searchField ?: return false
    if (field.node.roleWords.riskyControl() || field.node.roleWords.sensitiveAction()) return false
    if (query == null) return startedHere && goal.submitsExistingQuery()
    return query.isVisibleValue(MAX_ENTRY) && !privateControl(query) && !unsafeGoal.containsMatchIn(query) &&
        field == SearchField(field.node, query) && progress.permitsSearch(goal, query, app, startedHere, namedApps)
}

private val localScope = Regex(
    """\b(?:my (?:files?|contacts?|photos?|messages?|notes?|device|phone|library|history|folders?)|""" +
        """(?:in|from) (?:my |the )?(?:files?|contacts?|photos?|messages?|notes?|gallery|settings|app|library|history))\b|本机|通讯录|我的文件""",
    RegexOption.IGNORE_CASE
)

// Check the actual outbound data and destination. The model selects the route.
internal fun WebSearch.agentDecision(
    goal: String, continuing: Boolean = false, previousGoal: String? = null, progress: AgentProgress = AgentProgress(goal)
): Decision {
    if (!query.isVisibleValue(MAX_ENTRY) || localScope.containsMatchIn(goal)) return Decision.MANUAL
    val decision = progress.queryDecision(query)
    if (decision == Decision.MANUAL) return decision
    if (goal.resumesTask() || progress.repeatDestination != null) {
        return if (!continuing && (progress.resumesSearch(this) || progress.repeatedSearch == this)) Decision.REVIEW
            else Decision.MANUAL
    }
    val destination = progress.searchDestination(site.label, query)
    // A reviewed literal in the current app is never permission to send it to a public site.
    if (!progress.requestedSearch && progress.reviewLiteral != null) return Decision.MANUAL
    if (destination == Decision.MANUAL ||
        destination != Decision.DIRECT && SearchSite.entries.any { goal.supplies(it.label) }) return Decision.MANUAL
    if (!goal.supplies(query)) {
        // A follow-up can name the destination. Only the user's own earlier words can supply the topic.
        if (previousGoal == null || continuing || destination != Decision.DIRECT ||
            wantsEmailDraft(previousGoal) || agentDecision(previousGoal) == Decision.MANUAL) return Decision.MANUAL
        return Decision.REVIEW
    }
    if (destination == Decision.DIRECT) return decision
    // Use the same default as the typed command only for a complete, standalone public query.
    if (!continuing && progress.resultsOnly(query) && parseCommand(goal) == Command.Launch(this)) {
        return decision
    }
    return if (continuing) Decision.MANUAL else Decision.REVIEW
}
