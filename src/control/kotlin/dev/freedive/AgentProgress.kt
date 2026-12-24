package dev.freedive

import dev.freedive.UserStep.Kind

// Track requested outcomes. These fragments never authorize or schedule an action.
internal class AgentProgress(private val goal: String, previous: PreviousExchange? = null) {
    val objective = ObjectiveTracker()
    private val resuming = goal.resumesTask()
    // Reconstruct evidence requirements only. Approval and text entry still use the current goal.
    private val interrupted = if (resuming) previous?.interruptedTask() else null
    private val resumed = interrupted?.goal
    val priorSearch = previous?.publicSearch?.takeIf {
        previous.status == if (it.asking) ExchangeStatus.BLOCKED else ExchangeStatus.COMPLETE
    }
    val repeatDestination = goal.repeatDestination(priorSearch)
    val repeatedSearch = repeatDestination?.let { priorSearch?.repeatIn(it) }

    fun verifiedPublicSearch(search: PendingSearch, page: AgentScreen): PublicSearchResult? {
        if (!allObserved) return null
        val repeated = repeatedSearch ?: return PublicSearchResult.verified(goal, search, page)
        if (search.web != repeated || priorSearch?.changedApp(search.packageName) != true) return null
        return PublicSearchResult.verified(repeated.command, search, page)
    }

    fun resumesSearch(request: WebSearch) = resumed?.publicRequest() == request
    private data class Panel(val role: ResultControl, val source: SelectionSource)
    private class Step(val user: UserStep) {
        val kind get() = user.kind
        val text get() = user.text
        val position = user.position
        var observed: String? = null
        var selection: String? = null
        var selectedPackage: String? = null
        var nativeTab = false
        var request: PendingSearch? = null
        var panel: Panel? = null
        var rejected: Pair<AgentScreen, String>? = null
        var title: String? = null
        var issue: String? = null
        var moves = 0
        var listWindow: SelectionSource? = null

        fun holdsOn(screen: AgentScreen): Boolean {
            user.scroll?.label?.let { name ->
                return listWindow == SelectionSource(screen.source.windowId, screen.source.packageName) &&
                    !screen.source.requiresPerson() && screen.source.match(ControlStep.WaitFor(name)) == LabelMatch.FOUND &&
                    screen.items.any { it.target.label == it.label && name.equals(it.label, true) }
            }
            val label = selection ?: return true
            if (selectedPackage != null && selectedPackage != screen.source.packageName ||
                user.tabRequest != null && !user.tabRequest.explicitTab(screen.app).equals(label, true)) return false
            val target = screen.selectedControl(label) ?: return false
            return !nativeTab || screen.source.tabGroupContains(target)
        }
    }

    private val steps = userSteps(resumed ?: repeatedSearch?.command ?: goal, resuming, unresolved = resuming && resumed == null)
        .mapTo(mutableListOf(), ::Step).apply {
            if (!resuming && firstOrNull()?.kind == Kind.OTHER) first().issue = "check the requested outcome"
        }

    // An evidence placeholder must not turn a mentioned app into a requested destination.
    private val hasRequestedSteps = steps.isNotEmpty()
    // For an unclassified instruction, only the user's exact quoted text can be proposed for review.
    val reviewLiteral: String? get() {
        if (hasRequestedSteps || resuming || !validAgentGoal(goal) || goal.hasTimingCondition() ||
            goal.riskyControl() || goal.requestsChange() || goal.screenAdviceOnly()) return null
        val match = controlLiteral.findAll(goal).singleOrNull() ?: return null
        val words = goal.replaceRange(match.range, " ").trim()
        if (words.none(Char::isLetter) || words.endsWith('?') || words.endsWith('？') ||
            placeScope.containsMatchIn(words) || compose.containsMatchIn(words) || exclusion.containsMatchIn(words)) return null
        return match.value.drop(1).dropLast(1).takeIf { it.safeActionLabel() && !it.sensitiveAction() &&
            it.searchDecision() != Decision.MANUAL }
    }

    private val pending get() = steps.filter { it.observed == null }
    private val nextStep get() = steps.firstOrNull { it.observed == null }
    private val compound = steps.size > 1
    val resultTopic = steps.singleOrNull()?.takeIf { !resuming && it.kind == Kind.SEARCH && !it.user.ranked }
        ?.let { oneResult.matchEntire(it.text.trimEnd('.', '!', '。', '！')) }
        ?.groupValues?.get(1)?.takeIf { validWebQuery(it) && !placeScope.containsMatchIn(it) }
    private val previousPoint = previous?.takeIf { it.status == ExchangeStatus.COMPLETE }?.reference
    fun matchingTitles(screen: AgentScreen) = resultTopic?.let { screen.resultTitles(it, previousPoint) }.orEmpty()
    private var documentWindow: SelectionSource? = null
    val seekingResult get() = nextStep?.kind == Kind.SEARCH
    val requestedMovement get() = nextStep?.let {
        it.kind == Kind.CONTROL && (it.user.scroll != null || it.text.mentions("scroll") || it.text.mentions("swipe") || it.text.contains("滑动"))
    } == true
    val reading get() = nextStep?.kind == Kind.READ
    val requestedSource: ReadingSource? = run {
        val objective = resumed ?: goal
        val last = steps.lastOrNull()?.takeIf { it.kind == Kind.READ || it.kind == Kind.OTHER } ?: return@run null
        val before = last.user.beforeRead
        val request = before?.request ?: last.text
        if (request.isQuestion() || request.asksForExplanation() ||
            objective.screenAdviceOnly() || compose.containsMatchIn(objective)) return@run null
        val count = steps.size - if (before == null) 0 else 1
        val prefix = steps.firstOrNull()?.text?.leadingDestination()?.takeIf { count == 2 }
        val suffix = if (count != 1) null else destinationSuffix.find(controlLiteral.replace(request, " "))
        val source = prefix ?: suffix?.groupValues?.get(1)?.readingLocation() ?: return@run null
        if (source.isBlank() || genericPlace.matches(source) || homeScreen.matches(source) ||
            !objective.supplies(source)) return@run null
        val expression = (suffix?.let { request.take(it.range.first) } ?: request).keypadInput()
        if (last.kind != Kind.READ && expression == null) return@run null
        ReadingSource(source, qualifiedApp.matches(source) || objective.startsWith("using ", true), expression)
    }
    val singleRead get() = reading && !compound && !resuming && requestedSource == null
    val settingsQuestion get() = singleRead && !goal.screenAdviceOnly() && !goal.asksForExplanation() &&
        !directQuestion.containsMatchIn(goal) && !placeScope.containsMatchIn(goal) &&
        goal.locationRequest()?.startsWithChange() == true
    private var readingPackage: String? = null
    var keypad: KeypadInput? = null
        private set

    fun bindReading(app: LaunchableApp) {
        val source = requestedSource?.takeIf { it.matches(app.label) }
        readingPackage = app.packageName.takeIf { source != null }
        keypad = source?.expression?.takeUnless { resuming }
    }
    val visiblePosition get() = steps.singleOrNull()?.takeIf {
        it.title == null && it.observed == null && !placeScope.containsMatchIn(it.text)
    }?.position

    val openingItem get() = nextStep?.kind == Kind.OPEN_ITEM

    fun itemEvidence(screen: AgentScreen, label: String) = nextStep?.let {
        it.kind == Kind.OPEN_ITEM && screen.itemEvidence(it.text, label)
    } == true

    private var referencedTap: PointedControl? = null

    fun bindReference(page: AgentScreen, reference: PointedControl): Boolean {
        if (goal.referenceAction() != ReferenceAction.TAP) return false
        val target = reference.resolve(page)?.target ?: return false
        if (!target.clickable || target.editor) return false
        val row = target.listRow
        if (row != null && !page.source.tabGroupContains(target)) {
            val position = row.index + 1
            if (page.orderedItem(position) != target) return false
            steps.clear()
            steps.add(Step(UserStep(goal, Kind.OPEN_ITEM, position)))
        }
        referencedTap = reference
        return true
    }

    fun refersTo(before: AgentScreen, target: ControlTarget) = referencedTap?.resolve(before)?.target == target

    fun localItem(screen: AgentScreen): AgentAction? {
        if (resuming) return null
        val target = screen.orderedItem(visiblePosition ?: return null) ?: return null
        val row = screen.items.singleOrNull { it.target == target } ?: return null
        return when {
            nextStep?.kind == Kind.POINT -> AgentAction.Point(row.id)
            openingItem || playbackChoice(screen, target) -> AgentAction.Tap(row.id)
            else -> null
        }
    }

    fun localTab(screen: AgentScreen): AgentAction.Tap? {
        val press = steps.singleOrNull()?.user?.press ?: return null
        val page = screen.source
        if (resuming || press.hold || !goal.requestsCurrentControl() || goal.needsMoreThanSelection() ||
            page.requiresPerson() || page.editorSizes.isNotEmpty() || page.targets.any { it.editor }) return null
        val target = page.targets.singleOrNull { it.label.equals(press.label, true) } ?: return null
        if (target.selected || target.caption != null || target.mayChangeState() ||
            target.right <= target.left || target.bottom <= target.top ||
            !page.tabGroupContains(target, requireCollection = true)) return null
        val row = screen.items.singleOrNull { it.target == target } ?: return null
        if (row.tapDecision(goal, screen = page) != Decision.DIRECT || !canTap(screen, target)) return null
        return AgentAction.Tap(row.id, finishOnSelection = true)
    }

    // Bind a literal final verb only after the requested native tab is visibly selected.
    fun operationPreview(screen: AgentScreen, proposal: AgentAction.Open): AgentAction.Tap? {
        val tab = proposal.target ?: return null
        if (resuming || proposal.launchOnly || proposal.pointOnly || !proposal.app.equals(screen.app, true) ||
            steps.size !in 2..3 || steps.size == 3 && !steps.first().text.explicitLaunch(screen.app) ||
            pending.singleOrNull() != steps.last()) return null
        val visit = steps[steps.lastIndex - 1]
        if (!visit.nativeTab || !tab.equals(visit.selection, true) || !visit.holdsOn(screen) ||
            !tab.equals((visit.user.tabRequest ?: visit.text).explicitTab(screen.app), true)) return null
        val last = steps.last()
        val verb = last.user.operation ?: return null
        val request = last.text.trimEnd('.', '!').lowercase()
        if (verb == "play" || request != verb && request != "$verb it" || screen.source.requiresPerson() ||
            screen.source.editorSizes.isNotEmpty() || screen.source.targets.any { it.editor }) return null
        val target = screen.source.targets.singleOrNull { it.operation() == verb } ?: return null
        if (!target.label.equals(verb, true) || target.caption != null || target.clickAction != null ||
            target.listRow != null || target.checked != null || target.selected || target.hasDetails ||
            target.scrollable || target.draggable || target.right <= target.left || target.bottom <= target.top) return null
        val row = screen.items.singleOrNull { it.target == target } ?: return null
        if (row.tapDecision(goal, screen = screen.source) != Decision.REVIEW || !canTap(screen, target)) return null
        return AgentAction.Tap(row.id)
    }

    fun adviceOnly(action: AgentAction, page: AgentScreen? = null): Boolean {
        if (nextStep == null && steps.lastOrNull()?.kind == Kind.CONTROL) {
            return action !is AgentAction.Done && action !is AgentAction.Answer &&
                action !is AgentAction.Blocked && action != AgentAction.Wait
        }
        if (action is AgentAction.Tap && keypad != null) return page == null || keypad?.accepts(page, action) != true
        if (action is AgentAction.Done && keypad != null) return false
        if (action is AgentAction.Answer || action is AgentAction.Point || action == AgentAction.Inspect ||
            action == AgentAction.Wait || action is AgentAction.Blocked) return false
        if (action is AgentAction.Draft) return false
        val step = nextStep
        val words = controlLiteral.replace(step?.text ?: goal, " ")
        if (compose.containsMatchIn(words) || exclusion.containsMatchIn(words) || step?.user?.indirect == true) return true
        if (step == null) return false
        if (action is AgentAction.Launch && currentAppQuery != null) return true
        if (resultTopic != null) return action !is AgentAction.Scroll && action !is AgentAction.Tap &&
            action !is AgentAction.Type && action != AgentAction.Submit
        if (step.kind == Kind.OPEN_ITEM && action !is AgentAction.Tap) return true
        if (step.kind == Kind.READ && !step.text.asksForExplanation() &&
            (action == AgentAction.Apps || action is AgentAction.LocateApp)) return false
        if (step.text.isQuestion() || step.text.asksForExplanation()) return true
        if (action is AgentAction.Settings) {
            if (settingsQuestion) return false
            if (requestedSearch || step.kind == Kind.OTHER && placeScope.containsMatchIn(words)) return true
        }
        if (step.kind == Kind.READ) {
            // A preposition alone does not turn a question into a command.
            return action !is AgentAction.Open || action.target != null ||
                requestedSource?.matches(action.app) != true
        }
        if (step.kind != Kind.POINT) return false
        // Showing an icon or finding a row inside a named app can require navigation.
        val scoped = placeScope.containsMatchIn(controlLiteral.replace(step.text, " "))
        return when (action) {
            AgentAction.Apps, is AgentAction.LocateApp, is AgentAction.Scroll -> false
            is AgentAction.Open -> if (action.target == null) !scoped else !action.pointOnly
            is AgentAction.Tap, is AgentAction.DefaultApp -> !scoped
            else -> true
        }
    }

    fun summary(): String? {
        if (!compound && pending.none { it.issue != null }) return null
        return steps.take(AGENT_TURN_LIMIT).joinToString(" | ") {
            when {
                it.observed != null -> "Observed: " + it.observed
                it.issue != null -> "Unverified: " + it.text + " (" + it.issue + ")"
                else -> "Pending: " + it.text
            }
        }
    }

    fun checkedLaunch(action: AgentAction.Launch, previous: PreviousExchange? = null): AgentAction.Launch {
        if (action is AgentAction.DefaultApp && action.launchOnly) {
            if (nextStep?.user?.destination != null) return action.copy(launchOnly = false)
            val destination = goal.launchDestination()
            if (destination != null) return action.copy(launchOnly = destination == action.handler.destination)
            if (needsMore() || !goal.samePlace(action.handler.tool) && !requestsVisit(action.handler.tool))
                return action.copy(launchOnly = false)
        }
        if (action is AgentAction.Search) {
            val exact = !action.resultsOnly && action.request == (resumed ?: goal).publicRequest()
            return action.copy(resultsOnly = (action.resultsOnly || exact) && canStopAtResults())
        }
        if (action is AgentAction.AppSearch) {
            return action.copy(resultsOnly = if (action.resultsOnly) canStopAtResults() else resultsOnly(action.query))
        }
        if (action !is AgentAction.Open || action.target != null) return action
        // History can narrow what counts as completion, never supply a destination or an approval.
        if (resuming) {
            val task = previous?.interruptedTask()
            val app = task?.goal?.requestedLaunchLabel()
            val interruptedOpen = task?.status == ExchangeStatus.INTERRUPTED && app != null &&
                (app.equals(action.app, true) || app.startsWith("my ", true) && app.endsWith(" app", true)) &&
                !AgentProgress(task.goal).needsMore()
            return action.copy(launchOnly = action.launchOnly && interruptedOpen)
        }
        if (!compound && nextStep?.kind == Kind.POINT && visiblePosition == null) {
            val scope = destinationSuffix.find(goal)
            if (scope != null && scope.groupValues[1].let { it.samePlace(action.app) || it.namesApp(action.app) }) {
                goal.take(scope.range.first).trimEnd().pointedLabel()?.let { label ->
                    return action.copy(target = label, pointOnly = true, launchOnly = false)
                }
            }
        }
        nextStep?.user?.destination?.let { destination ->
            val label = destination.name.takeIf {
                destination.app.equals(action.app, true) && validAppName(it) && it.safeActionLabel()
            }
            return action.copy(target = label, launchOnly = false)
        }
        val tab = goal.explicitTab(action.app) ?: nextStep?.text?.explicitTab(action.app)
            ?: pending.getOrNull(1)?.user?.tabRequest?.explicitTab(action.app)
        if (tab != null) return action.copy(target = tab, launchOnly = false)
        if (goal.explicitLaunch(action.app) || pending.singleOrNull()?.text?.explicitLaunch(action.app) == true)
            return action
        if (action.launchOnly && !compound) goal.launchDestination()?.let {
            return action.copy(launchOnly = it.title.equals(action.app, true) || it.chineseName == action.app)
        }
        if (needsMore() || goal.mentions("tab") || !goal.samePlace(action.app) && !requestsVisit(action.app))
            return action.copy(launchOnly = false)
        return action
    }

    private fun needsMore() = compound || steps.any { it.kind != Kind.VISIT }

    fun resultsOnly(query: String) = (singleLocalSearch || searchOnly.containsMatchIn(goal)) &&
        focusedQuery(null).equals(query, true) && canStopAtResults()

    private fun canStopAtResults(): Boolean {
        if (resultTopic != null) return false
        val work = pending
        val last = work.lastOrNull() ?: return steps.isEmpty()
        if (newestRequest.containsMatchIn(controlLiteral.replace(last.text, " "))) return false
        if (work.size == 1) return last.kind == Kind.SEARCH || last.kind == Kind.VISIT
        return work.size == 2 && work.first().kind == Kind.VISIT && last.kind == Kind.SEARCH
    }

    fun requestsVisit(label: String) = nextStep?.user?.requestsVisit(label) == true

    fun conflictingApp(app: LaunchableApp, installed: List<LaunchableApp>): Boolean {
        val request = (nextStep?.text ?: goal).launchClause()
        return installed.any { it != app && request.supplies(it.label) }
    }

    fun openDecision(label: String, appLabels: List<String> = emptyList()): Decision {
        if (nextStep?.user?.indirect == true) return Decision.MANUAL
        if (requestedSource != null) return when {
            !requestedSource.matches(label) -> Decision.MANUAL
            resuming || !goal.supplies(label) -> Decision.REVIEW
            else -> Decision.DIRECT
        }
        if (!goal.supplies(label) && !goal.explicitLaunch(label)) return Decision.REVIEW
        val clause = nextStep?.text ?: goal
        val instruction = controlLiteral.replace(clause, " ")
        val destination = destinationSuffix.find(instruction)?.groupValues?.get(1)
        val scoped = destination?.let { it.samePlace(label) || it.namesApp(label) } == true
        if (!scoped && clause.requestsTyping(label)) return Decision.MANUAL
        if (!hasRequestedSteps) return if (goal.samePlace(label) || goal.explicitLaunch(label))
            Decision.DIRECT else Decision.REVIEW
        val current = nextStep ?: return Decision.REVIEW
        if (current.kind == Kind.READ) return Decision.REVIEW
        if (current.kind == Kind.SEARCH) return searchDestination(label, focusedQuery(null).orEmpty(), appLabels)
        if (appLabels.isNotEmpty() && !resuming && current === steps.first() &&
            !compose.containsMatchIn(clause) && !exclusion.containsMatchIn(clause) &&
            current.user.namesLocation(label, appLabels)) return Decision.DIRECT
        if (current.user.destination != null && current.text.requestedLaunchLabel()?.equals(label, true) == false) {
            return Decision.REVIEW
        }
        if (requestsVisit(label)) return Decision.DIRECT
        if (!current.text.supplies(label) && pending.drop(1).any { it.text.supplies(label) }) return Decision.MANUAL
        // Naming a control or a value does not select an app.
        return if (current.kind != Kind.VISIT && scoped) Decision.DIRECT else Decision.REVIEW
    }

    private val activeSearch: Step? get() {
        val step = nextStep ?: return null
        return when (step.kind) {
            Kind.SEARCH -> step
            Kind.VISIT -> pending.getOrNull(1)?.takeIf {
                it.kind == Kind.SEARCH && step.user.destination == null && step.user.tabRequest == null &&
                    step.selection == null && !step.text.mentions("tab") &&
                    (step.user.launchLabel != null || validAppName(step.text) &&
                        !visitVerb.containsMatchIn(step.text))
            }
            else -> null
        }
    }
    val requestedSearch get() = activeSearch != null
    val currentAppQuery get() = (nextStep?.user?.command as? ControlStep.Search)?.text

    val singleLocalSearch get() = !resuming && !compound && currentAppQuery != null

    fun localSearch(page: AgentScreen): AgentAction.Type? {
        if (!singleLocalSearch) return null
        val query = currentAppQuery ?: return null
        val field = page.emptySearchField() ?: return null
        if (field.label.lowercase() !in searchLabels ||
            field.entryDecision(goal, query, page.app, startedHere = true, submit = true, progress = this) != Decision.DIRECT)
            return null
        return AgentAction.Type(field.id, query, submit = true)
    }

    // An illustration may name a verb or a control without asking Android to operate it.
    fun canOfferPaper(edit: Boolean): Boolean {
        if (resuming || resultTopic != null) return false
        if (goal.requestsIllustration()) return true
        if (pending.isEmpty()) return steps.isEmpty() && !goal.screenAdviceOnly()
        return edit && !compound && nextStep?.kind == Kind.OTHER && !goal.riskyControl()
    }

    fun drawingCompletesGoal() = objective.satisfiedOn(null) &&
        steps.drop(1).none { it.observed == null && it.kind != Kind.OTHER }

    fun acceptsEntry(text: String, app: String, namedApps: List<String>): Boolean {
        val step = nextStep
        val clause = step?.text ?: goal
        if (step?.kind == Kind.CONTROL && !clause.requestsTyping(text)) return false
        if (!clause.supplies(text)) return false
        val destinations = namedApps.filter { clause.supplies(it) && !text.supplies(it) }
        return destinations.isEmpty() || destinations.singleOrNull()?.samePlace(app) == true
    }

    // A later app name cannot authorize the current query. Only an adjacent visit can supply context.
    fun searchDestination(name: String, query: String, appLabels: List<String> = emptyList()): Decision {
        // A local search never authorizes an app launch or a public query.
        if (currentAppQuery != null) return Decision.MANUAL
        val search = activeSearch
        if (search?.user?.indirect == true || unresolvedTopic(search, query)) return Decision.MANUAL
        if (search == null && steps.any { it.kind in setOf(Kind.SEARCH, Kind.CONTROL, Kind.VISIT, Kind.STATE, Kind.NAVIGATE) })
            return Decision.MANUAL
        if (search == null) {
            if (goal.samePlace(name) && steps.isEmpty()) return Decision.DIRECT
            return if (goal.supplies(name)) Decision.MANUAL else Decision.REVIEW
        }
        val prior = steps.getOrNull(steps.indexOf(search) - 1)?.takeIf { it.kind == Kind.VISIT }
        val visit = prior?.user?.destination?.app ?: prior?.user?.tabRequest?.let {
            steps.getOrNull(steps.indexOf(prior) - 1)?.text?.requestedLaunchLabel()
        } ?: prior?.user?.launchLabel
        // A single native search can include a pending launch only in that same app.
        if (prior != null && prior === nextStep && !prior.user.requestsVisit(name)) return Decision.MANUAL
        val clause = search.text
        val words = controlLiteral.replace(clause, " ")
        val topic = searchTopic.find(words)
        val explicit = topic?.groups?.get(1)?.value
            ?: destinationSuffix.find(words)?.groupValues?.get(1)?.takeUnless(query::supplies)
        if (explicit != null && !genericPlace.matches(explicit)) {
            // A qualified app name can never authorize sending its query to a web provider.
            if (appLabels.isNotEmpty()) {
                val matches = appLabels.filter { explicit.samePlace(it) || explicit.namesApp(it) }
                if (matches.isNotEmpty())
                    return if (matches.singleOrNull().equals(name, true)) Decision.DIRECT else Decision.MANUAL
            }
            return if (explicit.samePlace(name)) Decision.DIRECT else Decision.MANUAL
        }
        if (topic == null && words.supplies(name) && !query.supplies(name) &&
            words.namesSearchDestination(name, query)) return Decision.DIRECT
        if (visit != null) return if (visit.samePlace(name)) Decision.DIRECT else Decision.MANUAL
        if (prior?.user?.requestsVisit(name) == true) return Decision.DIRECT
        return if (goal.supplies(name)) Decision.MANUAL else Decision.REVIEW
    }

    // Only an explicit literal can turn a reference into a search title.
    private fun unresolvedTopic(step: Step?, query: String): Boolean {
        if (!query.isRelativeName() && step?.user?.query?.isRelativeName() != true) return false
        return controlLiteral.findAll(step?.text ?: goal).none { it.value.drop(1).dropLast(1).equals(query, true) }
    }

    // Keep the risk of the original topic even if the planner omits or joins words.
    fun queryDecision(query: String): Decision {
        if (!acceptsQuery(query)) return Decision.MANUAL
        val outbound = query.searchDecision()
        if (outbound == Decision.MANUAL) return outbound
        val step = activeSearch ?: return outbound
        val topic = step.user.query ?: return outbound
        val original = topic.searchDecision()
        if (original != Decision.DIRECT) return original
        if (!step.user.keepsTopic(query)) return Decision.REVIEW
        return outbound
    }

    // Other clauses can name different topics. An earlier request remains bound to its own query.
    fun acceptsQuery(query: String): Boolean {
        val step = activeSearch
        if (step?.user?.indirect == true || unresolvedTopic(step, query)) return false
        currentAppQuery?.let { return it == query }
        if (resultTopic != null) return resultTopic.equals(query, true)
        if (step == null) return true
        if (!step.text.supplies(query) || step.request?.query?.equals(query, true) == false) return false
        if (step.user.joinedTopic && !step.user.ranked && !step.user.query.equals(query, true)) return false
        val topic = searchTopic.find(step.text)?.groupValues?.get(2)
        if (topic != null && !topic.supplies(query)) return false
        val quotes = controlLiteral.findAll(step.text).map { it.value.drop(1).dropLast(1) }
        if (quotes.any { it.equals(query, true) }) return true
        return !searchVerb.matches(query) && !newestRequest.matches(query) && !filler.matches(query) &&
            quotes.none { it.supplies(query) }
    }

    // The focused field is opaque. Only compare it with a topic from this request.
    fun focusedQuery(entered: String?): String? {
        val step = nextStep?.takeIf { it.kind == Kind.SEARCH } ?: return null
        return (entered ?: step.user.query)?.takeIf(::acceptsQuery)
    }

    private fun documentRequest(): Step? {
        val work = pending
        if (work.size != 2 || work[1].kind != Kind.READ) return null
        return work.first().takeIf { it.kind == Kind.SEARCH && !it.user.ranked }
    }

    fun documentToRead(before: AgentScreen, target: ControlTarget): String? {
        val step = documentRequest() ?: return null
        if (!target.clickable || !target.label.isDocumentName() || !step.matchesResult(before, target)) return null
        return target.label
    }

    // A fresh, user-confirmed viewer may account for finding the document, never for its contents.
    fun openedDocument(title: String, fresh: AgentScreen): Boolean {
        val window = SelectionSource(fresh.source.windowId, fresh.source.packageName)
        val step = if (documentWindow == null) documentRequest() else {
            if (window != documentWindow || pending.singleOrNull()?.kind != Kind.READ) return false
            steps.lastOrNull { it.observed != null }?.takeIf { it.kind == Kind.SEARCH && it.title == title }
        } ?: return false
        val heading = fresh.requestedDocument(step.text, title) ?: return false
        if (heading.actionable || heading.caption != null || !fresh.evidence(title)) return false
        documentWindow = window
        step.title = title
        step.observed = "opened " + title
        return true
    }

    fun acceptObjective(plan: AgentObjective): Boolean {
        val options = plan.requirements.mapNotNull { it.option }
        if (options.isNotEmpty()) {
            val proposed = options.singleOrNull() ?: return false
            val explicit = steps.mapNotNull { it.user.option }.singleOrNull { it.label.equals(proposed.label, true) }
            if (explicit != null) {
                if (explicit.enabled != proposed.enabled) return false
            } else if (resuming || compound || nextStep?.kind?.let { it != Kind.OTHER } == true ||
                goal.hasTimingCondition() || goal.riskyControl() || goal.screenAdviceOnly() ||
                !proposed.compatibleWith(goal)) return false
        }
        if (!objective.accept(plan)) return false
        if (options.isNotEmpty() || plan.requirements.any {
                it.check == EvidenceKind.TRANSITION || it.check == EvidenceKind.SELECTED
            }) requireEvidence()
        return true
    }

    fun requireEvidence() {
        if (steps.isEmpty() && goal.isNotBlank())
            steps.add(Step(UserStep(goal, Kind.OTHER, null)).apply { issue = "check the requested outcome" })
    }

    fun arrived(action: AgentAction.Launch, label: String, screen: AgentScreen) {
        if (screen.app.equals(label, true)) objective.verified(EvidenceKind.APP, label)
        if (!action.launchOnly) requireEvidence()
        val next = nextStep
        if (next?.kind == Kind.VISIT && next.user.destination == null &&
            goal.explicitTab(label)?.let(next.text::supplies) != true &&
            (requestsVisit(label) || action is AgentAction.DefaultApp && action.handler.isNamedIn(next.text))) {
            next.observed = "opened $label"
        }
        observe(screen)
    }

    fun canSuggestTab() = !resuming && !compound && nextStep?.kind == Kind.OTHER &&
        taskInApp.matches(goal) && !goal.requestsChange() && !goal.riskyControl() && !goal.needsMoreThanSelection()

    fun tabRequest(app: String, label: String): String? {
        val step = nextStep
        val request = step?.user?.tabRequest ?: step?.text?.takeIf { it.explicitTab(app) != null } ?: goal
        return request.takeIf { !resuming && it.explicitTab(app).equals(label, true) }
    }

    fun holdsSelection(screen: AgentScreen) = steps.lastOrNull { it.observed != null }?.holdsOn(screen) != false

    // A visible row is sufficient for "scroll until", even if the row is also a button.
    fun scrollEvidence(screen: AgentScreen, quote: String) = allObserved && steps.lastOrNull()?.let {
        it.user.scroll?.label.equals(quote, true) && it.holdsOn(screen)
    } == true

    fun observe(screen: AgentScreen) {
        objective.observe(screen)
        val current = nextStep ?: return
        val arrival = interrupted?.arrival
        val confirmedVisit = arrival != null && arrival.source.windowId == screen.source.windowId &&
            arrival.source.packageName == screen.source.packageName && arrival.app.label == screen.app &&
            current.user.destination == null && current.text.explicitLaunch(screen.app)
        val atSource = readingPackage == screen.source.packageName && requestedSource?.matches(screen.app) == true
        if (current.kind == Kind.VISIT && (current.text.equals(screen.app, true) || confirmedVisit || atSource)) {
            current.observed = "already in " + screen.app
        }
        val step = nextStep ?: return
        if (step.kind == Kind.STATE || step.kind == Kind.CONTROL || step.kind == Kind.READ ||
            step.kind == Kind.SEARCH && step.request == null) {
            val prior = steps.lastOrNull { it.observed != null }
            if (prior != null && !prior.holdsOn(screen)) {
                prior.observed = null
                return
            }
            step.user.scroll?.label?.let { label ->
                if (step.listWindow == null) step.listWindow = SelectionSource(screen.source.windowId, screen.source.packageName)
                if (step.holdsOn(screen)) step.observed = "visible $label"
                else step.issue = "scroll until the requested label is visible"
            }
            return
        }
        if (step.kind != Kind.VISIT && step.kind != Kind.OTHER) return
        val tab = (step.user.tabRequest ?: step.text).explicitTab(screen.app)
        val requireGroup = step.user.destination?.tab == true || step.nativeTab || tab != null &&
            screen.source.targets.any { it.label.equals(tab, true) && screen.source.tabGroupContains(it) }
        if (step.selectedPackage != null && step.selectedPackage != screen.source.packageName ||
            step.user.destination?.app?.equals(screen.app, true) == false ||
            tab == null && (step.user.tabRequest != null || requireGroup)) return
        val selected = screen.items.filter {
            it.target.selected && it.target.label == it.label && !it.target.editor &&
                !it.label.equals(screen.app, true) && (tab == null ||
                it.label.equals(tab, true) && (!requireGroup || screen.source.tabGroupContains(it.target)))
        }
        val label = selected.map { it.label }.distinct().singleOrNull(step.user::namesSelection) ?: return
        val target = screen.selectedControl(label) ?: return
        step.selectedPackage = screen.source.packageName
        step.nativeTab = screen.source.tabGroupContains(target)
        step.selection = label
        step.observed = "selected $label"
        // A verified visit is historical. A requested final selection must still hold.
        objective.verified(EvidenceKind.VISITED, label)
    }

    fun results(request: PendingSearch?, screen: AgentScreen?) {
        if (request != null && steps.any { it.observed != null && it.request?.receipt === request.receipt }) return
        if (objective.snapshot != null && request != null && screen != null && request.verifiedOn(screen) &&
            !screen.emptyResults() && !screen.searchInProgress() && acceptsQuery(request.query) &&
            activeSearch?.user?.keepsTopic(request.query) != false) {
            objective.verifiedSearch(EvidenceKind.RESULTS, request)
        }
        val step = nextStep ?: return
        if (request == null || step.kind != Kind.SEARCH || !acceptsQuery(request.query)) return
        if (step.request?.packageName != request.packageName) {
            step.panel = null
            step.rejected = null
        }
        step.request = request
        val following = pending.getOrNull(1)
        step.issue = when {
            // When both sites use the same browser, the earlier results still match the query.
            repeatedSearch != null && (request.web != repeatedSearch || priorSearch?.changedApp(request.packageName) != true) ->
                "could not verify the new destination"
            request.scopedMiss(screen) -> "no matches in the last collection"
            request.input == PendingSearch.Input.MISSING -> "query not entered"
            !step.user.keepsTopic(request.query) -> "submitted topic differs from the request"
            screen?.source?.packageName == request.packageName && screen.emptyResults() -> "no matching results"
            screen == null || !request.verifiedOn(screen) -> "results not visible"
            resultTopic != null -> "point out the single matching title"
            following?.kind == Kind.STATE || following?.kind == Kind.READ && !following.user.aboutList || step.user.ranked -> {
                val matches = screen.matchingResults(request.query, step.user.ranked, step.user.qualifiers)
                if (step.user.ranked && matches.size == 1) objective.verifiedSearch(EvidenceKind.LATEST, request)
                when {
                    matches.isEmpty() && step.user.ranked -> "check the result and its sort order"
                    matches.isEmpty() -> "check the matching result"
                    following?.kind == Kind.STATE -> "select a matching result before acting"
                    step.user.ranked -> "verify the newest matching title"
                    else -> "open a matching result before answering"
                }
            }
            else -> null
        }
        if (step.issue == null) step.observed = "results for " + request.query
    }

    private fun Step.panelOn(screen: AgentScreen) = panel?.takeIf {
        it.source.packageName == screen.source.packageName && it.source.windowId == screen.source.windowId
    }?.role

    private fun Step.refinement(screen: AgentScreen, target: ControlTarget): ResultControl? {
        if (!user.ranked || request?.let { it.packageName != screen.source.packageName } == true) return null
        return screen.resultControl(target, panelOn(screen), request?.verifiedOn(screen) == true)
    }

    fun orderChoices(screen: AgentScreen?): OrderChoices? {
        if (screen == null || nextStep?.panelOn(screen) !in setOf(ResultControl.ORDER, ResultControl.OPTIONS)) return null
        return screen.missingNewestChoice()
    }

    // Give the planner one opportunity to correct an unverified choice on this page.
    fun repeatedOrderRejection(screen: AgentScreen, target: ControlTarget): Boolean {
        val step = nextStep?.takeIf { it.user.ranked } ?: return false
        val last = step.rejected
        step.rejected = screen to target.label
        return last != null && last.second == target.label && screen.source.sameApp(last.first.source) &&
            screen.sameRows(last.first)
    }

    // A page of results is distinct from the item the user wanted.
    fun canTap(before: AgentScreen, target: ControlTarget): Boolean {
        val next = nextStep ?: return true
        if (requiresTiming(target)) return false
        if (proposedTransition(target)) {
            return !goal.hasTimingCondition() && before.source.targets.singleOrNull {
                it.label.equals(target.label, true)
            } == target && target.available && target.clickable && !target.editor && !target.checkable
        }
        if (resultTopic != null) return before.resultControl(target, null, results = false) == ResultControl.SEARCH &&
            matchingTitles(before).isEmpty()
        if (next.kind == Kind.READ && target.mayChangeState()) return false
        val option = requestedOption
        if (option == null && pending.any { it.user.option?.label.equals(target.label, true) }) return false
        if (option != null && (target.checked != null || target.label.equals(option.label, true)))
            return option.target(before) == target && target.checked != option.enabled
        if (next.kind == Kind.POINT && (next.position != null || next.text.supplies(target.label) || target.mayChangeState()))
            return false
        if (next.position != null && next.title == null) return next.matchesResult(before, target)
        if (target.listRow != null && next.user.requestedClip != null && next.user.operation == "play" ||
            target.mediaDescription != null && (next.kind == Kind.STATE || next.kind == Kind.SEARCH))
            return playbackChoice(before, target)
        val operation = target.operation()
        if (next.position != null && operation != "play") return false
        if (next.kind == Kind.STATE && operation != null && operation != next.user.operation) return false
        if (needsTransition(target) && (next.kind != Kind.STATE ||
            !hasRequestedTitle(before) ||
            before.source.targets.count { it.clickable && it.label.equals(target.label, true) } != 1)) return false
        if (next.refinement(before, target) != null) return true
        val position = pending.getOrNull(1)?.position
        if (next.kind == Kind.SEARCH && position != null && (target.listRow != null ||
                next.request?.query?.let(target.label::supplies) == true) && before.orderedItem(position) != target) return false
        if (target.label.isDocumentName() && documentRequest() != null) return documentToRead(before, target) != null
        if (next.user.ranked) return next.matchesResult(before, target)
        val request = next.request ?: return true
        if (!target.label.supplies(request.query) || target.node.navigationRole()) return true
        return request.verifiedOn(before)
    }

    private fun Step.matchesResult(before: AgentScreen, target: ControlTarget): Boolean {
        val clip = if (kind == Kind.SEARCH) pending.getOrNull(1)?.user?.requestedClip else user.requestedClip
        if (clip != null && !clip.equals(target.label, true)) return false
        if (position != null) {
            val scope = destinationSuffix.find(text)?.groupValues?.get(1)
            if (scope != null && !scope.samePlace(before.app) && !scope.namesApp(before.app)) return false
            return title == null && before.orderedItem(position) == target
        }
        if (kind == Kind.STATE) {
            return user.operation == "play" && title == null && (target.mediaDescription != null || target.listRow != null) &&
                user.requestedClip.equals(target.label, true) && !before.source.requiresPerson() &&
                target.available && target.clickable && !target.editor && before.items.any { it.target == target } &&
                before.source.targets.singleOrNull { it.label.equals(target.label, true) } == target
        }
        if (kind != Kind.SEARCH) return false
        if (request?.verifiedOn(before) == false) return false
        // A submitted query cannot disambiguate two files with the same spoken name.
        if (target.label.isDocumentName() && documentRequest() === this &&
            before.requestedDocument(text, target.label) != target) return false
        val ordinal = pending.getOrNull(1)?.position
        if (ordinal != null && before.orderedItem(ordinal) != target) return false
        if (request == null && user.ranked && user.qualifiers.isNotEmpty())
            return target in before.matchingResults(user.qualifiers.first(), true, user.qualifiers)
        val query = request?.query ?: text.requestedTitle(target.label) ?: return false
        if (request == null && before.source.targets.count { text.requestedTitle(it.label).equals(query, true) } != 1)
            return false
        return target in before.matchingResults(query, user.ranked, user.qualifiers)
    }

    private fun Step.playback() = when (kind) {
        Kind.STATE -> this
        Kind.SEARCH -> pending.getOrNull(1)
        else -> null
    }?.takeIf { it.user.operation == "play" }

    fun playbackChoice(before: AgentScreen, target: ControlTarget): Boolean {
        val step = nextStep ?: return false
        return step.playback()?.user?.timed == false && step.matchesResult(before, target) &&
            !ambiguousPlayback(before, target)
    }

    // Only the user's words or verified ordering can break a tie between playable rows.
    fun ambiguousPlayback(before: AgentScreen, target: ControlTarget): Boolean {
        val step = nextStep?.takeIf { it.kind == Kind.SEARCH && !it.user.ranked } ?: return false
        val play = step.playback()?.takeIf { it.position == null } ?: return false
        val query = step.request?.query ?: return false
        if (!target.clickable || !target.label.supplies(query)) return false
        val matches = before.matchingResults(query, ranked = false).filter {
            it.clickable && (play.user.requestedClip == null || it.label.equals(play.user.requestedClip, true))
        }
        return matches.size > 1 && target in matches
    }

    fun resultDecision(before: AgentScreen, target: ControlTarget): Decision? {
        val step = nextStep ?: return null
        if (step.kind == Kind.OPEN_ITEM) {
            if (!step.matchesResult(before, target)) return Decision.MISSING
        } else if (!playbackChoice(before, target)) return null
        if (resuming || step.title != null ||
            step.kind == Kind.SEARCH && step.request?.verifiedOn(before) != true) return Decision.REVIEW
        return Decision.DIRECT
    }

    fun directPlayback(before: AgentScreen, target: ControlTarget): Boolean {
        val step = nextStep ?: return false
        if (resuming || step.kind != Kind.STATE || step.user.operation != "play" || step.user.timed ||
            target.operation() != "play" || target.label.operationSubject() != null) return false
        return acceptsButton(before, target, hold = false) && canTap(before, target)
    }

    fun directOrder(before: AgentScreen, target: ControlTarget) = !resuming &&
        nextStep?.refinement(before, target) == ResultControl.NEWEST && target.checked == null

    fun selectedResult(before: AgentScreen, after: AgentScreen, target: ControlTarget): Boolean {
        val step = nextStep ?: return false
        if (before.source.packageName != after.source.packageName || after.source.requiresPerson()) return false
        val control = step.refinement(before, target)
        step.rejected = null
        step.panel = if (control != null && control != ResultControl.SEARCH && control != ResultControl.APPLY &&
            after.hasUpdate(before)) Panel(control, SelectionSource(after.source.windowId, after.source.packageName)) else null
        if (control != null || !step.matchesResult(before, target)) return false
        if (step.kind == Kind.OPEN_ITEM && !itemEvidence(after, target.label)) return false
        val reading = step.kind == Kind.SEARCH && pending.getOrNull(1)?.kind == Kind.READ
        if (!reading && !before.source.sameApp(after.source)) return false
        val title = if (after.evidence(target.label)) target.label else {
            val name = step.text.requestedTitle(target.label)
            if (!reading || name == null || !after.evidence(name)) return false
            name
        }
        step.title = title
        if (step.kind == Kind.OPEN_ITEM) {
            step.observed = "opened " + title
            return false
        }
        if (step.kind == Kind.SEARCH) step.observed = "selected " + target.label
        val next = nextStep ?: return false
        if (next === step || next.position != null) {
            next.title = target.label
            next.issue = "selected " + target.label + ", check playback"
        }
        return next.user.operation == "play"
    }

    fun hasRequestedTitle(screen: AgentScreen): Boolean {
        val current = nextStep
        val title = current?.user?.requestedClip ?: current?.title ?: steps.lastOrNull { it.observed != null }?.title
        return title == null || screen.evidence(title)
    }

    val backDestination get() = nextStep?.user?.navigation?.destination

    fun navigated(key: SystemNavigation, keyboardOnly: Boolean = false, destination: String? = null): Boolean {
        val step = nextStep ?: return false
        val navigation = step.user.navigation ?: return false
        val requested = navigation.key
        if (keyboardOnly) {
            if (requested != SystemNavigation.HIDE_KEYBOARD &&
                !(key == SystemNavigation.BACK && navigation.acceptsKeyboard)) return false
            step.observed = SystemNavigation.HIDE_KEYBOARD.tool
        } else {
            if (requested != key || key == SystemNavigation.BACK &&
                backDestination?.equals(destination, true) == false) return false
            step.observed = key.tool
        }
        return true
    }

    fun acceptsGesture(before: AgentScreen, action: AgentAction): Boolean {
        val step = nextStep ?: return steps.lastOrNull()?.user?.scroll == null
        if (step.kind != Kind.CONTROL) return true
        step.user.scroll?.let { request ->
            return action is AgentAction.Scroll && action.direction == request.direction &&
                (step.listWindow == null || step.listWindow == SelectionSource(before.source.windowId, before.source.packageName)) &&
                (request.label == null || before.source.match(ControlStep.WaitFor(request.label)) == LabelMatch.ABSENT)
        }
        if (action is AgentAction.Drag) {
            val drag = step.user.command as? ControlStep.Drag ?: return true
            return before.item(action.from)?.label.equals(drag.source, true) &&
                before.item(action.to)?.label.equals(drag.destination, true)
        }
        return step.text.acceptsMovement(before, action)
    }

    fun acceptsButton(
        before: AgentScreen, target: ControlTarget, hold: Boolean, visualReview: Boolean = false
    ): Boolean {
        if (referencedTap != null) return !hold && refersTo(before, target)
        if (target.visualOnly) return !hold && permitsIcon(before)
        val step = nextStep ?: return steps.lastOrNull()?.user?.scroll == null
        if (step.user.scroll != null) return false
        if (step.kind == Kind.STATE && step.user.operation != null && target.operation() == step.user.operation &&
            step.title == null && step.position == null && target.mediaDescription == null) {
            return !hold && before.matchesOperation(step.text, target, step.user.operation)
        }
        val requested = step.user.press ?: return true
        if (hold != requested.hold) return false
        if (before.matchesRequestedControl(requested.label, target)) return true
        // Only an exact, reviewed hold may use a condition grounded in the current frame.
        if (!hold || !visualReview || compound || resuming || !target.longClickable ||
            !target.label.safeActionLabel() || target.operation() != null || step.user.timed) return false
        val name = requested.label.substringBefore(" if ", "")
        return name.isNotEmpty() && before.matchesRequestedControl(name, target) &&
            before.source.targets.none { it != target && it.actionable && it.label.isNotBlank() &&
                requested.label.supplies(it.label) }
    }

    fun changed(action: AgentAction, before: AgentScreen, summary: String) {
        val step = nextStep?.takeIf { it.kind == Kind.CONTROL } ?: return
        if (!acceptsGesture(before, action)) return
        step.user.scroll?.let { request ->
            step.listWindow = SelectionSource(before.source.windowId, before.source.packageName)
            step.moves++
            if (request.label != null) return
            if (step.moves < request.count) {
                step.issue = "${request.count - step.moves} scrolls remaining"
                return
            }
        }
        fun button(id: Int) = step.user.press != null && before.button(id)?.let {
            acceptsButton(before, it.target, action is AgentAction.Hold)
        } == true
        fun named(id: Int) = before.item(id)?.let { step.text.supplies(it.label) } == true
        fun position(id: Int) = before.item(id)?.label?.let { step.text.indexOf(it, ignoreCase = true) } ?: -1
        val matches = when (action) {
            is AgentAction.Tap -> button(action.id)
            is AgentAction.Hold -> button(action.id)
            is AgentAction.Drag -> named(action.from) && named(action.to) && position(action.from) < position(action.to) &&
                (step.text.mentions("drag") || step.text.mentions("move"))
            is AgentAction.Type -> step.text.requestsTyping(action.text)
            is AgentAction.Swipe -> step.text.mentions("swipe")
            is AgentAction.Scroll -> step.user.scroll != null || step.text.mentions("scroll")
            else -> false
        }
        if (matches) step.observed = "$summary changed the screen"
    }

    fun permitsIcon(page: AgentScreen): Boolean {
        if (resuming || compound || nextStep?.kind != Kind.CONTROL || goal.hasTimingCondition() ||
            goal.requestsChange() || goal.riskyControl() || goal.operation() != null) return false
        val tap = controlSteps(goal)?.singleOrNull() as? ControlStep.Tap ?: return false
        if (tap.hold || !tap.label.safeIconName()) return false
        return page.source.targets.none { target ->
            target.label.riskyControl() || target.label.isNotBlank() &&
                (target.clickable && tap.label.mentions(target.label) || target.label.equals(tap.label, true))
        }
    }

    // An unfamiliar phrasing can still name an exact option that visibly changed.
    fun selected(label: String) {
        val step = nextStep ?: return
        if (!resuming && !compound && step.kind == Kind.OTHER && !goal.requestsChange() &&
            step.user.namesSelection(label)) {
            step.observed = "selected $label"
            step.selection = label
        }
    }

    val proposedOption get() = nextStep?.kind == Kind.OTHER && objective.snapshot?.requirements?.any {
        it.option != null && it.status != "verified"
    } == true

    val requestedOption: CheckedOption? get() = nextStep?.user?.option ?: if (proposedOption)
        objective.snapshot?.requirements?.singleOrNull { it.option != null }?.option else null

    fun confirmed(option: CheckedOption, page: AgentScreen) {
        if (requestedOption != option) return
        objective.confirmed(option, page)
        nextStep?.observed = option.label + if (option.enabled) " is on" else " is off"
    }

    // A model can request an inverse check for unfamiliar wording. It still needs a reviewed tap.
    fun proposedTransition(target: ControlTarget) = !resuming && !compound &&
        nextStep?.kind == Kind.OTHER && !goal.requestsChange() && !goal.riskyControl() &&
        target.operation() != null && objective.expectsTransition(target.label)

    fun needsTransition(target: ControlTarget): Boolean {
        val operation = target.operation() ?: return false
        return proposedTransition(target) || steps.any { it.observed == null && it.user.operation == operation }
    }

    fun requiresTiming(target: ControlTarget): Boolean {
        val step = nextStep ?: return false
        if (step.playback()?.user?.timed == true && target.clickable && !target.isSearchControl()) return true
        return step.user.timed && target.mayChangeState()
    }

    fun transitioned(target: ControlTarget, result: String, playback: Boolean = false) {
        objective.verified(EvidenceKind.TRANSITION, target.label)
        nextStep?.takeIf { !it.user.timed && it.user.operation != null &&
            (it.user.operation == target.operation() || playback && it.user.operation == "play") }
            ?.observed = target.label + " to " + result
    }

    fun canAnswer(text: String, progressed: Boolean): Boolean {
        if (!objective.complete && !text.endsWith('?') && !text.endsWith('？')) return false
        if (keypad != null && !text.endsWith('?') && !text.endsWith('？')) return false
        // A language or format after "in" can look like a destination.
        if (!progressed && !compound && !resuming) {
            if (compose.containsMatchIn(goal)) return !completion.containsMatchIn(text)
            // A preposition alone can also describe a unit, place or topic.
            if (steps.singleOrNull()?.kind == Kind.OTHER && taskInApp.matches(goal) &&
                !goal.requestsChange() && !goal.riskyControl() && !completion.containsMatchIn(text) &&
                !claim.containsMatchIn(text)) return true
        }
        if (steps.isEmpty()) return !progressed && !claim.containsMatchIn(text) && !completion.containsMatchIn(text)
        if (pending.isNotEmpty() && pending.all { it.kind == Kind.READ }) return !completion.containsMatchIn(text)
        if (claim.containsMatchIn(text)) return false
        if (text.endsWith('?') || text.endsWith('？')) return true
        if (pending.all { it.kind == Kind.POINT } && goal.mentions("where")) return true
        return !progressed && steps.first().kind == Kind.VISIT && goal.mentions("show") &&
            steps.drop(1).all { it.kind == Kind.OTHER }
    }

    fun canFinish(screen: AgentScreen, quote: String, privateCheck: Boolean = false): Boolean {
        if (!objective.satisfiedOn(screen)) return false
        keypad?.let {
            return pending.singleOrNull()?.kind in setOf(Kind.READ, Kind.OTHER) &&
                it.checks(screen, quote) && (privateCheck || it.result(screen) == quote)
        }
        if (resultTopic != null || steps.isEmpty()) return false
        if (resuming && (resumed == null || steps.isEmpty() || !allObserved) || pending.any { it.user.needsAnswer || it.kind == Kind.STATE || it.kind == Kind.OPEN_ITEM || it.kind == Kind.CONTROL ||
                it.kind == Kind.POINT || it.kind == Kind.NAVIGATE }) return false
        if (pending.any { it.kind == Kind.READ } && pending.any { it.kind == Kind.SEARCH }) return false
        steps.lastOrNull()?.user?.destination?.let { destination ->
            if (!destination.app.equals(screen.app, true) || !destination.name.equals(quote, true) ||
                !screen.evidence(quote)) return false
            if (destination.tab && screen.items.none {
                    it.target.selected && it.label.equals(quote, true) && screen.source.tabGroupContains(it.target)
                }) return false
        }
        val tab = steps.lastOrNull()?.user?.tabRequest?.let { it.explicitTab(screen.app) ?: return false }
            ?: goal.explicitTab(screen.app)
        if (tab != null && (!tab.equals(quote, true) ||
                screen.items.none { it.target.selected && it.label.equals(tab, true) })) return false
        if (pending.isEmpty()) {
            val final = steps.lastOrNull()
            if (final?.user?.scroll?.label != null) return scrollEvidence(screen, quote)
            if (final?.kind == Kind.OPEN_ITEM && !screen.itemEvidence(final.text, quote)) return false
            if (final?.title?.equals(quote, true) == false || final?.selection?.equals(quote, true) == false ||
                !holdsSelection(screen)) return false
        }
        // One terminal quote cannot also establish an earlier visit or skipped instruction.
        if (pending.dropLast(1).any { it.kind == Kind.VISIT || it.kind == Kind.OTHER }) return false
        return pending.all { step ->
            when (step.kind) {
                Kind.READ -> privateCheck || screen.evidence(quote) && (!step.user.asksForInformation ||
                    steps.any { it.kind == Kind.SEARCH && it.observed != null && it.title != null })
                Kind.VISIT -> step.user.namesSelection(quote) && !quote.equals(screen.app, true)
                Kind.OTHER -> !quote.equals(screen.app, true) && step.user.namesSelection(quote) && screen.evidence(quote)
                Kind.SEARCH -> if (step.user.ranked) {
                    val request = step.request ?: return@all false
                    request.verifiedOn(screen) && screen.evidence(quote) &&
                        screen.matchingResults(request.query, ranked = true, qualifiers = step.user.qualifiers)
                            .singleOrNull()?.label.equals(quote, true)
                } else {
                    val place = destinationSuffix.find(controlLiteral.replace(step.text, " "))?.groupValues?.get(1)
                    pending.size == 1 && !searchOnly.containsMatchIn(step.text) && currentAppQuery == null &&
                        step.request == null && step.user.query.equals(quote, true) &&
                        (place == null || place.samePlace(screen.app) || place.namesApp(screen.app)) &&
                        !quote.equals(screen.app, true) && !searchVerb.matches(quote) && screen.evidence(quote)
                }
                else -> false
            }
        }
    }

    fun canPoint() = (pending.isNotEmpty() || goal.screenAdviceOnly()) && pending.all {
        it.kind == Kind.POINT || it.kind == Kind.READ && !it.user.needsAnswer && !it.user.asksForInformation
    }

    fun anotherPointAfter(summary: String): Boolean {
        val step = nextStep ?: return false
        if (step.kind != Kind.POINT || pending.drop(1).none { it.kind == Kind.POINT }) return false
        step.observed = summary
        return true
    }

    fun canPointAt(screen: AgentScreen, target: ControlTarget): Boolean {
        if (resultTopic != null) return matchingTitles(screen).singleOrNull() == target
        if (!canPoint()) return false
        val step = nextStep?.takeIf { it.kind == Kind.POINT } ?: return true
        if (step.position != null) return screen.orderedItem(step.position) == target
        val request = step.user.pointer ?: step.text
        if (step.user.pointer != null) {
            val exact = screen.source.targets.filter { it.label.equals(request, true) }
            if (exact.isNotEmpty() || request.none(Char::isLetter) || controlLiteral.containsMatchIn(step.text)) {
                return target.available && !target.editor && exact.singleOrNull() == target
            }
        }
        val named = screen.source.targets.filter {
            it.available && !it.editor && it.label.any(Char::isLetter) &&
                request.supplies(it.label) && !it.label.equals(screen.app, true)
        }
        // A descriptive reference can lack a literal label. Never substitute for a named control.
        val controls = named.filter { it.actionable || it.selected }.ifEmpty { named }
        return controls.isEmpty() || controls.singleOrNull() == target
    }

    fun canLocateApp(app: String): Boolean {
        if (canPoint()) {
            val step = nextStep ?: return true
            val scope = destinationSuffix.find(controlLiteral.replace(step.text, " "))?.groupValues?.get(1)
            return step.position == null && (scope == null || homeScreen.matches(scope))
        }
        val step = steps.singleOrNull() ?: return false
        val label = locateApp.matchEntire(step.text)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: return false
        return label.samePlace(app)
    }

    fun requestsNavigation(key: SystemNavigation) = nextStep?.user?.navigation?.key == key

    val allObserved get() = nextStep == null && objective.complete
}

internal class ReadingSource(private val name: String, val explicit: Boolean, val expression: KeypadInput?) {
    fun matches(label: String) = name.samePlace(label) || name.namesApp(label)
}

private val oneResult = Regex(
    """(?:(?:actually|instead|please) )?(?:find|locate|look for) (?:the )?(?:one|result|item|entry) (?:about|on|called|titled|named) (?:the )?(.+)""",
    RegexOption.IGNORE_CASE
)
private val filler = Regex("""(?:for|the|a|an|me|my)""", RegexOption.IGNORE_CASE)
internal fun String.requestsIllustration() = illustration.containsMatchIn(this)

private val illustration = Regex(
    """^(?:(?:can|could|would) you )?(?:please )?(?:draw|paint|sketch|illustrate|doodle|dibuja|dessine|zeichne)\b|""" +
        """^(?:请)?(?:帮我|给我)?(?:画|绘制)""", RegexOption.IGNORE_CASE
)
private val exclusion = Regex("""^(?:(?:can|could|would) you )?(?:please )?(?:avoid|never|refrain from|skip)\b""", RegexOption.IGNORE_CASE)
private val compose = Regex(
    """^(?:(?:would|could|can) you )?(?:please )?(?:write|compose|draft|suggest|translate|recommend|rewrite|brainstorm)\b|^(?:请)?(?:推荐|翻译|写一)""",
    RegexOption.IGNORE_CASE
)
private val completion = Regex(
    """^(?:done|completed|successfully)\b|\b(?:I(?:'ve| have)?|just) (?:opened|launched|started|paused|selected|tapped|searched|sent|saved|posted|wrote)\b|已完成|已打开|已发送""",
    RegexOption.IGNORE_CASE
)
private val searchOnly = Regex("""^(?:(?:can|could|would) you )?(?:please )?(?:search|busca|buscar|suche|recherche)\b|^(?:请)?搜索""", RegexOption.IGNORE_CASE)
// Some phones ship a launcher named Search. Only the rest of the request can name it.
internal fun String.withoutSearchVerb() = if (submitsExistingQuery()) "" else replaceFirst(searchOnly, "")
private val homeScreen = Regex("""(?:(?:my|the) )?home screen""", RegexOption.IGNORE_CASE)
private val qualifiedApp = Regex("""(?:(?:my|the) )?(.+?) app|(?:la )?(?:app|aplicación) (.+)""", RegexOption.IGNORE_CASE)
private fun String.namesApp(label: String) = qualifiedApp.matchEntire(trim())?.groupValues?.drop(1)
    ?.any { it.isNotEmpty() && it.equals(label, true) } == true
private val genericPlace = Regex("""here|online|(?:the )?(?:web|internet|current app|screen)""", RegexOption.IGNORE_CASE)
private val locateApp = Regex(
    """(?:please )?(?:find|locate|show(?: me)?) (?:the )?(?:icon for )?(.+?)(?: app| icon| app icon)?[.!]?|(?:找|找到)(.+?)(?:应用|图标)?""",
    RegexOption.IGNORE_CASE
)
private val claim = Regex(
    """\b(?:done|completed|successfully|opened|launched|started|paused|playing|running|selected|tapped|searched)\b|已完成|已打开""",
    RegexOption.IGNORE_CASE
)
