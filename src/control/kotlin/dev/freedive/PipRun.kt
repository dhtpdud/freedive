package dev.freedive

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtime
import android.view.MotionEvent
import android.view.WindowManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

// One coroutine owns the whole goal. Neither a reply nor a posted click can start a second turn.
internal class PipRun(
    private val service: ControlService,
    manager: WindowManager,
    private val model: ModelSession,
    private val goal: String,
    private val origin: Int?,
    listening: ListeningState?,
    readyStrip: AgentStrip?,
    previous: PreviousExchange?,
    private val call: LiveConversation.Delegation?,
    private val voice: SelectionSource?,
    private val attached: SelectionSource?,
    private var launchers: List<LaunchableApp>?,
    teach: Boolean = false,
    spoken: Boolean = false
) : ActiveTask {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + Job())
    private val requests = service.requests.asCoroutineDispatcher()
    private val updates = Channel<Unit>(Channel.CONFLATED)
    private val main = Handler(Looper.getMainLooper())
    private val tree get() = service.tree
    private val strip = readyStrip ?: AgentStrip(service, manager)
    private val answers = AnswerOverlay(service, manager, voice = spoken)
    private val marks = PipMarks(service, manager)
    private val ink = PipInkOverlay(service) { fail(R.string.agent_paper_lost) }
    private val refs = PipReferences()
    private val progress = PipProgress(goal)
    private var previous = previous
    private val access = model.access
    private val readText = model.recognizeText
    private val visited = mutableSetOf<String>()
    private val title = call?.let { service.getString(R.string.call_title) } ?: model.config.model
    private var channel = listening?.channel
    private var job: Job? = null
    private var request: PlannerClient? = null
    private var source: SelectionSource? = null
    private var dispatching: PipTool? = null
    private var changingPanel = false
    private var panelChanges = 0
    private var previewing = false
    override val launchStrip get() = strip.takeIf { active && dispatching is PipTool.Open }
    private var paused = false
    private val learning = if (ChatTasks.privateMode) null else PipLearning(service, model, goal, teach)
    private var turns = 0
    private val screenQuestion = goal.asksAboutScreen()
    private val advice = goal.screenAdviceOnly()
    private val explanation = goal.asksForExplanation()
    private val reading = advice || explanation || goal.isQuestion() || goal.requestsDescription()
    private val referenceTap = goal.referenceAction() == ReferenceAction.TAP
    private val workspace = service.background
    private var observing = workspace == null && (attached != null || screenQuestion || referenceTap)
    private fun currentSource() = if (workspace != null && workspace.displayId == null)
        SelectionSource(android.view.Display.INVALID_DISPLAY, service.packageName) else tree.sessionSource()
    @Volatile private var active = true
    @Volatile private var closed = false
    override var reference: PointedControl? = null
        private set
    override var returnPlace: ReturnPlace? = previous?.returnPlace
        private set
    override var verifiedArrival: ReturnPlace? = null
        private set
    override val interruptionStatus get() = if (dispatching != null || progress.dispatched && verifiedArrival == null)
        ExchangeStatus.UNVERIFIED else ExchangeStatus.INTERRUPTED

    init {
        listening?.prepared?.cancel()
        strip.onBoundsChange = ink::onBoundsChange
        strip.outside = { event ->
            val gesture = dispatching != null && event.deviceId in -1..0 &&
                event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
            if (workspace == null && !gesture && !ink.touching) service.showHandle()
        }
    }

    private fun text(id: Int, vararg args: Any) = service.getString(id, *args)
    override fun uses(session: ModelSession) = session === model
    private fun permitted() = ModelSession.current === model && model.access == access && service.quickNavigation &&
        model.recognizeText == readText && !service.classicPlanner && (call == null || call.canDispatch())

    fun showInChat(visible: Boolean) {
        if (workspace != null) strip.inline(visible)
    }

    override fun start() {
        PipTiming.mark("task_start")
        PipTiming.mark("pip_loop")
        PipTiming.mark("timing_v2")
        strip.show()
        showInChat(service.chatVisible)
        if (!validPipGoal(goal)) return fail(R.string.model_refused)
        main.postDelayed({
            PipTiming.mark("task_expired")
            fail(R.string.agent_limit)
        }, 240_000L)
        service.watchContent(true)
        resume()
    }

    private fun resume(displaced: SelectionSource? = null) {
        paused = false
        previewing = false
        changingPanel = displaced != null
        status(PipMood.THINKING, text(R.string.agent_thinking))
        job = scope.launch {
            val epoch = currentCoroutineContext()
            try {
                val observer = PipObserver(service, updates) { active && !paused && epoch.isActive && permitted() }
                if (displaced != null) {
                    val next = observer.followPanel(displaced, progress)
                    source = next
                    verifiedArrival = null
                    previous = previous?.withoutScreen()
                    progress.panelChanged()
                    changingPanel = false
                    PipTiming.mark("panel_replan")
                }
                if (model.config.isRealtime && channel == null) channel = model.connectRealtime()
                run(observer)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (stop: PipStop) {
                if (epoch.isActive) {
                    // A synchronous target recheck can beat Android's window event.
                    val prior = source
                    if (stop.reason == R.string.agent_focus && prior != null && !service.sameWindow(prior.windowId) &&
                        reobservePanel(prior)) return@launch
                    // Keep the stop message over the dialog that interrupted this operation.
                    if ((dispatching != null || changingPanel) && stop.window != null) source = stop.window
                    fail(stop.reason)
                }
            } catch (_: RuntimeException) {
                if (epoch.isActive) fail(R.string.agent_unverified)
            }
        }
    }

    private fun status(mood: PipMood, message: String) {
        strip.update(mood, title, message, if (call == null) R.string.pause else R.string.stop) {
            if (call != null) LiveCallService.stop() else pause()
        }
    }

    override fun prepareToType() {
        if (!active || paused) return
        if (previewing || dispatching != null || changingPanel || call != null || previous?.drawing != null ||
            goal.requestsIllustration()) return pause()
        service.endVoiceFollowUp()
    }

    fun composerClosed() {
        if (active) updates.trySend(Unit)
    }

    // A foreground draft lets planning finish, but cannot authorize the next operation.
    private suspend fun waitForComposer() {
        if (workspace != null || !service.typing) return
        PipTiming.mark("waiting_for_composer")
        while (service.typing) updates.receive()
    }

    private fun pause() {
        if (!active) return
        if (dispatching != null) return fail(R.string.agent_unverified)
        paused = true
        cancelWork()
        ink.clear()
        service.endVoiceFollowUp()
        service.clearCursor()
        strip.update(PipMood.PAUSED, title, text(R.string.agent_paused), R.string.resume) {
            if (active && paused && permitted()) resume() else service.showHandle()
        }
    }

    private suspend fun preview(label: String, target: ControlTarget?, drop: ControlTarget?) {
        waitForComposer()
        previewing = true
        PipTiming.mark("preview")
        strip.reveal(target, drop)
        ChatTasks.step(label)
        status(PipMood.WORKING, label)
        suspendCancellableCoroutine { reply ->
            strip.afterPreview { if (reply.isActive) reply.resume(Unit) }
        }
        kotlinx.coroutines.delay(service.pipPace)
    }

    override fun windowProtected(window: SelectionSource) {
        if (active && window == source) fail(R.string.agent_private)
    }

    override fun checkWindow() {
        val window = source ?: return
        if (dispatching != null || active && changingPanel) return
        if (!service.sameWindow(window.windowId)) {
            if (!active) service.showHandle()
            else if (!reobservePanel(window)) fail(R.string.agent_focus)
        } else if (!active) answers.windowsChanged()
    }

    private fun reobservePanel(window: SelectionSource): Boolean {
        if (dispatching != null || changingPanel || paused || !observing || attached != null || call != null ||
            referenceTap || access == ScreenAccess.GOAL || !permitted() ||
            !progress.canFollowPanel || panelChanges >= 3) return false
        // Drop the whole queued route, including any preview or response still in flight.
        panelChanges++
        cancelWork()
        service.clearCursor()
        ink.clear()
        resume(window)
        return true
    }

    override fun editorStarted() {
        updates.trySend(Unit)
    }

    override fun screenChanged(windowId: Int, window: Boolean, edited: Boolean) {
        if (window || windowId == source?.windowId) {
            updates.trySend(Unit)
            if (active && edited && dispatching !is PipTool.Type && windowId == source?.windowId)
                fail(R.string.pip_edit)
        }
    }

    private suspend fun prepare(
        observer: PipObserver, initial: SelectionSource, look: PipTool.Look, localLabel: String?
    ) = coroutineScope {
        val ready = launchers
        launchers = null
        val directory = async(Dispatchers.IO) {
            PipTiming.mark("directory_start")
            if (ready != null) PipTiming.mark("directory_prepared")
            PipDirectory(ready ?: service.agentDirectory().entries(), goal, service).also { PipTiming.mark("directory_end") }
        }
        val typedFollowUp = previous != null && voice == null && call == null
        val snapshot = if (observing && localLabel == null && !tree.isSettings(initial))
            observer.snapshot(initial, null, look, closingKeyboard = typedFollowUp,
                restore = previous?.reference?.takeIf { typedFollowUp && referenceTap }) else null
        directory.await() to snapshot
    }

    private suspend fun run(observer: PipObserver) {
        // The composer can still have focus while Android returns to the same app.
        var readySource = observer.read(::currentSource)
        val followUp = previous != null && voice == null && call == null && attached == null
        if (workspace == null && source == null && readySource == null && (origin == null || followUp)) {
            val until = elapsedRealtime() + 1600L
            PipTiming.mark("await_input_release")
            while (readySource == null && elapsedRealtime() < until) {
                if (origin != null && !service.sameWindow(origin)) throw PipStop(R.string.agent_focus)
                observer.nextEvent(100)
                readySource = observer.read(::currentSource)
            }
        }
        val initial = readySource ?: throw PipStop(R.string.agent_focus)
        if (source == null) {
            if (origin != null && initial.windowId != origin || attached != null && attached != initial ||
                voice != null && voice != initial) throw PipStop(R.string.agent_focus)
            source = initial
        }
        observer.check(requireNotNull(source))
        if (initial != source) throw PipStop(R.string.agent_focus)
        visited.add(initial.packageName)
        if (goal.resumesTask() && previous?.interruptedTask() == null)
            return answer(text(R.string.agent_resume_unclear), ExchangeStatus.BLOCKED)
        if (voice != null) service.monitorVoice(this, initial, goal, strip)
        var look = PipTool.Look(false, true, false)
        val localLabel = if (turns == 0 && call == null) goal.requestedLaunchLabel() else null
        val (directory, ready) = prepare(observer, initial, look, localLabel)
        val apps = directory.apps
        val matchingApps = directory.labels.take(12)
        observer.check(initial)
        val actions = PipActions(service, strip, observer, progress, goal, directory, ::preview) {
            dispatching = it
            verifiedArrival = null
        }
        if (localLabel != null) {
            val local = apps.uniqueApp(localLabel)
            if (local != null && local.label.safeActionLabel()) {
                PipTiming.mark("local_action")
                val (app, effect) = actions.open(PipTool.Open(local.label), initial, null)
                arrived(effect, app, apps)
                return complete(text(R.string.pip_opened, app.label))
            }
        }
        // Start with the requested app when it is already visible. Leave unrelated screens private.
        if (!observing && workspace == null && call == null &&
            matchingApps.any { apps.uniqueApp(it)?.packageName == initial.packageName } &&
            !tree.isSettings(initial) && !tree.isProtected(initial)) {
            observing = true
        }
        var first = ready
        var retries = 0
        var readingAgain = false
        var last: ControlScreen? = null
        var sequence: PipSequence? = null
        var route = emptyList<PipRouteStep>()
        while (active && turns++ < AGENT_TURN_LIMIT) {
            val current = requireNotNull(source)
            observer.check(current)
            val permittedHere = !tree.isSettings(current) && !tree.isProtected(current)
            if (observing && !permittedHere) throw PipStop(R.string.agent_settings_private)
            val condition = route.firstOrNull()
            if (condition != null && progress.pending.isEmpty() &&
                progress.lastEffect?.let { condition.missing(it.after) } == true) {
                // Give a delayed target one bounded event-driven wait without replaying its predecessor.
                observer.settle(current, setOf(current.packageName), awaiting = condition::missing)
                observer.check(current)
            }
            val snapshot = if (observing && permittedHere) first?.takeUnless { it.frame?.fresh() == false }
                ?: observer.snapshot(current, last, look) else null
            first = null
            val screen = snapshot?.screen
            val page = screen?.let { fresh ->
                val name = apps.singleOrNull { it.packageName == current.packageName }?.label
                    ?: observer.read { service.appLabel(current.packageName) }
                val overview = fresh.forAgent(name)
                if (overview.items === overview.allRows) overview else overview.copy(items = overview.allRows)
            }
            val frame = snapshot?.frame
            val inspectText = readText && page != null && frame != null && !frame.masked &&
                frame.canReadText(page, frame.capturedAt)
            val ocr = if (inspectText) observer.recognize(page, frame) else null
            if (inspectText && ocr == null) {
                if (readingAgain) throw PipStop(R.string.agent_private)
                readingAgain = true
                PipTiming.mark("ocr_refresh")
                continue
            }
            if (readingAgain && ocr == null) throw PipStop(R.string.agent_private)
            readingAgain = false
            val pointed = previous?.reference?.takeIf { page != null && it.resolve(page, pointing = true) != null &&
                (!it.visual || frame != null && it.matches(frame)) }
            if (screen != null) progress.reconcile(screen, look.wait)
            val rows = page?.let {
                val viewport = it.source.windowBounds ?: observer.read { tree.launchWindow().layout }
                refs.bind(it, frame != null, look.full, viewport, pointed?.target, progress.fields.visible(it.source))
            }
            val view = rows?.let { PipView(it, frame, service.keyboardVisible(onFailure = false)) }
            val stateId = rows?.let(progress::continuingState)
            val evidence = if (stateId != null) listOf(stateId) else rows?.let { progress.lastEffect?.evidence(it) }.orEmpty()
            val pixels = progress.lastEffect?.pixels?.takeUnless { it.transition }
            val change = if (pixels != null && frame != null && observer.read { pixels.stillVisible(frame) })
                pixels.area else null
            val mode = progress.mode ?: PipMode.READ.takeIf { reading }
            val imageUnavailable = when {
                screen == null || frame != null -> null
                access != ScreenAccess.IMAGES -> "Screen images are off. Use rows only."
                !observer.canPicture(screen) -> "Protected view. Use rows only."
                !look.picture -> "Omitted by look. A new look can request an image."
                else -> "No current frame. Use rows or wait for the view to settle."
            }
            val info = PipInput(rows, mode.takeIf { rows != null }, progress.plan,
                progress.verifiedSteps, evidence, change,
                pointed?.let { rows?.id(it.target) }, progress.observations, imageUnavailable, progress.lastEffect,
                directory.destinations, rows?.let(progress::triedHere).orEmpty(), learning?.hints(rows, progress.lastEffect),
                separateDisplay = workspace != null, strategy = progress.strategy)
            val names = matchingApps.filter { name ->
                apps.uniqueApp(name) != null && (page != null || goal.mentions(name) || goal.mentionsSpokenName(name))
            }
            val continuation = if (condition != null && mode != null && mode != PipMode.OPEN && view != null &&
                progress.pending.isEmpty() && !progress.leavingDraft && !referenceTap) {
                progress.lastEffect?.let { condition.bind(view, it, mode, goal) }?.let {
                    PipTiming.mark("route_continued")
                    PipProposal(it, mode, emptyList(), following = route.drop(1))
                }
            } else null
            if (condition != null && continuation == null) {
                PipTiming.mark("route_diverged")
                progress.feedback = "Sequence stopped before the next step. The required controls or state did not " +
                    "match. ${route.size} remaining steps were not sent. Inspect this new view and replan."
            }
            val feedback = if (stateId == null) progress.feedback else
                "The watched value keeps changing. For an ongoing state, cite only the stable changed control $stateId " +
                "if it proves the goal. Do not claim an exact reading."
            val turn = AgentTurn(goal, page, progress.history, names, feedback,
                frame, previous = previous, keyboard = view?.keyboard == true, recognized = ocr, pip = info)
            last = screen
            look = PipTool.Look(false, true, false)
            try {
                val next = continuation ?: view?.let { sequence?.next(it, progress.lastEffect, change) }
                val proposed = if (referenceTap && !progress.dispatched) {
                    val target = if (previous?.status == ExchangeStatus.COMPLETE && page != null)
                        pointed?.resolve(page)?.target else null
                    val id = target?.let { rows?.id(it) }
                        ?: return answer(text(R.string.agent_reference_unclear), ExchangeStatus.BLOCKED)
                    PipTiming.mark("reference_resolved")
                    PipProposal(PipTool.Touch(id, false), PipMode.ACT, emptyList())
                } else next ?: propose(turn, current, observer)
                waitForComposer()
                val proposal = if (proposed.mode == null && mode != null) proposed.copy(mode = mode) else proposed
                sequence = null
                val tool = proposal.tool
                if (workspace != null && (tool is PipTool.Volume || tool is PipTool.Mark || tool is PipTool.Box ||
                        tool is PipTool.Draw || tool == PipTool.Previous))
                    throw PipRetry("This tool targets the main phone. Use only controls on the separate display.")
                if (workspace != null && workspace.displayId == null && tool !is PipTool.Open &&
                    tool !is PipTool.Speak && tool !is PipTool.Reply)
                    throw PipRetry("The separate display is empty. First open the destination app by name.")
                if (referenceTap && progress.dispatched && tool !is PipTool.Look &&
                    tool !is PipTool.Finish && tool !is PipTool.Speak) throw PipStop(R.string.agent_unverified)
                if (progress.lastEffect?.uncertain == true && tool !is PipTool.Look && tool !is PipTool.Speak)
                    throw PipStop(R.string.pip_no_effect)
                if (progress.dispatched && tool !is PipTool.Look && proposal.mode != progress.mode)
                    throw PipRetry("Keep the original mode. Navigation is allowed for reading.")
                checkScope(proposal, matchingApps)
                if (!progress.accept(proposal, view)) throw PipStop(R.string.agent_stuck)
                if (proposal.checks.isNotEmpty() || proposal.remember.isNotEmpty()) {
                    val cited = (proposal.remember + proposal.checks.flatMap { it.drop(1) }).distinct()
                    if (rows == null || !observer.confirms(rows, cited)) stale()
                    progress.collect(rows, proposal, cited)
                }
                if (tool is PipTool.Type && tool.leave && progress.pending.isNotEmpty())
                    throw PipRetry("Verify earlier plan outcomes before leaving a draft.")
                if (tool !is PipTool.Look) progress.feedback = null
                when (tool) {
                    is PipTool.Look -> {
                        if (!permittedHere) throw PipStop(R.string.agent_private)
                        progress.looking(view)
                        observing = true
                        look = tool
                    }
                    is PipTool.Speak -> return speak(tool)
                    is PipTool.Reply -> {
                        if (view != null || progress.dispatched || progress.mode == PipMode.ACT || progress.mode == PipMode.OPEN ||
                            progress.plan.isNotEmpty() || goal.requestsCurrentControl() || goal.referenceAction() != null)
                            throw PipRetry("Use finish with evidence, or explain the obstacle with blocked.",
                                R.string.agent_unverified)
                        return answer(tool.text, ExchangeStatus.REPLIED)
                    }
                    is PipTool.Shown -> {
                        val target = rows?.target(tool.ref)
                        if (target == null || progress.mode != PipMode.ACT || progress.pending.isNotEmpty() ||
                            progress.plan.lastOrNull()?.equals(target.label, true) == false ||
                            progress.lastEffect?.broughtIntoView(target, rows.screen) != true)
                            throw PipRetry("Shown needs a unique row named by show before scrolling. It only confirms visibility.",
                                R.string.agent_unverified)
                        if (!observer.confirms(rows, emptyList(), progress::stillHolds)) stale()
                        PipTiming.mark("outcome_verified")
                        strip.reveal(target)
                        return complete(text(R.string.pip_now_showing, target.label))
                    }
                    PipTool.EntryReceipt -> {
                        val entry = progress.entry(draft = true)
                        if (entry == null || progress.mode != PipMode.ACT || progress.pending.isNotEmpty())
                            throw PipRetry("A text receipt needs a verified type as the final step.", R.string.agent_unverified)
                        if (rows?.screen?.searchField?.node == entry.target.node) throw PipStop(R.string.agent_unverified)
                        if (rows == null || !observer.confirms(rows, emptyList(), progress::stillHolds) ||
                            !observer.read { tree.agentMatches(current, entry, observer.running) })
                            throw PipStop(R.string.pip_edit)
                        observer.check(current)
                        PipTiming.mark("outcome_verified")
                        strip.reveal(entry.target)
                        return complete(text(R.string.pip_text_entered))
                    }
                    is PipTool.Finish -> {
                        val shown = view ?: throw PipRetry("Look first. Cite visible proof.")
                        val fresh = observer.confirms(shown.rows, tool.proof, valid = { now ->
                            progress.stillHolds(now) && (stateId == null || now != shown.rows.screen &&
                                progress.lastEffect?.continuingState(now) == shown.rows.targets.getValue(stateId))
                        }, readback = !tool.visual)
                        if (!fresh) throw PipRetry("The cited result changed. Recheck the current evidence.",
                            R.string.pip_result_changed)
                        if (progress.lastEffect?.submittedSearch != null && observer.recheck(shown.rows) == null) stale()
                        val verifiedImage = tool.visual && (tool.answer || change != null) && shown.frame?.clearPicture == true &&
                            observer.image(shown.rows.screen)?.let { fresh ->
                                observer.read {
                                    fresh.clearPicture && PipPixels.sameArea(shown.frame, fresh, tool.area) &&
                                        (tool.answer || pixels?.stillVisible(fresh) == true)
                                }
                            } == true
                        if (!progress.supports(tool, shown.rows, verifiedImage)) {
                            if (!tool.answer && progress.lastEffect?.action is PipTool.Open && retries > 0) {
                                return finish(text(R.string.pip_opened_incomplete, shown.rows.page.app),
                                    ExchangeStatus.UNVERIFIED)
                            }
                            throw PipRetry("No verified outcome. Cite current evidence for the complete goal or continue. " +
                                if (progress.mode == PipMode.ACT) """Use {"tool":"finish","done":"result","proof":[id]} with current evidence ids. Omit answer."""
                                else "Use answer for questions.", R.string.agent_unverified)
                        }
                        PipTiming.mark(if (tool.answer) "answer_cited" else "outcome_verified")
                        val cited = tool.proof.map(shown.rows::target)
                        val area = if (tool.area.size == 4) {
                            val (l, t, r, b) = tool.area
                            shown.rows.bounds(l, t, r, b)
                        } else null
                        if (tool.answer) {
                            cited.singleOrNull()?.let { target ->
                                if (target.canPress(null, false) && target.visibleName)
                                    reference = shown.pointedControl(target)
                            }
                            val evidence = if (area != null) listOf(InkBox(area.left, area.top, area.right, area.bottom))
                                else cited.map { InkBox(it.left, it.top, it.right, it.bottom) }
                            return answer(tool.message, ExchangeStatus.COMPLETE, screen = shown.rows.page, evidence = evidence)
                        }
                        if (area != null) strip.reveal(area) else strip.reveal(cited)
                        val effect = progress.lastEffect
                        effect?.partialReceipt(cited)?.let { label ->
                            return finish(text(R.string.pip_receipt_partial, label.take(100)), ExchangeStatus.UNVERIFIED)
                        }
                        val switched = effect?.switchedControl?.takeIf { it in cited }
                        val query = effect?.submittedSearch
                        val result = when {
                            query != null -> text(R.string.agent_results, query)
                            stateId != null -> text(R.string.pip_updating, shown.rows.target(stateId).label)
                            switched != null -> text(R.string.pip_control_update, effect.subject?.label.orEmpty(), switched.label)
                            else -> tool.message
                        }
                        return complete(result)
                    }
                    is PipTool.Open -> {
                        val (app, effect) = actions.open(tool, current, view)
                        arrived(effect, app, apps)
                        if (progress.mode == PipMode.OPEN && goal.explicitLaunch(app.label))
                            return complete(text(R.string.pip_opened, app.label))
                    }
                    PipTool.Previous -> {
                        val prior = returnPlace?.takeIf {
                            goal.requestsReturn() && previous?.status == ExchangeStatus.COMPLETE &&
                                it.source.packageName != current.packageName
                        } ?: throw PipRetry("No verified return destination in this conversation.")
                        val (app, effect) = actions.open(PipTool.Open(prior.app.label), current, view, prior)
                        arrived(effect, app, apps)
                        return complete(text(R.string.pip_opened, app.label))
                    }
                    is PipTool.Mark, is PipTool.Box -> return annotate(tool, view ?: throw PipRetry("Look first."), observer)
                    is PipTool.Draw -> return draw(tool, view, observer)
                    is PipTool.Volume -> return volume(tool, observer, current)
                    else -> {
                        val shown = view ?: throw PipRetry("Look first. No current control ids.")
                        val rest = PipSequence.prepare(proposal, shown, goal, progress.mode)
                        val effect = actions.perform(tool, shown, visited, queued = next != null, watch = proposal.watch)
                        val launch = effect.action as? PipTool.Open
                        arrived(effect, launch?.let { apps.uniqueApp(it.name) }, apps)
                        if (rest != null && progress.pending.isNotEmpty()) {
                            PipTiming.mark("sequence_discarded")
                            if (effect.observed) progress.feedback =
                                "Only the first tap ran. Verify the intermediate outcome before continuing."
                        } else sequence = rest.takeIf { effect.observed && launch == null }
                    }
                }
                route = if (progress.lastEffect?.let { it.observed || it.expanded } == true)
                    proposal.following else emptyList()
                // Only a successful operation earns a fresh retry budget. Live labels can change forever.
                if (tool !is PipTool.Look) retries = 0
            } catch (retry: PipRetry) {
                route = emptyList()
                sequence = null
                dispatching = null
                previewing = false
                ink.clear()
                service.clearCursor()
                PipTiming.mark("replan_" + service.resources.getResourceEntryName(retry.reason))
                if (++retries > 2) throw PipStop(retry.reason)
                progress.feedback = retry.hint
                val missingView = retry.reason == R.string.agent_target_missing || retry.reason == R.string.agent_missing
                observing = permittedHere && (observing || missingView)
                look = look.copy(full = retry.reason == R.string.agent_target_missing)
            }
        }
        if (active) throw PipStop(R.string.agent_limit)
    }

    private fun checkScope(proposal: PipProposal, matchingApps: List<String>) {
        val tool = proposal.tool
        if (tool is PipTool.Look || tool is PipTool.Speak || tool is PipTool.Finish ||
            tool is PipTool.Reply || tool is PipTool.Shown || tool == PipTool.EntryReceipt) return
        if (progress.leavingDraft) throw PipStop(R.string.agent_unverified)
        val mode = proposal.mode
        val overlay = tool is PipTool.Mark || tool is PipTool.Box || tool is PipTool.Draw && tool.canvas == null
        if (overlay || tool is PipTool.Volume || tool == PipTool.Previous) {
            if (progress.pending.isNotEmpty() || proposal.plan.size > 1)
                throw PipRetry("Earlier plan outcomes still need evidence.", R.string.agent_unverified)
            if (overlay && (mode == PipMode.ACT && progress.dispatched || progress.lastEffect?.uncertain == true))
                throw PipRetry("An annotation cannot establish a phone action. Verify it first.", R.string.agent_unverified)
            if (overlay) return
        }
        if (advice || explanation && matchingApps.isEmpty() || reading && mode != PipMode.READ)
            throw PipStop(R.string.agent_read_only)
        if (mode == null) throw PipRetry("Include mode read, act or open on the first do.")
        if (tool is PipTool.Scroll && tool.show != null) {
            val expected = tool.show
            if (mode != PipMode.ACT || !safeReplyText(expected) || !goal.supplies(expected) ||
                (proposal.plan.lastOrNull() ?: progress.plan.lastOrNull())?.equals(expected, true) == false)
                throw PipRetry("Only use show to reveal an exact label from the goal as the final outcome.")
        }
        if (mode == PipMode.OPEN && (tool !is PipTool.Open || !goal.explicitLaunch(tool.name) ||
                tool.search != null || progress.plan.isNotEmpty() || proposal.plan.isNotEmpty())) {
            throw PipRetry("Open mode only launches an explicitly named app. Use read or act for other goals.",
                R.string.agent_outside_goal)
        }
        if (mode == PipMode.READ && (tool is PipTool.Draw || tool is PipTool.Volume || tool is PipTool.Drag))
            throw PipStop(R.string.agent_read_only)
    }

    private fun stale(): Nothing = throw PipRetry("The view changed. Check it again.", R.string.pip_changed)

    private fun arrived(effect: PipEffect, app: LaunchableApp?, apps: List<LaunchableApp>) {
        val before = source
        val current = SelectionSource(effect.after.windowId, effect.after.packageName)
        if (current != before) previous = previous?.withoutScreen()
        if (before != null && before.packageName != current.packageName) {
            returnPlace = apps.singleOrNull { it.packageName == before.packageName }?.let { ReturnPlace(before, it) }
        }
        source = current
        previewing = false
        panelChanges = 0
        visited.add(current.packageName)
        observing = true
        dispatching = null
        service.clearCursor()
        if (app != null) {
            verifiedArrival = ReturnPlace(current, app)
            if (voice != null) service.monitorVoice(this, current, goal, strip, verifiedArrival = true)
        }
        service.voiceDestinationReady(effect.after)
    }

    private suspend fun propose(turn: AgentTurn, current: SelectionSource, observer: PipObserver): PipProposal = coroutineScope {
        status(PipMood.THINKING, text(if (turn.frame != null) R.string.agent_seeing else R.string.agent_thinking))
        val client = model.newRequest()
        request = client
        val connection = channel
        var stale = false
        var malformed = false
        var painting = false
        val paper = previous?.drawing
        fun streaming() = request === client && !paused && observer.running() && service.sameWindow(current.windowId)
        if (paper != null && turn.screen == null) ink.waitForEdit(paper, strip.bounds)
        // Stream into the temporary overlay only. In-app ink always needs the complete, validated operation.
        val preview = if (workspace != null || turn.screen != null || progress.dispatched || paper != null || !goal.requestsIllustration()) null
            else InkStream(pip = true, invalid = {
                main.post {
                    if (streaming()) {
                        malformed = true
                        client.cancel()
                    }
                }
            }) { strokes ->
                main.post {
                    if (!streaming() || malformed) return@post
                    if (!painting) {
                        strip.reveal()
                        status(PipMood.WORKING, text(R.string.agent_painting))
                    }
                    if (!strokes.all { ink.append(it, strip.bounds) }) return@post fail(R.string.agent_canvas_missing)
                    if (!painting) PipTiming.mark("first_ink")
                    painting = true
                }
            }
        val watch = if (connection != null || turn.screen == null) null else launch {
            try {
                observer.waitForChange(turn.screen.source, turn.frame, screenQuestion && !progress.dispatched)
                stale = true
                PipTiming.mark("obsolete_inference")
            } finally {
                if (isActive) client.cancel()
            }
        }
        val result = try {
            withContext(requests) {
                if (!observer.running() || currentSource() != current || !observer.running())
                    throw PipStop(R.string.agent_focus)
                client.propose(turn, null, connection, preview)
            }
        } finally {
            watch?.cancel()
            if (request === client) request = null
        }
        waitForComposer()
        observer.check(current)
        val sketch = result.pip?.tool as? PipTool.Draw
        if (sketch == null || sketch.canvas != null || sketch.append != (paper != null)) ink.clear()
        if (malformed) throw PipRetry("Use shorter, distinct strokes within the drawing limits.", R.string.agent_format)
        if (stale) throw PipRetry("Changed during planning. Use the current screen.", R.string.pip_changed)
        result.error?.let { PipTiming.mark("proposal_error_" + it.name.lowercase()) }
        if (result.error == PlannerError.EXPIRED_IMAGE) throw PipRetry("Refresh the expired image.", R.string.pip_changed)
        if (result.error == PlannerError.INVALID_REPLY || result.error == null && result.pip == null) {
            PipTiming.mark("invalid_proposal")
            val hint = when {
                turn.pip?.rows == null -> "Use look or open alone. No ids exist before a screen is returned."
                turn.pip.mode == PipMode.READ -> """For a screen question use {"tool":"finish","answer":"answer","proof":[id]} with integer ids from this screen. No read tool."""
                else -> "For one press use tool=do and tap=integer id. Never add open to a tap. If already complete use finish with done and current proof ids."
            }
            throw PipRetry("Rejected before execution. Return a single JSON object. $hint", R.string.agent_format)
        }
        val proposal = result.pip ?: throw PipStop(result.problem() ?: R.string.agent_format)
        val kind = when (val operation = proposal.tool) {
            is PipTool.Speak -> if (operation.question) "question" else "blocked_reported"
            is PipTool.Touch -> if (operation.hold) "hold" else "tap"
            is PipTool.Open -> if (operation.search == null) "open" else "appsearch"
            is PipTool.Finish -> if (operation.answer) "answer" else "finish"
            is PipTool.Shown -> "finish_shown"
            PipTool.EntryReceipt -> "finish_entry"
            else -> operation.javaClass.simpleName.lowercase()
        }
        PipTiming.mark("proposal_$kind")
        if (proposal.plan.isNotEmpty()) PipTiming.mark("checklist_proposed")
        PipTiming.mark("valid_action")
        proposal
    }

    private fun PipView.pointedControl(target: ControlTarget): PointedControl {
        val last = progress.lastEffect
        val arrived = last?.action is PipTool.Open && last.after.sameApp(rows.screen)
        return PointedControl(rows.page, target, frame, fromLaunch = arrived)
    }

    private suspend fun annotate(tool: PipTool, view: PipView, observer: PipObserver) {
        val rows = view.rows
        val target = (tool as? PipTool.Mark)?.let { rows.target(it.ref) }
        val area = if (tool is PipTool.Box) {
            rows.bounds(tool.left, tool.top, tool.right, tool.bottom)
        } else requireNotNull(target).let { Rect(it.left, it.top, it.right, it.bottom) }
        preview(text(R.string.pip_mark), target, null)
        if (observer.recheck(rows) == null) stale()
        if (target == null || target.visualOnly) {
            val previousFrame = view.frame ?: throw PipRetry("No picture. Point to a named row instead.")
            if (observer.image(rows.screen)?.image != previousFrame.image) stale()
        }
        if (target != null) {
            reference = view.pointedControl(target)
            suspendCancellableCoroutine { reply ->
                service.fly(target, ControlStep.Point(target.label)) {
                    if (reply.isActive) reply.resume(Unit)
                }
            }
            if (observer.recheck(rows) == null) stale()
        }
        val pointed = tool is PipTool.Mark && !tool.circle
        if (!pointed) marks.show(area)
        PipTiming.mark("annotation_shown")
        complete(if (pointed && target != null && target.label.isNotBlank()) text(R.string.agent_point, target.label)
            else text(R.string.pip_highlighted), keepCursor = pointed)
    }

    private suspend fun draw(tool: PipTool.Draw, view: PipView?, observer: PipObserver) {
        val earlier = if (tool.append) previous?.drawing ?: throw PipStop(R.string.agent_paper_lost) else null
        val drawing = if (earlier == null) tool.ink else earlier.append(tool.ink) ?: throw PipStop(R.string.agent_ink_full)
        val canvas = tool.canvas?.let { view?.rows?.target(it) ?: throw PipRetry("Look for the canvas first.") }
        preview(text(R.string.agent_painting), canvas, null)
        val current = requireNotNull(source)
        observer.check(current)
        if (canvas != null && view != null) {
            val page = view.rows.screen
            if (!goal.requestsIllustration() || !page.clearCanvas(canvas) || canvas.editor || canvas.checkable ||
                canvas.unsafeAction() ||
                !canvas.available || canvas.scrollable || canvas.hiddenEffect() || canvas.label.isBlank() ||
                view.rows.page.allRows.none { it.target == canvas && it.canvas }) throw PipStop(R.string.agent_canvas_missing)
            if (observer.recheck(view.rows) == null) stale()
            val image = view.frame?.let {
                observer.image(page)?.takeIf { fresh -> fresh.image == it.image } ?: stale()
            }
            dispatching = tool
            val rect = Rect(canvas.left, canvas.top, canvas.right, canvas.bottom)
            val sent = suspendCancellableCoroutine { reply ->
                val started = ink.write(drawing, rect, strip.bounds, {
                    observer.running() && page.stillMatches(tree.agentSnapshot(current, observer.running))
                }, image) { if (reply.isActive) reply.resume(it) }
                if (!started && reply.isActive) reply.resume(false)
            }
            if (!sent) throw PipStop(R.string.agent_unverified)
            return finish(text(R.string.agent_ink_sent), ExchangeStatus.UNVERIFIED)
        }
        suspendCancellableCoroutine { reply ->
            val shown = ink.show(drawing, strip.bounds, earlier?.strokeCount ?: 0) {
                if (reply.isActive) reply.resume(Unit)
            }
            if (!shown && reply.isActive) reply.resumeWith(Result.failure(PipStop(R.string.agent_canvas_missing)))
        }
        observer.check(current)
        offerDrawing(drawing)
    }

    private suspend fun volume(tool: PipTool.Volume, observer: PipObserver, current: SelectionSource) {
        if (goal.requestedVolume() != tool.step || progress.dispatched) throw PipStop(R.string.agent_outside_goal)
        val level = MediaLevel.current(service) ?: throw PipStop(R.string.agent_volume_unavailable)
        val next = level.next(tool.step) ?: throw PipStop(R.string.agent_volume_limit)
        val summary = text(R.string.agent_volume, level.index, next, level.max)
        preview(summary, null, null)
        observer.check(current)
        dispatching = tool
        if (!level.adjust(service, tool.step)) throw PipStop(R.string.agent_volume_changed)
        PipTiming.mark("dispatch_accepted")
        val deadline = elapsedRealtime() + 1200
        do {
            delay(40)
            observer.check(current)
            if (MediaLevel.current(service) == level.copy(index = next)) {
                PipTiming.mark("action_verified")
                return complete(summary)
            }
        } while (elapsedRealtime() < deadline)
        throw PipStop(R.string.agent_unverified)
    }

    private fun offerDrawing(drawing: InkDrawing) {
        stop()
        val count = drawing.strokeCount
        val message = service.resources.getQuantityString(R.plurals.agent_drew, count, count)
        conclude(message, ExchangeStatus.COMPLETE)
        val resuming = call == null && source?.let {
            service.queueVoiceFollowUp(this, it, goal, message, keepAnswer = true, drawing = drawing)
        } == true
        if (!resuming) service.endVoiceFollowUp()
        call?.keepDrawing(message, drawing)
        fun dismiss() {
            if (!closed) call?.dismissDrawing() ?: service.showHandle()
        }
        val heading = text(if (call == null) R.string.agent_done else R.string.call_title)
        strip.update(PipMood.DONE, heading, message, R.string.agent_save, finished = call == null, keepStop = resuming,
            edit = if (call == null && !resuming) { { answer(message, ExchangeStatus.COMPLETE, drawing, true) } } else null) {
            if (closed) return@update
            main.removeCallbacksAndMessages(null)
            strip.update(PipMood.WORKING, heading, text(R.string.agent_saving))
            service.reads.execute {
                val saved = service.saveDrawing(drawing) { !closed }
                main.post {
                    if (!closed) {
                        val mood = if (saved) PipMood.DONE else PipMood.ERROR
                        strip.update(mood, heading, text(if (saved) R.string.agent_saved else R.string.agent_save_error),
                            R.string.close, finished = call == null) { dismiss() }
                        main.postDelayed({ dismiss() }, service.feedbackTimeout(8_000))
                    }
                }
            }
        }
        main.postDelayed({ dismiss() }, 90_000)
    }

    private fun speak(tool: PipTool.Speak) {
        if (tool.question) answer(tool.message, ExchangeStatus.BLOCKED)
        else finish(tool.message, ExchangeStatus.BLOCKED)
    }

    private fun answer(
        message: String, status: ExchangeStatus, drawing: InkDrawing? = null, compose: Boolean = false,
        screen: AgentScreen? = null, evidence: List<InkBox> = emptyList()
    ) {
        val current = source ?: return fail(R.string.agent_focus)
        if (active && workspace != null) return finish(message, status)
        if (call != null) return finish(message, status, clarification = status == ExchangeStatus.BLOCKED)
        if (active) conclude(message, status)
        stop()
        main.removeCallbacksAndMessages(null)
        strip.close()
        marks.close()
        service.clearCursor()
        val exchange = previous.followedBy(goal, message, status).copy(drawing = drawing, reference = reference,
            returnPlace = returnPlace, arrival = verifiedArrival)
        val shown = answers.show(AgentAction.Answer(message), screen, compose, evidence) { next ->
            permitted() && service.sameWindow(current.windowId) &&
                service.beginAgent(next, model, current.windowId, previous = exchange)
        }
        if (!shown) {
            service.showHandle()
            return
        }
        PipTiming.mark(when (status) {
            ExchangeStatus.COMPLETE -> "answer_shown"
            ExchangeStatus.REPLIED -> "reply_shown"
            else -> "clarification_shown"
        })
        if (compose || !service.queueVoiceFollowUp(this, current, goal, message, keepAnswer = true, status = status)) {
            service.endVoiceFollowUp()
        }
    }

    private fun conclude(message: String, status: ExchangeStatus) {
        ChatTasks.finish(message, status)
        learning?.finish(status, progress.lastEffect)
        workspace?.done()
    }

    private fun complete(message: String, keepCursor: Boolean = false) =
        finish(message, ExchangeStatus.COMPLETE, keepCursor)

    private fun fail(reason: Int) {
        if (!active) return
        PipTiming.mark("stop_" + service.resources.getResourceEntryName(reason))
        finish(text(reason), if (dispatching != null || progress.dispatched) ExchangeStatus.UNVERIFIED else ExchangeStatus.BLOCKED)
    }

    private fun finish(
        message: String, status: ExchangeStatus, keepCursor: Boolean = false, clarification: Boolean = false
    ) {
        if (!active) return
        conclude(message, status)
        stop()
        if (!keepCursor) service.clearCursor()
        ink.clear()
        val success = status == ExchangeStatus.COMPLETE
        val mood = when {
            success -> PipMood.DONE
            status == ExchangeStatus.REPLIED -> PipMood.SPEAKING
            else -> PipMood.ERROR
        }
        if (call != null) return call.finished(message, mood, source?.windowId.takeIf { keepCursor }, status,
            reference = reference, returnPlace = returnPlace, clarification = clarification)
        val resuming = success && source?.let {
            service.queueVoiceFollowUp(this, it, goal, message)
        } == true
        if (!resuming) service.endVoiceFollowUp()
        if (workspace == null && mood == PipMood.ERROR) {
            service.positionInput(null)
            if (answers.showError(message)) {
                strip.close()
                return
            }
        }
        val follow = workspace == null && success && !resuming && validAnswerText(message)
        val heading = text(if (success) R.string.agent_done else R.string.agent_stopped)
        val button = if (resuming) R.string.stop else if (follow) R.string.agent_continue else R.string.close
        strip.update(mood, heading, message, button, finished = true, keepStop = resuming) {
            if (follow) answer(message, status, compose = true) else service.showHandle()
        }
        if (!resuming) main.postDelayed({ if (!closed && !service.typing) service.showHandle() }, service.feedbackTimeout(12_000))
    }

    private fun cancelWork() {
        job?.cancel()
        job = null
        request?.cancel()
        request = null
        channel?.close()
        channel = null
    }

    private fun stop() {
        if (!active) return
        active = false
        dispatching = null
        PipTiming.mark("task_end")
        scope.cancel()
        cancelWork()
        service.watchContent(false)
        main.removeCallbacksAndMessages(null)
    }

    override fun close() {
        closed = true
        stop()
        main.removeCallbacksAndMessages(null)
        answers.close()
        ink.close()
        marks.close()
        strip.close()
    }
}
