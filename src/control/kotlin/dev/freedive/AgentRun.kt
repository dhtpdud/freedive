package dev.freedive

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock.elapsedRealtime
import android.os.SystemClock.uptimeMillis
import android.view.MotionEvent
import android.view.WindowManager

private const val MAX_RUN_MS = 240_000L
private const val LAUNCH_MS = 12_000L
private const val APPROVAL_MS = 25_000L
private const val FRESH_REFERENCE_MS = 120L

// One user goal per instance. No callback survives Stop or a new run.
internal class AgentRun(
    private val service: ControlService,
    private val manager: WindowManager,
    private val model: ModelSession,
    private val goal: String,
    private val originWindow: Int?,
    listening: ListeningState? = null,
    readyStrip: AgentStrip? = null,
    private val previous: PreviousExchange? = null,
    private val call: LiveConversation.Delegation? = null,
    private val voiceSource: SelectionSource? = null,
    private val viewer: ViewerRead? = null,
    private val attached: SelectionSource? = null,
    spoken: Boolean = false
) : ActiveTask {
    private val main = Handler(Looper.getMainLooper())
    private val tree get() = service.tree
    private val journal = AgentJournal(goal, previous)
    override var interval: VerifiedInterval? = null
        private set
    override var reference: PointedControl? = null
        private set
    override var answeredAside = false
        private set
    private var binding: PointedControl? = null
    private var lastIssue = R.string.agent_stuck
    private val ink = PipInkOverlay(service) { fail(R.string.agent_paper_lost) }
    private val answer = AnswerOverlay(service, manager, voice = spoken)
    private val strip = (readyStrip ?: AgentStrip(service, manager)).apply {
        outside = this@AgentRun::outside
        onBoundsChange = ink::onBoundsChange
    }
    private val began = elapsedRealtime()
    private var contentDeadline = 0L
    private var waitedOnBlock = false
    private var limitedLabel: String? = null
    private val needsObservation = goal.asksAboutScreen()
    private var plannedAt = began
    private val draft = wantsEmailDraft(goal)
    private val asksDuration = goal.asksDuration()
    private val consent = service.agentScreenAccess
    private val sharing = consent && !draft
    private var observing = false
    private val vision = sharing && service.agentVision
    private val live = sharing && service.agentLive
    private val recognize = vision && model.recognizeText && !live && call == null && viewer == null
    private var recognitionAttempts = 0
    private var channel = listening?.channel
    private var prepared = listening?.prepared
    private var feed: LiveFeed? = null
    private val quickSetting = service.quickNavigation
    private val quick = quickSetting && !goal.resumesTask()
    @Volatile private var apps: List<LaunchableApp> = emptyList()
    private var namedApps: List<String> = emptyList()
    private var readingApp: LaunchableApp? = null
    private var launched: LaunchableApp? = null
    private var proposedTab: AgentAction.Open? = null
    private var launchMotionUntil = 0L
    private var client: PlannerClient? = null
    private var source: SelectionSource? = null
    private val startingApp get() = initialSource?.takeIf { it == source }?.packageName
    private var currentSearch: PendingSearch? = null
    override var publicSearch: PublicSearchResult? = null
        private set
    private var initialSource: SelectionSource? = null
    override var returnPlace: ReturnPlace? = viewer?.returnPlace ?: previous?.returnPlace
        private set
    private var restoring: ReturnPlace? = null
    private val conversation get() = previous?.takeIf { source != null && source == initialSource }
    private var availableApps: List<String> = emptyList()
    private var navigatedInApp = false
    private var screen: AgentScreen? = null
    // A local approval check never grants the model access to the previous app.
    private var launchReview: ControlScreen? = null
    private val checkedScreen get() = screen?.source ?: launchReview
    private var plannedFrame: ScreenFrame? = null
    private var motionSample: ScreenFrame? = null
    private val mayTrackMotion = !live && viewer == null && call == null && !goal.hasTimingCondition() &&
        !goal.screenAdviceOnly() && !goal.requestsDescription() && goal.referenceAction() == null
    private var previousCorrection: AgentTurn? = null
    private val plannedWithImage get() = plannedFrame != null
    private var output: ControlTarget? = null
    private var phase = Phase.STARTING
    private var awaitingLaunch = false
    override val launchStrip get() = strip.takeIf { active && phase == Phase.CHECKING && awaitingLaunch }
    private var reviewingLaunch = false
    private var reviewingPause: ControlTarget? = null
    private var reviewingStart: StartReview? = null
    private var changedDestination = false
    private var pendingClick = false
    private var dismissingKeyboard = false
    override val verifiedArrival get() = journal.arrival?.takeIf { it.source == source }
    override val interruptionStatus: ExchangeStatus
        get() = if (phase == Phase.CHECKING || pendingClick || ink.hasDispatched || journal.progressed && verifiedArrival == null)
            ExchangeStatus.UNVERIFIED else ExchangeStatus.INTERRUPTED
    private val unfinishedStatus get() = if (journal.progressed || interruptionStatus == ExchangeStatus.UNVERIFIED)
        ExchangeStatus.UNVERIFIED else ExchangeStatus.BLOCKED
    private enum class Signal { CONTENT, TEXT, CONNECTION }
    private class ChangeWait(val arrivalWindow: Int?, val signal: Signal, val check: Runnable)
    private var changeWait: ChangeWait? = null
    private var refreshing = false
    private var changedAgain = false
    private var sameTreeUntil = 0L
    private var revision = 0L
    private var replacedInference = false
    private var retriedInk = false
    @Volatile private var reviewUntil = Long.MAX_VALUE
    @Volatile private var generation = 0L
    @Volatile private var active = true

    private enum class Phase { STARTING, OBSERVING, PLANNING, PREVIEW, REVIEW, PAUSED, ACTING, CHECKING, FINISHED }

    private fun text(id: Int, vararg args: Any) = service.getString(id, *args)
    private val heading get() = if (call != null) text(R.string.call_title)
        else if (live) text(R.string.agent_live_active, model.config.model.removePrefix("realtime/"))
        else model.config.model
    private val pauseButton get() = if (call == null && viewer == null) R.string.pause else R.string.stop
    override fun uses(session: ModelSession) = model === session

    private fun valid() = active && elapsedRealtime() < reviewUntil && (call == null || call.canDispatch()) &&
        ModelSession.current === model && service.agentScreenAccess == consent &&
        service.quickNavigation == quickSetting &&
        (!vision || service.agentVision) && (!recognize || model.recognizeText) &&
        (!live || service.agentLive) && elapsedRealtime() - began < MAX_RUN_MS

    private fun connect() {
        if (!model.config.isValid) return
        if (model.config.isRealtime && channel == null) channel = model.connectRealtime()
        if (viewer == null && (vision || live)) {
            feed = LiveFeed(service, model, channel.takeIf { live }, {
                if (observing || live) fail(R.string.agent_focus) else feed?.follow(null)
            }, task = true, observationChanged = { view, frame, context ->
                val previous = screen
                if (previous != null && (plannedWithImage || !previous.sameRows(view))) {
                    if (frame != null && plannedWithImage && mayTrackMotion && binding == null && client != null &&
                        previous.source.stillMatches(frame.source) && frame.image != plannedFrame?.image) {
                        // Keep a local sample until the proposal tells us which pixels matter.
                        if (motionSample == null) PipTiming.mark("visual_motion_sample")
                        motionSample = frame
                    } else replan(view, frame, context)
                }
            })
        }
    }

    private fun disconnect() {
        previousCorrection = null
        prepared?.cancel()
        prepared = null
        feed?.close()
        feed = null
        channel?.close()
        channel = null
    }

    private fun outside(event: MotionEvent) {
        // Accessibility gestures can arrive from Android's virtual device (-1) or device 0.
        val own = pendingClick && event.deviceId in -1..0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
        if (!own && !ink.touching) service.showHandle()
    }

    override fun start() {
        PipTiming.mark("task_start")
        if (viewer != null) strip.leaveTitleVisible()
        strip.show()
        if (!validAgentGoal(goal)) return fail(R.string.model_refused)
        service.watchContent(false)
        connect()
        main.postDelayed({ fail(R.string.agent_limit) }, MAX_RUN_MS)
        strip.update(PipMood.THINKING, heading, text(R.string.agent_thinking))
        startWhenReady()
    }

    // App resolution stays local until the user approves sharing a list.
    private fun withDirectory(ready: () -> Unit) {
        if (apps.isNotEmpty()) return ready()
        read({ service.agentDirectory().entries() }) { entries ->
            if (!guard()) return@read
            apps = entries
            if (sharing) namedApps = entries.namedApps(service, goal)
            ready()
        }
    }

    private fun startWhenReady() {
        read(tree::sessionSource, ::startFrom)
    }

    private fun startFrom(current: SelectionSource?) {
        if (current == null || !strip.visible) {
            if (elapsedRealtime() - began > 3200) return fail(R.string.screen_unavailable)
            return later(48, ::startWhenReady)
        }
        if ((originWindow != null && current.windowId != originWindow) || attached != null && attached != current ||
            (voiceSource != null && current != voiceSource)) return fail(R.string.agent_focus)
        source = current
        initialSource = current
        phase = Phase.OBSERVING
        if (call?.crossedWindow == true) {
            if (!sharing || tree.isSettings(current) || !journal.progress.singleRead) return fail(R.string.call_moved)
            observing = true
            service.watchContent(true)
            return observe()
        }
        val scope = journal.progress.requestedSource
        if (viewer == null && scope != null) {
            if (goal.resumesTask() && scope.expression != null) return clarify(text(R.string.agent_resume_unclear))
            if (!sharing && scope.explicit) return fail(R.string.agent_needs_screen)
            return withDirectory {
                val matches = apps.filter { scope.matches(it.label) }
                if (!sharing && matches.isNotEmpty()) return@withDirectory fail(R.string.agent_needs_screen)
                if (matches.size > 1 || matches.isEmpty() && scope.explicit) return@withDirectory fail(R.string.agent_missing)
                readingApp = matches.singleOrNull()
                if (readingApp?.label?.let(service::isSettingsName) == true) return@withDirectory fail(R.string.agent_settings_private)
                readingApp?.let(journal.progress::bindReading)
                startRequest(current)
            }
        }
        startRequest(current)
    }

    private fun startRequest(current: SelectionSource) {
        if (needsObservation && !sharing) return fail(R.string.agent_needs_screen)
        val interrupted = if (goal.resumesTask()) conversation?.interruptedTask()
            ?: return clarify(text(R.string.agent_resume_unclear)) else null
        if (viewer != null) {
            if (!sharing || live || tree.isSettings(current)) return fail(R.string.agent_private)
            observing = true
            service.watchContent(true)
            return observe()
        }
        if (tree.isSettings(current)) {
            if (needsObservation) return fail(R.string.agent_settings_private)
            if (journal.progress.repeatDestination != null) return clarify(text(R.string.agent_repeat_unclear))
            return plan(null)
        }
        if (voiceSource != null) service.monitorVoice(this, current, goal, strip)
        if (journal.progress.repeatDestination != null) return repeatSearch(current)
        interrupted?.arrival?.let { place ->
            if (!sharing || current != place.source) return clarify(text(R.string.agent_resume_unclear))
            return withDirectory {
                if (apps.uniqueApp(place.app.label) != place.app) return@withDirectory fail(R.string.agent_missing)
                // Re-read the approved destination. Never launch it again on the strength of history.
                launched = place.app
                observing = true
                service.watchContent(true)
                observe()
            }
        }
        if (sharing && goal.requestsReturn() && previous?.status == ExchangeStatus.COMPLETE) {
            returnPlace?.takeIf { it.source.packageName != current.packageName }?.let { place ->
                return withDirectory {
                    if (apps.uniqueApp(place.app.label) != place.app || !place.app.label.safeActionLabel()) {
                        return@withDirectory fail(R.string.agent_missing)
                    }
                    restoring = place
                    val open = AgentAction.Open(place.app.label, launchOnly = true)
                    read({ service.agentLaunch(goal, open, apps, null) }) { launch ->
                        if (launch?.app != place.app) fail(R.string.agent_missing)
                        else previewLaunch(open, launch, browser = false)
                    }
                }
            }
        }
        if (call == null && prepared == null && !draft && !live && !model.config.isRealtime) {
            val timer = parseCommand(goal) as? Command.Timer
            if (timer != null) return startTimer(AgentAction.Timer(timer))
        }
        if (call == null && prepared == null && !draft) goal.requestedVolume()?.let {
            PipTiming.mark("local_action")
            return consider(AgentAction.Volume(it))
        }
        // A complete, unambiguous launch is local. Never bypass a prediction or delegation.
        if (quick && sharing && !model.config.isRealtime && call == null && prepared == null &&
            (previous == null || conversation?.status == ExchangeStatus.COMPLETE)) {
            val open = goal.localOpen()?.takeIf { journal.progress.visiblePosition == null }
            if (open != null && !service.isSettingsName(open.app)) return withDirectory {
                val app = apps.uniqueApp(open.app)
                if (app == null || !app.label.safeActionLabel()) plan(null)
                else if (journal.nextTurn()) {
                    PipTiming.mark("local_action")
                    consider(open.copy(app = app.label))
                } else fail(R.string.agent_limit)
            }
        }
        val follow = goal.referenceAction()
        val prior = conversation?.takeIf { it.status == ExchangeStatus.COMPLETE }
        val pointed = if (follow == ReferenceAction.PAUSE) prior?.interval?.pause else prior?.reference
        if (pointed != null && follow != null) return resolve(current, pointed, follow, goal.pointOffset())
        if (follow == ReferenceAction.TAP) return clarify(text(R.string.agent_reference_unclear))
        if (goal.pointOffset() != 0) return clarify(text(R.string.agent_order_ambiguous))
        val interval = prior?.interval
        if (sharing && prepared == null && interval?.seconds != null && interval.window == current.windowId &&
            goal.asksElapsed()) {
            service.watchContent(true)
            observing = true
            return observe()
        }
        val visible = needsObservation || goal.proceedsHere() || journal.progress.visiblePosition != null ||
            journal.progress.resultTopic != null || follow == ReferenceAction.POINT && conversation != null ||
            sharing && prepared == null && (goal.requestsCurrentControl() || quick && journal.progress.singleLocalSearch)
        if (readingApp != null && readingApp?.packageName != current.packageName) return plan(null)
        if (attached != null && sharing) {
            // A one-request attachment still needs a fresh, permitted window.
            service.watchContent(true)
            observing = true
            return withDirectory { observe() }
        }
        if (live || sharing && (call != null || visible || readingApp != null)) {
            service.watchContent(true)
            if (needsObservation) {
                prepared?.cancel()
                prepared = null
                observing = true
                return observe()
            }
            if (prepared == null) {
                read({ tree.agentObservation(current, ::valid)?.screen }) { snapshot ->
                    if (!guard()) return@read
                    if (tree.isProtected(current)) return@read fail(R.string.agent_private)
                    if (snapshot == null) return@read plan(null)
                    if (snapshot.requiresPerson()) return@read fail(R.string.agent_challenge)
                    observing = true
                    ready(current, snapshot.forTask(appName(current.packageName)))
                }
                return
            }
        }
        plan(null)
    }

    private fun repeatSearch(current: SelectionSource) {
        prepared?.cancel()
        prepared = null
        val prior = journal.progress.priorSearch
        if (!sharing || prior == null) return clarify(text(R.string.agent_repeat_unclear))
        service.watchContent(true)
        read({ tree.agentObservation(current, ::valid)?.screen }) { fresh ->
            if (!guard()) return@read
            if (fresh == null || fresh.requiresPerson()) return@read fail(R.string.agent_private)
            val page = fresh.forTask(appName(current.packageName))
            if (!prior.stillVisible(current, page)) return@read clarify(text(R.string.agent_repeat_unclear))
            val request = journal.progress.repeatedSearch
            if (request == null) {
                if (journal.progress.repeatDestination.equals("the other app", true) && !prior.asking) {
                    publicSearch = prior.ask()
                    return@read clarify(text(R.string.agent_repeat_site))
                }
                return@read clarify(text(R.string.agent_repeat_unclear))
            }
            if (!journal.nextTurn()) return@read fail(R.string.agent_limit)
            screen = page
            observing = true
            PipTiming.mark("local_action")
            consider(AgentAction.Search(request, resultsOnly = true))
        }
    }

    private fun resolve(current: SelectionSource, pointed: PointedControl, action: ReferenceAction, offset: Int = 0) {
        if (!sharing || pointed.visual && !vision) return fail(R.string.agent_needs_screen)
        prepared?.cancel()
        prepared = null
        observing = true
        service.watchContent(true)
        val started = elapsedRealtime()
        val observedRevision = revision
        read({ tree.agentObservation(current, ::valid)?.screen }) { fresh ->
            if (!guard()) return@read
            if (fresh == null || fresh.requiresPerson()) return@read fail(R.string.agent_private)
            val page = fresh.forAgent(appName(current.packageName), pointed.target.label)
            val target = if (offset == 0) pointed else pointed.adjacent(page, offset)
                ?: return@read clarify(text(R.string.agent_order_ambiguous))
            val row = if (action == ReferenceAction.PAUSE) conversation?.interval?.resolvePause(page, elapsedRealtime())
                else target.resolve(page, pointing = action == ReferenceAction.POINT)
            if (row == null) {
                PipTiming.mark("reference_changed")
                return@read fail(R.string.agent_focus)
            }
            if (action == ReferenceAction.TAP && !journal.progress.bindReference(page, target)) {
                PipTiming.mark("reference_order_changed")
                return@read fail(R.string.agent_focus)
            }
            if (!journal.nextTurn()) return@read fail(R.string.agent_limit)
            screen = page
            binding = target
            PipTiming.mark("local_action")
            val step = if (action == ReferenceAction.POINT) AgentAction.Point(row.id) else AgentAction.Tap(row.id)
            // Only the preview can use this read. Approval and dispatch still recheck the target.
            val recent = !target.visual && observedRevision == revision && elapsedRealtime() - started <= FRESH_REFERENCE_MS
            if (!recent) PipTiming.mark("reference_recheck")
            consider(step, freshReference = recent)
        }
    }

    private fun later(delay: Long, work: () -> Unit) {
        val token = generation
        main.postDelayed({ if (active && generation == token) work() }, delay)
    }

    private fun <T> read(work: () -> T, reply: (T) -> Unit) {
        val token = generation
        service.reads.execute {
            if (!active || token != generation) return@execute
            val result = runCatching(work)
            main.post {
                if (active && token == generation) {
                    result.fold(reply) { fail(R.string.agent_focus) }
                }
            }
        }
    }

    private val verify = Runnable {
        if (!active) {
            source?.let {
                if (!service.sameWindow(it.windowId)) service.showHandle()
                else answer.windowsChanged()
            }
        } else if (phase !in setOf(Phase.STARTING, Phase.CHECKING) && !pendingClick && !focused()) {
            fail(R.string.agent_focus)
        }
    }

    override fun windowProtected(window: SelectionSource) {
        if (!active || !sharing || (!observing && !live && checkedScreen == null)) return
        val checked = checkedScreen
        if (window == source || checked?.windowId == window.windowId && checked.packageName == window.packageName) {
            fail(R.string.agent_private)
        }
    }

    override fun checkWindow() {
        if (source != null && !main.hasCallbacks(verify)) main.postDelayed(verify, 90)
    }

    // An event wakes one pending check. Slow or silent apps still get a bounded fallback.
    private fun afterChange(timeout: Long, arrivalWindow: Int? = null, signal: Signal = Signal.CONTENT, work: () -> Unit) {
        val token = generation
        changeWait?.check?.let(main::removeCallbacks)
        val next = Runnable {
            changeWait = null
            if (active && token == generation) work()
        }
        changeWait = ChangeWait(arrivalWindow, signal, next)
        main.postDelayed(next, timeout)
    }

    private fun wakeCheck(wait: ChangeWait) {
        main.removeCallbacks(wait.check)
        changeWait = null
        main.post(wait.check)
    }

    override fun editorStarted() {
        if (!active || phase != Phase.CHECKING) return
        changeWait?.takeIf { it.signal == Signal.CONNECTION }?.let {
            PipTiming.mark("search_connection_wake")
            wakeCheck(it)
        }
    }

    override fun screenChanged(windowId: Int, window: Boolean, edited: Boolean) {
        if (!active || phase == Phase.PAUSED) return
        if (edited && phase == Phase.STARTING && windowId == originWindow) return fail(R.string.agent_focus)
        if (!observing && launchReview == null && phase != Phase.CHECKING) {
            if (edited && windowId == source?.windowId) return fail(R.string.agent_focus)
            feed?.changed(windowId)
            return
        }
        val wait = changeWait
        if (phase == Phase.CHECKING && !window && wait?.arrivalWindow == windowId) {
            if (edited) return fail(R.string.agent_focus)
            // Only wake the sampler. It must still recheck the destination and focus.
            PipTiming.mark("launch_content_wake")
            return wakeCheck(wait)
        }
        if (source == null) return
        if (windowId != source?.windowId && !(window && phase == Phase.CHECKING)) return
        if (edited && (phase != Phase.CHECKING || dismissingKeyboard)) {
            PipTiming.mark("edit_during_task")
            return fail(R.string.agent_focus)
        }
        revision++
        if (window && sameTreeUntil != 0L) {
            sameTreeUntil = 0
            main.removeCallbacks(refresh)
        }
        val waiting = if (phase == Phase.PLANNING) sameTreeUntil - uptimeMillis() else 0L
        feed?.changed(windowId, repeated = waiting > 0)
        // Focus and layout events can precede the editor's text event.
        if (wait != null) {
            if (wait.signal == Signal.CONTENT || edited || window) wakeCheck(wait)
            return
        }
        if (phase != Phase.PLANNING && phase != Phase.PREVIEW && phase != Phase.REVIEW) return
        if (refreshing) changedAgain = true
        else if (!main.hasCallbacks(refresh)) main.postDelayed(refresh, waiting.coerceAtLeast(48))
    }

    private val refresh: Runnable = Runnable {
        val origin = source ?: return@Runnable
        val previous = checkedScreen ?: return@Runnable
        if (!active || phase != Phase.PLANNING && phase != Phase.PREVIEW && phase != Phase.REVIEW) return@Runnable
        refreshing = true
        val planning = phase == Phase.PLANNING
        val visual = plannedWithImage
        val observed = screen
        val watchingResults = !visual && quick && binding == null && journal.progress.seekingResult
        val since = plannedAt
        read({
            val fresh = if (planning) observation(origin)?.screen else tree.agentSnapshot(origin, ::valid)
            val update = if (planning && observed != null && fresh != null && fresh != previous && !fresh.requiresPerson()) {
                observed.refreshed(fresh).takeUnless {
                    observed.sameRows(it) && (!visual || previous.windowBounds == fresh.windowBounds) ||
                        !visual && previous.counterTick(fresh, previous.pauseButton(goal), elapsedRealtime() - since) ||
                        watchingResults && previous.playbackTick(fresh, elapsedRealtime() - since) ||
                        !visual && asksDuration && previous.hiddenReadout(fresh)
                }
            } else null
            fresh to update
        }) { (fresh, update) ->
            refreshing = false
            if (source != origin || checkedScreen !== previous) return@read
            if (phase != Phase.PLANNING && phase != Phase.PREVIEW && phase != Phase.REVIEW) return@read
            if (fresh?.requiresPerson() == true) return@read fail(R.string.agent_challenge)
            if (fresh != null && (previous.editorSizes != fresh.editorSizes ||
                    phase == Phase.REVIEW && !reviewMatches(previous, fresh))) return@read changedReview(previous, fresh)
            // Some apps send a content event every display tick without changing a single row.
            sameTreeUntil = if (planning && fresh == previous) uptimeMillis() + CAPTURE_INTERVAL_MS else 0
            if (update != null) replan(update)
            if (changedAgain) {
                changedAgain = false
                screenChanged(origin.windowId, false)
            }
        }
    }

    // Replace at most one in-flight decision per step. Clocks and animations must not starve the planner.
    private fun replan(fresh: AgentScreen, image: ScreenFrame? = null, context: String? = null) {
        val current = source ?: return
        val before = screen ?: return
        if (!observing || phase != Phase.PLANNING || client == null || !guard()) return
        if (viewer != null) return fail(R.string.agent_viewer_changed)
        if (!before.source.canRefresh(fresh.source)) return fail(R.string.agent_focus)
        if (replacedInference) return
        advance()
        replacedInference = true
        phase = Phase.OBSERVING
        client?.cancel()
        client = null
        PipTiming.mark("inference_cancelled")
        lastIssue = R.string.agent_focus
        if (!journal.retry("The screen changed. Use only the updated rows and IDs.")) return fail(R.string.agent_focus)
        if (channel != null) {
            disconnect()
            connect()
            if (image != null) feed?.observed(fresh, image, context)
        }
        ready(current, fresh)
    }

    // Reading another app's root can block. Check its package on the read executor.
    private fun focused() = valid() && strip.visible && source != null && tree.activeWindowId() == source?.windowId

    private fun guard(): Boolean {
        if (focused()) return true
        fail(if (elapsedRealtime() >= reviewUntil) R.string.preview_expired else R.string.agent_focus)
        return false
    }

    private fun ControlScreen.forTask(app: String) = forAgent(app, goal)

    private fun appName(pkg: String) = launched?.takeIf { it.packageName == pkg }?.label
        ?: apps.singleOrNull { it.packageName == pkg }?.label
        ?: service.appLabel(pkg)

    private fun observation(current: SelectionSource): AgentObservation? =
        if (viewer == null) tree.agentObservation(current, ::valid)
        else tree.documentSnapshot(current, ::valid)?.let { AgentObservation(it, false) }

    private fun observe(since: Long = elapsedRealtime()) {
        if (!guard()) return
        phase = Phase.OBSERVING
        val current = source ?: return fail(R.string.agent_focus)
        if (!observing) return plan(null)
        strip.update(PipMood.THINKING, heading, text(R.string.agent_seeing), pauseButton, clicked = ::pause)
        read({ observation(current)?.screen?.forTask(appName(current.packageName)) }) { fresh ->
            if (!guard()) return@read
            if (fresh == null) {
                if (!tree.isProtected(current) && elapsedRealtime() - since < 1200L) afterChange(160) { observe(since) }
                else fail(R.string.agent_private)
                return@read
            }
            if (fresh.source.requiresPerson()) return@read fail(R.string.agent_challenge)
            if (asksDuration && conversation != null && !fresh.hasReadout() && elapsedRealtime() - since < 650) {
                return@read afterChange(180) { observe(since) }
            }
            ready(current, fresh)
        }
    }

    private fun observeAgain(current: SelectionSource, previous: AgentScreen, retryBusy: Boolean) {
        if (!guard()) return
        read({ observation(current)?.screen }) { after ->
            if (!guard()) return@read
            if (after == null || !previous.source.canRefresh(after)) return@read fail(R.string.agent_focus)
            ready(current, after.forTask(previous.app), retryBusy)
        }
    }

    // The clock starts on the incomplete page, independent of launch or provider latency.
    private fun settlingContent(current: SelectionSource, page: AgentScreen, retryBusy: Boolean): Boolean {
        val now = elapsedRealtime()
        if (contentDeadline == 0L) contentDeadline = now + SETTLE_MS
        val remaining = contentDeadline - now
        if (remaining <= 0) return false
        afterChange(minOf(remaining, 360L)) { observeAgain(current, page, retryBusy) }
        return true
    }

    private fun ready(current: SelectionSource, fresh: AgentScreen, retryBusy: Boolean = true) {
        if (!guard()) return
        if (viewer != null) {
            if (!checkDocument(fresh, viewer)) return
            // A viewer can publish the title before the body.
            if (!viewer.hasBody(fresh) && settlingContent(current, fresh, retryBusy)) return
        }
        screen = fresh
        if (limitedLabel == null && !journal.progressed && source == initialSource &&
            !live && call == null && viewer == null && binding == null) limitedLabel = journal.progress.reviewLiteral
        // Scrolling would change the referent of "the second one". Let a loading list settle in place.
        val position = journal.progress.visiblePosition
        if (position != null && fresh.orderedItem(position) == null) {
            if (position > 0 && fresh.awaitingRows(position) && settlingContent(current, fresh, retryBusy)) return
            return clarify(text(R.string.agent_order_ambiguous))
        }
        contentDeadline = 0L
        if (finishSearch(fresh)) return
        if (limitedLabel != null) return plan(null)
        if (journal.progress.repeatedSearch != null) return fail(R.string.agent_unverified)
        if (journal.progress.resultTopic != null) {
            val matches = journal.progress.matchingTitles(fresh)
            if (matches.size > 1) return clarify(text(R.string.agent_multiple_titles))
            val item = matches.singleOrNull()?.let { match -> fresh.items.singleOrNull { it.target == match } }
            if (item != null && currentSearch?.verifiedOn(fresh) != false) {
                if (!journal.nextTurn()) return fail(R.string.agent_limit)
                PipTiming.mark("local_action")
                return consider(AgentAction.Point(item.id))
            }
        }
        if (quick && !live && call == null && prepared == null && journal.feedback == null) {
            val proposal = proposedTab
            val local = when {
                position != null -> journal.progress.localItem(fresh)
                sharing && journal.turns == 0 && !replacedInference && current == initialSource &&
                    currentSearch == null && binding == null && viewer == null -> when {
                    attached == null && journal.progress.singleLocalSearch -> journal.progress.localSearch(fresh)
                    else -> journal.progress.localTab(fresh)?.takeUnless { service.keyboardVisible() }
                }
                proposal != null && journal.turns == 2 && currentSearch == null && binding == null &&
                    viewer == null && launched?.packageName == current.packageName ->
                    journal.progress.operationPreview(fresh, proposal)
                else -> null
            }
            if (local != null) {
                // Android can repeat the same bounds partway through the launch animation.
                val remaining = launchMotionUntil - elapsedRealtime()
                if (position == null && remaining > 0) {
                    PipTiming.mark("review_launch_moving")
                    return later(remaining) { observeAgain(current, fresh, retryBusy) }
                }
                if (!journal.nextTurn()) return fail(R.string.agent_limit)
                PipTiming.mark("local_action")
                return consider(local, afterTab = position == null && proposal != null)
            }
        }
        // Android already exposed a unique search control for this confirmed query.
        val search = currentSearch
        if (quick && sharing && search != null && launched?.packageName == search.packageName &&
            prepared == null && call?.crossedWindow != true && viewer == null && binding == null &&
            journal.feedback == null && !replacedInference) {
            val remaining = launchMotionUntil - elapsedRealtime()
            if (!navigatedInApp && search.input == PendingSearch.Input.MISSING && remaining > 0) {
                PipTiming.mark("search_launch_moving")
                return later(remaining) { observeAgain(current, fresh, retryBusy) }
            }
            val local = search.nextControl(fresh, journal.progress, namedApps, justOpened = !navigatedInApp)
            if (local != null) return plan(null, local)
        }
        if (vision && fresh.source.visionSafe && journal.progress.keypad == null) {
            feed?.frameFor(fresh)?.let { return prepareImage(current, fresh, it) }
            feed?.follow(null)
            // Waiting for Android's per-window quota does not spend the stale-frame retry.
            val cooldown = service.captureInterval.remaining(current.windowId, uptimeMillis())
            if (retryBusy && cooldown > 0) {
                return later(cooldown) { observeAgain(current, fresh, retryBusy = true) }
            }
            val token = generation
            val onBusy: ((Long) -> Unit)? = if (!retryBusy) null else ({ delay ->
                if (active && token == generation) later(delay) { observeAgain(current, fresh, retryBusy = false) }
            })
            val capturedRevision = revision
            service.agentImage(fresh.source, { token == generation && valid() }, onBusy, feed?.thumbnails, denied = {
                if (active && token == generation) fail(R.string.agent_private)
            }) { image ->
                if (!active || token != generation || !guard()) return@agentImage
                if (image == null && revision == capturedRevision) return@agentImage plan(null)
                read({
                    val result = observation(current)
                    val context = if (live && image != null && fresh.canShareImage(result?.screen)) fresh.liveContext() else null
                    result to context
                }) check@{ (result, context) ->
                    if (!guard()) return@check
                    val after = result?.screen ?: return@check fail(R.string.agent_private)
                    if (after.requiresPerson()) return@check fail(R.string.agent_challenge)
                    if (!fresh.source.canRefresh(after)) return@check fail(R.string.agent_focus)
                    if (image != null && revision == capturedRevision && !result.retried &&
                        image.forScreen(after, elapsedRealtime()) != null) {
                        feed?.observed(fresh, image, context)
                        prepareImage(current, fresh, image)
                    } else if (after.visionSafe && onBusy != null) {
                        PipTiming.mark("capture_stale")
                        onBusy(service.captureInterval.remaining(current.windowId, uptimeMillis()))
                    } else {
                        screen = after.forTask(fresh.app)
                        plan(null)
                    }
                }
            }
        } else plan(null)
    }

    private fun prepareImage(origin: SelectionSource, page: AgentScreen, frame: ScreenFrame) {
        if (!recognize || !journal.progress.reading && !needsObservation ||
            !frame.canReadText(page, elapsedRealtime())) return plan(frame)
        if (recognitionAttempts >= 2) return plan(null)
        recognitionAttempts++
        val token = generation
        val at = revision
        frame.recognize(page, { token == generation && valid() && model.recognizeText }) { text ->
            if (token != generation || !guard() || !model.recognizeText) return@recognize
            if (text?.restricted == true) return@recognize fail(R.string.agent_private)
            // OCR may outlive a transition. Bind the text and image to the same fresh native page.
            read({ tree.agentSnapshot(origin, ::valid) }) { fresh ->
                if (!guard()) return@read
                if (fresh == null || fresh.requiresPerson()) return@read fail(R.string.agent_private)
                if (at != revision || !page.source.stillMatches(fresh)) return@read refreshPlan()
                if (text == null || !frame.fresh()) {
                    if (recognitionAttempts >= 2) return@read fail(R.string.agent_private)
                    PipTiming.mark("ocr_refresh")
                    observeAgain(origin, page, retryBusy = true)
                } else plan(frame, recognized = text)
            }
        }
    }

    private fun checkDocument(page: AgentScreen, read: ViewerRead): Boolean {
        when {
            page.source.editorSizes.isNotEmpty() || !page.source.visionSafe -> fail(R.string.agent_private)
            !journal.progress.openedDocument(read.title, page) -> fail(R.string.agent_viewer_changed)
            else -> return true
        }
        return false
    }

    private fun plan(frame: ScreenFrame?, searchStep: AgentAction? = null, recognized: ScreenText? = null) {
        if (!guard()) return
        // The capture denial can arrive after the worker finished reading the tree.
        if ((screen != null || frame != null) && source?.let(tree::isProtected) == true)
            return fail(R.string.agent_private)
        if (viewer != null) {
            val page = screen ?: return fail(R.string.agent_viewer_changed)
            if (!checkDocument(page, viewer)) return
            if (frame == null && !viewer.hasBody(page)) return fail(R.string.agent_viewer_unreadable)
        }
        // A visual decision must be replaced with a checked view of the new pixels.
        if (replacedInference && plannedWithImage && frame == null) return fail(R.string.agent_focus)
        when (journal.progress.orderChoices(screen)) {
            OrderChoices.UNAVAILABLE -> return clarify(text(R.string.agent_order_unverified))
            OrderChoices.UNRECOGNIZED -> {
                lastIssue = R.string.agent_order_unverified
                if (!journal.retry("Cannot verify these sort options. Return with back and continue, or stop."))
                    return clarify(text(lastIssue))
            }
            null -> Unit
        }
        if (!journal.nextTurn()) return fail(R.string.agent_limit)
        phase = Phase.PLANNING
        plannedAt = elapsedRealtime()
        plannedFrame = frame
        if (frame != null && vision && viewer == null && call?.crossedWindow != true) {
            screen = screen?.withIcons()
        } else if (screen?.icons?.isNotEmpty() == true) screen = screen?.copy(icons = emptyList())
        val page = screen
        limitedLabel?.let { label ->
            if (journal.turns !in 1..2 || journal.progressed) return fail(R.string.agent_unverified)
            if (page == null || namedApps.isNotEmpty() || source != initialSource)
                return fail(R.string.agent_target_missing)
            val row = page.literalControl(label) ?: return fail(R.string.agent_target_missing)
            val local = page.source.copy(targets = listOf(row.target), searchField = null)
            val projection = AgentScreen(local, "Current app", listOf(row))
            return requestPlan(AgentTurn(goal, projection, emptyList(), emptyList(), journal.feedback))
        }
        if (page != null) currentSearch = currentSearch?.assessScope(page)
        val search = currentSearch
        if (search?.scopedMiss(page) == true && search.constrainedBy(goal)) {
            return clarify(text(R.string.agent_search_empty))
        }
        if (searchStep != null) {
            feed?.follow(null)
            PipTiming.mark("local_action")
            return consider(searchStep)
        }
        // A goal-only turn must also leave the Realtime side channel paused.
        feed?.follow(if (observing) source?.takeUnless(tree::isSettings)?.windowId else null)
        screen?.let { journal.rememberSelection(it, goal, namedApps) }
        val checkNumber = output?.let { screen?.source?.targets?.contains(it) } == true
        val keypad = if (page == null) null else journal.progress.keypad?.let {
            it.state(page) ?: return fail(R.string.agent_keypad_unavailable)
        }
        // The current readout establishes the next literal key. Each tap still needs a new observation.
        if (keypad != null && !checkNumber && quick && !live && call == null && prepared == null) {
            val key = keypad.next() ?: return fail(R.string.agent_unverified)
            feed?.follow(null)
            PipTiming.mark("local_action")
            return consider(key)
        }
        val guidance = journal.feedback ?: search?.recovery(page)
        val turn = AgentTurn(goal, screen, journal.history, namedApps, guidance, frame,
            checkNumber, journal.progressed, previous = conversation, availableApps = availableApps,
            keyboard = screen != null && service.keyboardVisible(onFailure = false), delegated = call != null,
            readOnly = viewer != null, needsSource = readingApp != null && page == null, keypad = keypad,
            answerOnly = call?.crossedWindow == true, objective = journal.progress.objective.snapshot, recognized = recognized,
            suggestTab = page != null && !navigatedInApp &&
                launched?.packageName == page.source.packageName && journal.progress.canSuggestTab())
        requestPlan(turn)
    }

    private fun requestPlan(turn: AgentTurn) {
        motionSample = null
        if (turn.repeatsCorrection(previousCorrection)) {
            PipTiming.mark("retry_unchanged")
            return fail(lastIssue)
        }
        val early = prepared
        val status = if (turn.frame != null) R.string.agent_seeing else R.string.agent_thinking
        strip.update(PipMood.THINKING, heading, text(status), pauseButton, clicked = ::pause)
        val request = model.newRequest()
        val connection = channel
        client = request
        val token = generation
        val expected = source
        // Only paper strokes can stream before the full result has been validated.
        val paper = conversation?.drawing
        val sketch = turn.screen == null && !draft && journal.progress.canOfferPaper(edit = paper != null)
        if (paper != null && sketch) ink.waitForEdit(paper, strip.bounds)
        var painting = false
        fun current() = active && token == generation && client === request
        val stream = InkStream(
            invalid = { main.post { if (current() && guard()) invalidInk(request, connection) } }
        ) { strokes ->
            if (sketch && paper == null && quick) main.post {
                if (!current() || !guard()) return@post
                if (!painting) {
                    strip.reveal()
                    strip.update(PipMood.WORKING, heading, text(R.string.agent_painting), pauseButton, clicked = ::pause)
                }
                val bounds = strip.bounds
                if (!strokes.all { ink.append(it, bounds) }) return@post fail(R.string.agent_canvas_missing)
                if (!painting) PipTiming.mark("first_ink")
                painting = true
            }
        }
        service.requests.execute {
            val result = if (token != generation || !valid() || tree.sessionSource() != expected || token != generation) {
                PlannerResult(error = PlannerError.CANCELLED)
            } else {
                val prediction = early?.takeIf { connection != null || service.earlyPlanning }
                request.propose(turn, prediction, connection, stream)
            }
            main.post {
                if (!current()) return@post
                val action = result.action
                if (motionSample != null && !replacedInference && turn.screen != null && action != null &&
                    action !is AgentAction.Tap && !action.usesWindowOnly(goal) && action !is AgentAction.Blocked &&
                    action != AgentAction.Wait && phase == Phase.PLANNING && observing) {
                    return@post replan(turn.screen)
                }
                prepared = null
                client = null
                feed?.follow(null)
                if (paper != null && (result.action as? AgentAction.Draw)?.append != true) ink.clear()
                if (guard()) received(turn, expected, result, painting)
            }
        }
    }

    private fun invalidInk(request: PlannerClient, connection: RealtimeChannel?) {
        PipTiming.mark("invalid_ink")
        advance()
        client = null
        request.cancel()
        if (connection != null) disconnect()
        if (retriedInk) return fail(R.string.agent_format)
        retriedInk = true
        if (connection != null) connect()
        retry("Invalid stroke. Choose one action for the goal. Only for requested artwork use curves with 3 to 8 distinct points. " +
            "Close each row before starting the next. Never repeat the same coordinates.", R.string.agent_format)
    }

    private fun received(turn: AgentTurn, expected: SelectionSource?, result: PlannerResult, painting: Boolean) {
        previousCorrection = turn.takeIf {
            it.feedback != null && !live && channel == null && (result.action != null || result.error == PlannerError.INVALID_REPLY)
        }
        if (BuildConfig.DEBUG) {
            // A proposal includes refusals and is not a dispatch.
            val step = result.action
            val kind = when {
                result.error != null -> "error_" + result.error.name.lowercase()
                step is AgentAction.Blocked -> "blocked_" + (step.reason?.name?.lowercase() ?: "unspecified")
                step != null -> step.javaClass.simpleName.lowercase()
                else -> "empty"
            }
            PipTiming.mark("proposal_$kind")
            if (result.objective != null) PipTiming.mark("checklist_proposed")
        }
        if (result.error == PlannerError.EXPIRED_IMAGE) {
            if (replacedInference || expected == null || turn.screen == null) return fail(R.string.agent_focus)
            PipTiming.mark("capture_expired_in_queue")
            advance()
            replacedInference = true
            phase = Phase.OBSERVING
            return observeAgain(expected, turn.screen, retryBusy = true)
        }
        if (painting && result.action != null && (result.action !is AgentAction.Draw || result.action.canvas != null)) {
            return retry("The streamed drawing changed. Return only the drawing.", R.string.agent_format)
        }
        when {
            result.error == PlannerError.INVALID_REPLY -> {
                val correction = when {
                    journal.progress.requestedSearch ->
                        """Use {"appSearch":"app name","query":"exact topic"} inside a named app. The search tool accepts only GOOGLE or YOUTUBE for public queries."""
                    turn.screen != null -> "Use a single current row ID for an action. Never combine an answer with an action."
                    else -> "For an answer, use one short plain sentence without private values."
                }
                retry("Return just one supported JSON object. $correction", R.string.agent_format)
            }
            result.action == null -> fail(result.problem() ?: R.string.agent_format)
            result.action is AgentAction.Navigate && result.action.key == SystemNavigation.HIDE_KEYBOARD &&
                result.action.follow && !turn.keyboard && !journal.progress.requestsNavigation(result.action.key) ->
                retry("The keyboard was not visible in that observation. Check the current screen.", R.string.agent_focus)
            else -> {
                if (result.objective != null) {
                    if (draft || turn.answerOnly || turn.readOnly || turn.keypad != null ||
                        !journal.progress.acceptObjective(result.objective)) {
                        return retry("Keep the original goal and requirements. Return just one next action.",
                            R.string.agent_format)
                    }
                    screen?.let(journal.progress.objective::observe)
                }
                PipTiming.mark("valid_action")
                consider(result.action)
            }
        }
    }

    override fun prepareToType() {
        pause()
        if (active && phase != Phase.PAUSED) service.showHandle()
    }

    private fun pause() {
        if (!active) return
        if (call != null) return LiveCallService.stop()
        if (viewer != null) {
            service.showHandle()
            return
        }
        if (phase !in setOf(Phase.OBSERVING, Phase.PLANNING, Phase.PREVIEW)) return
        service.endVoiceFollowUp()
        advance()
        disconnect()
        client?.cancel()
        client = null
        ink.clear()
        service.clearCursor()
        service.watchContent(false)
        phase = Phase.PAUSED
        strip.update(PipMood.PAUSED, heading, text(R.string.agent_paused), R.string.resume) {
            if (phase == Phase.PAUSED && guard()) {
                connect()
                if (observing) service.watchContent(true)
                val pointed = binding
                val step = goal.referenceAction()
                if (pointed != null && step != null) resolve(checkNotNull(source), pointed, step)
                else observe()
            }
        }
    }

    private fun advance() {
        generation++
        replacedInference = false
        launchReview = null
        main.removeCallbacks(refresh)
        changeWait?.check?.let(main::removeCallbacks)
        changeWait = null
        refreshing = false
        changedAgain = false
        sameTreeUntil = 0
    }

    private fun retry(issue: String, failure: Int = R.string.agent_stuck) {
        if (binding != null || viewer != null || limitedLabel != null || journal.progress.repeatDestination != null)
            return fail(failure)
        if (elapsedRealtime() >= reviewUntil) return fail(R.string.preview_expired)
        reviewUntil = Long.MAX_VALUE
        lastIssue = failure
        if (BuildConfig.DEBUG) PipTiming.mark("replan_" + service.resources.getResourceEntryName(failure))
        if (!journal.retry(issue)) return fail(failure)
        PipTiming.mark("replan")
        if (!observing) service.watchContent(false)
        ink.clear()
        phase = Phase.OBSERVING
        strip.update(PipMood.THINKING, heading, text(R.string.agent_retry), pauseButton, clicked = ::pause)
        afterChange(100) { observe() }
    }

    private fun consider(action: AgentAction, freshReference: Boolean = false, afterTab: Boolean = false) {
        if (journal.progress.orderChoices(screen) == OrderChoices.UNRECOGNIZED &&
            action != AgentAction.Navigate(SystemNavigation.BACK, follow = true))
            return clarify(text(R.string.agent_order_unverified))
        if (action is AgentAction.Blocked) return blocked(screen, action.reason)
        if (screen != null) limitedLabel?.let { label ->
            val row = screen?.literalControl(label) ?: return fail(R.string.agent_target_missing)
            val allowed = if (row.target.editor) action == AgentAction.Type(row.id, label, submit = true)
                else action == AgentAction.Tap(row.id) || action == AgentAction.Point(row.id)
            if (!allowed) return fail(R.string.agent_outside_goal)
        }
        reviewingStart = if (afterTab && action is AgentAction.Tap) screen?.let { page ->
            page.item(action.id)?.target?.takeIf { it.operation() == "start" }?.let { StartReview(page.source, it) }
        } else null
        if ((viewer != null || call?.crossedWindow == true) &&
            (action !is AgentAction.Answer || action.anchor != null)) {
            return fail(R.string.agent_read_only)
        }
        val expected = readingApp
        if (expected != null) {
            val asking = action is AgentAction.Answer && (action.text.endsWith('?') || action.text.endsWith('？'))
            val opening = action is AgentAction.Open && action.target == null && action.app.equals(expected.label, true)
            val inspecting = action == AgentAction.Inspect && source?.packageName == expected.packageName
            if (action is AgentAction.Launch && !opening) return fail(R.string.agent_outside_goal)
            if (!opening && !inspecting && !asking && screen?.source?.packageName != expected.packageName) {
                if (journal.feedback != null || journal.progressed) return fail(R.string.agent_unverified)
                return retry("Use open for the exact app named in the request. Check its screen before answering.",
                    R.string.agent_unverified)
            }
        }
        val keypad = journal.progress.keypad
        val page = screen
        if (keypad != null && page != null && action !is AgentAction.Done) {
            if (action !is AgentAction.Tap || !keypad.accepts(page, action)) {
                if (journal.feedback != null) return fail(R.string.agent_unverified)
                return retry("Select only the visible key matching the requested symbol.",
                    R.string.agent_unverified)
            }
        }
        if (action is AgentAction.Group) return inspectGroup(action, page)
        // Drafts must stay isolated even if an app name occurs in the text.
        if (draft && action !is AgentAction.Draft && action !is AgentAction.Answer) return fail(R.string.agent_draft_only)
        if (action is AgentAction.Done && journal.progress.reading && page != null && keypad == null &&
            (currentSearch == null || currentSearch?.verifiedOn(page) == true)) {
            return retry("The user still needs an answer. Answer from the current evidence, or report what is missing.",
                R.string.agent_unverified)
        }
        if (journal.progress.adviceOnly(action, page)) return fail(when {
            journal.progress.reading || journal.progress.canPoint() || goal.screenAdviceOnly() -> R.string.agent_read_only
            journal.progress.requestedSearch -> R.string.agent_search_scope
            else -> R.string.agent_outside_goal
        })
        if (action is AgentAction.Draw && action.canvas == null &&
            !journal.progress.canOfferPaper(edit = conversation?.drawing != null)) {
            return retry("A drawing cannot complete this task. Continue the requested operation.", R.string.agent_unverified)
        }
        if (journal.repeatsStalledPane(screen, action)) return fail(R.string.agent_scroll_stalled)
        if (journal.repeatsScroll(screen, action)) {
            return retry("Already scanned this list in both directions. Use another route or report blocked.")
        }
        if (goal.screenAdviceOnly() && action !is AgentAction.Answer && action !is AgentAction.Point &&
            action != AgentAction.Wait && action != AgentAction.Inspect) {
            return fail(R.string.agent_read_only)
        }
        val search = currentSearch
        journal.progress.results(search, screen)
        if (search?.scopedMiss(screen) == true && action is AgentAction.Answer) {
            return clarify(text(R.string.agent_search_empty))
        }
        if (search?.scopedMiss(screen) == true && (action is AgentAction.Type || action == AgentAction.Submit ||
                action is AgentAction.Launch)) {
            return retry("Do not repeat a search or switch apps. Check another visible collection here or report blocked.",
                R.string.agent_search_empty)
        }
        if (search?.verifiedOn(screen) == true && screen?.emptyResults() == true &&
            (action is AgentAction.Done || action is AgentAction.Answer && !action.text.endsWith('?'))) {
            return retry("There are no matches. Check filters or ask before changing the requested search.",
                R.string.agent_unverified)
        }
        if (search != null && (action is AgentAction.Done || action is AgentAction.Answer ||
                action is AgentAction.Launch && action.launchOnly || action is AgentAction.Navigate && !action.follow) &&
            !search.verifiedOn(screen)) {
            val issue = if (search.input == PendingSearch.Input.MISSING) {
                "The app was opened but no search was performed. Use its search field or report blocked."
            } else {
                "No result for the requested search is visible. Check the search controls, wait if loading or report blocked."
            }
            return retry(issue, R.string.agent_unverified)
        }
        val current = screen
        if (source?.let(tree::isSettings) == true && !action.availableFromSettings()) {
            return fail(R.string.agent_settings_private)
        }
        when (action) {
            is AgentAction.Answer -> reply(action)
            is AgentAction.Draft -> {
                if (observing || journal.progressed) return fail(R.string.agent_draft_only)
                present { answer.show(action) }
            }
            AgentAction.Inspect -> {
                if (!sharing) return fail(R.string.agent_needs_screen)
                if (observing) return retry("The current screen is already provided. Use the visible rows.")
                observing = true
                service.watchContent(true)
                withDirectory { observe() }
            }
            AgentAction.Apps -> {
                if (!sharing) return fail(R.string.agent_needs_screen)
                withDirectory { shareApps() }
            }
            is AgentAction.LocateApp -> {
                if (!sharing) return fail(R.string.agent_needs_screen)
                val suggested = availableApps.any { it.equals(action.app, true) }
                val discovery = suggested && journal.progress.singleRead && !goal.asksForExplanation()
                if (!discovery && !journal.progress.canLocateApp(action.app) || search != null) {
                    return retry("An icon cannot complete this goal. For a control inside an app use open with pointAt.",
                        R.string.agent_unverified)
                }
                if (!goal.supplies(action.app) && !suggested) {
                    return retry("Use an app named by the user or request available apps.", R.string.agent_missing)
                }
                withDirectory { locateApp(action) }
            }
            is AgentAction.Settings -> launch(action)
            is AgentAction.Launch -> {
                if (action is AgentAction.Open && service.isSettingsName(action.app)) launch(action)
                else withDirectory { launch(action) }
            }
            is AgentAction.Draw -> draw(action)
            is AgentAction.Navigate -> navigate(action)
            is AgentAction.Volume -> volume(action)
            else -> {
                if (current == null) return fail(when {
                    !sharing -> R.string.agent_needs_screen
                    journal.progress.requestedSearch -> R.string.agent_search_scope
                    else -> R.string.agent_no_labels
                })
                when (action) {
                    is AgentAction.Done -> confirmFrame { finishWithEvidence(action.evidence) }
                    AgentAction.Submit -> submitFocusedSearch(current)
                    is AgentAction.Swipe, is AgentAction.Drag -> gesture(action, current)
                    AgentAction.Wait -> {
                        if (!journal.begin(current, action)) return fail(R.string.agent_stuck)
                        strip.update(PipMood.THINKING, heading, text(R.string.agent_wait), pauseButton, clicked = ::pause)
                        waitForUpdate(current, elapsedRealtime() + SETTLE_MS)
                    }
                    else -> target(action, current, checkedForReview = freshReference)
                }
            }
        }
    }

    private fun inspectGroup(action: AgentAction.Group, page: AgentScreen?) {
        val origin = source ?: return fail(R.string.agent_focus)
        if (!sharing || draft || !observing || page == null || tree.isSettings(origin))
            return fail(R.string.agent_needs_screen)
        val detail = page.inGroup(action.id)
        if (detail == null || !journal.begin(page, action)) {
            return retry("Choose a group from this overview only once, or use a current row.")
        }
        phase = Phase.OBSERVING
        read({ tree.agentSnapshot(origin, ::valid) }) { fresh ->
            if (!guard()) return@read
            if (fresh == null || fresh.requiresPerson()) return@read fail(R.string.agent_private)
            if (!page.source.stillMatches(fresh)) return@read refreshPlan()
            screen = detail
            plan(null)
        }
    }

    private fun blocked(page: AgentScreen?, obstacle: BlockReason?) {
        journal.progress.objective.blocked()
        if (viewer != null) return fail(R.string.agent_viewer_unreadable)
        if (obstacle != null && obstacle != BlockReason.MISSING_TARGET &&
            obstacle != BlockReason.KEYBOARD && obstacle != BlockReason.LOADING) return fail(obstacle.message)
        // A goal-only prediction can lack the very controls the user named.
        if (page == null && !observing && !draft && journal.turns == 1 && !journal.progressed &&
            journal.feedback == null && call == null && !live && readingApp == null && binding == null &&
            (obstacle == null || obstacle == BlockReason.MISSING_TARGET)) {
            if (!goal.requestsCurrentControl()) {
                if (obstacle != BlockReason.MISSING_TARGET || conversation != null)
                    return fail(obstacle?.message ?: R.string.agent_declined)
                limitedLabel = journal.progress.reviewLiteral ?: return fail(R.string.agent_target_missing)
            }
            if (!sharing) return fail(R.string.agent_needs_screen)
            if (source?.let(tree::isSettings) != false) return fail(R.string.agent_settings_private)
            PipTiming.mark("inspect_after_block")
            lastIssue = R.string.agent_target_missing
            if (!journal.retry("No action was taken. Check the named control. Never guess another target."))
                return fail(lastIssue)
            return consider(AgentAction.Inspect)
        }
        val search = currentSearch
        if (search?.scopedMiss(page) == true || search?.verifiedOn(page) == true && page?.emptyResults() == true)
            return clarify(text(R.string.agent_search_empty))
        if (page != null && (page.searchInProgress() || obstacle == BlockReason.LOADING) &&
            !waitedOnBlock && binding == null && call?.crossedWindow != true &&
            journal.feedback == null && journal.begin(page, AgentAction.Wait)) {
            waitedOnBlock = true
            phase = Phase.OBSERVING
            strip.update(PipMood.THINKING, heading, text(R.string.agent_wait), pauseButton, clicked = ::pause)
            return waitForUpdate(page, elapsedRealtime() + SETTLE_MS, requireChange = true,
                timeout = obstacle?.message ?: R.string.agent_unverified)
        }
        if (journal.feedback != null) return fail(lastIssue)
        if (page != null && obstacle == null && !journal.progressed && journal.turns == 1 &&
            call == null && !live && binding == null && goal.requestsCurrentControl()) {
            return retry("No action was taken. Check the refreshed controls and their containing lists. " +
                "Try a different route to the same target or report why you cannot proceed.", R.string.agent_no_route)
        }
        if (obstacle != null) {
            if (page == null || binding != null || call?.crossedWindow == true || !observing ||
                journal.progress.keypad != null || obstacle == BlockReason.LOADING) return fail(obstacle.message)
            val keyboard = service.keyboardVisible(onFailure = false)
            val hint = if (keyboard) "The keyboard is visible. Consider hideKeyboard with continue to reveal controls."
                else "Check other visible groups or a different navigation route in this app."
            return retry("The target was not available. Use a different strategy on the refreshed screen. $hint",
                if (keyboard) R.string.agent_keyboard_blocking else R.string.agent_target_missing)
        }
        if (page == null) return fail(R.string.agent_declined)
        if (page.searchInProgress()) return fail(R.string.agent_unverified)
        val reason = if (page.items.isEmpty()) R.string.agent_no_labels else R.string.agent_no_route
        // Keep a failed delegation out of the live answer history.
        if (call != null) return fail(reason)
        clarify(text(reason))
    }

    private fun waitForUpdate(
        current: AgentScreen, until: Long, requireChange: Boolean = false, timeout: Int = R.string.agent_unverified
    ) {
        // Spinner events are frequent. Don't spend a model turn on every frame.
        afterChange((until - elapsedRealtime()).coerceIn(0L, 650L)) {
            val origin = source ?: return@afterChange fail(R.string.agent_focus)
            read({ tree.agentSnapshot(origin, ::valid)?.forTask(current.app) }) { fresh ->
                if (!guard()) return@read
                if (fresh?.source?.requiresPerson() == true) return@read fail(R.string.agent_challenge)
                if (fresh != null && fresh.source.editedSince(current.source)) {
                    return@read fail(R.string.agent_focus)
                }
                when {
                    fresh != null && requireChange && !current.source.canRefresh(fresh.source) -> fail(R.string.agent_focus)
                    fresh != null && fresh.hasUpdate(current) && (!requireChange || !fresh.searchInProgress()) ->
                        ready(origin, fresh)
                    elapsedRealtime() < until -> waitForUpdate(current, until, requireChange, timeout)
                    fresh == null -> fail(R.string.agent_private)
                    vision && !requireChange -> ready(origin, fresh)
                    else -> fail(timeout)
                }
            }
        }
    }

    private fun present(
        answerText: String? = null, status: ExchangeStatus = ExchangeStatus.COMPLETE, show: () -> Boolean
    ) {
        if (answerText != null) ChatTasks.finish(answerText, status)
        stop()
        call?.handoff()
        service.clearCursor()
        ink.clear()
        strip.close()
        if (!show()) {
            service.showHandle()
            return
        }
        PipTiming.mark(when {
            answerText == null -> "draft_shown"
            status == ExchangeStatus.COMPLETE -> "answer_shown"
            else -> "clarification_shown"
        })
        if (answerText == null || source?.let {
            service.queueVoiceFollowUp(this, it, goal, answerText, keepAnswer = true, status = status)
        } != true) {
            service.endVoiceFollowUp()
        }
    }

    private fun canContinue(origin: SelectionSource) = ModelSession.current === model &&
        service.agentScreenAccess == consent && service.quickNavigation == quickSetting &&
        (!vision || service.agentVision) && (!live || service.agentLive) && service.sameWindow(origin.windowId)

    private fun clarify(message: String) {
        val origin = source ?: return fail(R.string.agent_focus)
        if (call != null || voiceSource == null) return finish(message, PipMood.ERROR, clarify = true)
        val status = unfinishedStatus
        present(message, status) {
            answer.show(AgentAction.Answer(message), null) { next ->
                canContinue(origin) && service.beginAgent(next, model, origin.windowId,
                    previous = conversation.followedBy(goal, message, status).copy(publicSearch = publicSearch))
            }
        }
    }

    private fun showFollowUp(
        message: String, drawing: InkDrawing? = null, status: ExchangeStatus = ExchangeStatus.COMPLETE
    ) {
        val origin = source ?: return
        if (!canContinue(origin)) {
            service.showHandle()
            return
        }
        val context = conversation.followedBy(goal, message, status).copy(
            drawing = drawing, interval = interval, returnPlace = returnPlace, reference = reference, publicSearch = publicSearch
        )
        main.removeCallbacksAndMessages(null)
        strip.close()
        service.clearCursor()
        val shown = answer.show(AgentAction.Answer(message), null, compose = true) { next ->
            canContinue(origin) && service.beginAgent(next, model, origin.windowId, previous = context)
        }
        if (!shown) service.showHandle()
    }

    private fun reply(action: AgentAction.Answer, checkingSince: Long = elapsedRealtime()) {
        if (needsObservation && screen == null) return fail(R.string.agent_needs_screen)
        if (output != null || !journal.progress.canAnswer(action.text, journal.progressed)) {
            val hint = if (!journal.progressed && !pendingClick && output == null)
                "An answer cannot perform this task. Choose one permitted action or report the obstacle."
            else "An answer cannot confirm that action. Verify the requested result."
            return retry(hint, R.string.agent_unverified)
        }
        val observed = screen
        if (!isValidAnswer(action, observed)) return fail(R.string.agent_unverified)
        val origin = source ?: return fail(R.string.agent_focus)
        val frame = plannedFrame
        fun show(placement: AgentScreen?) {
            journal.progress.objective.observe(placement)
            if (!journal.progress.canAnswer(action.text, journal.progressed)) return fail(R.string.agent_unverified)
            if (placement != null && action.anchor != null) {
                placement.item(action.anchor)?.let { reference = PointedControl(placement, it.target, frame) }
            }
            val question = action.text.endsWith('?') || action.text.endsWith('？')
            val clarify = question && !journal.progress.allObserved
            val status = if (clarify) unfinishedStatus else ExchangeStatus.COMPLETE
            // A same-window answer can leave an interrupted request available for explicit resumption.
            answeredAside = !question && !draft && viewer == null && call?.crossedWindow != true &&
                journal.progress.singleRead && !journal.progressed && !pendingClick &&
                conversation?.interruptedTask() != null
            if (call != null) return finish(action.text, if (clarify) PipMood.ERROR else PipMood.DONE,
                clarify = clarify, evidence = placement)
            present(action.text, status) {
                answer.show(action, placement) { next ->
                    canContinue(origin) && service.beginAgent(next, model, origin.windowId,
                        previous = conversation.followedBy(goal, action.text, status).copy(
                            returnPlace = returnPlace, reference = reference, answeredAside = answeredAside
                        ))
                }
            }
        }
        if (observed == null) {
            if (guard()) show(null)
        } else read({
            if (viewer == null) tree.agentSnapshot(origin, ::valid) else tree.documentSnapshot(origin, ::valid)
        }) { fresh ->
            if (!guard()) return@read
            if (fresh == null || !observed.source.canRefresh(fresh)) return@read fail(R.string.agent_focus)
            val current = observed.refreshed(fresh)
            if (viewer != null && !checkDocument(current, viewer)) return@read
            if (plannedWithImage && observed.source != fresh || !observed.sameRows(current) ||
                currentSearch?.verifiedOn(current) == false) {
                if (!plannedWithImage && asksDuration && observed.source.hiddenReadout(fresh) &&
                    elapsedRealtime() - checkingSince < 650) {
                    return@read afterChange(180) { reply(action, checkingSince) }
                }
                return@read retry("The screen changed. Use the current rows to answer.", R.string.agent_focus)
            }
            if (!isValidAnswer(action, current)) return@read fail(R.string.agent_focus)
            confirmFrame { show(current) }
        }
    }

    // A canvas or video can change without any accessibility event. Compare locally.
    private fun confirmFrame(proceed: (ScreenFrame?) -> Unit) = confirmFrame(FrameCheck.Screen, proceed)

    private fun confirmFrame(check: FrameCheck, proceed: (ScreenFrame?) -> Unit) {
        val frame = plannedFrame
        val pointed = binding?.takeIf { it.visual }
        if (frame == null && pointed == null) return proceed(null)
        val expected = frame?.source ?: screen?.source ?: return fail(R.string.agent_focus)
        val origin = source ?: return fail(R.string.agent_focus)
        val token = generation
        val changed = if (viewer == null) R.string.agent_focus else R.string.agent_viewer_changed
        later(service.captureInterval.remaining(origin.windowId, uptimeMillis())) {
            if (!guard()) return@later
            service.agentImage(expected, { token == generation && valid() }, denied = {
                if (active && token == generation) fail(R.string.agent_private)
            }) { fresh ->
                if (!active || token != generation || !guard()) return@agentImage
                if (fresh == null || pointed?.matches(fresh) == false) {
                    PipTiming.mark("visual_target_changed")
                    return@agentImage fail(changed)
                }
                read({
                    if (frame != null && fresh.image != frame.image) {
                        when {
                            check == FrameCheck.Window -> PipTiming.mark("visual_window_check")
                            check is FrameCheck.Button && frame.sameTargetPixels(fresh, check.target, check.sample) ->
                                PipTiming.mark(if (check.target.visualOnly) "visual_icon_unchanged" else "visual_button_unchanged")
                            else -> {
                                PipTiming.mark("visual_target_changed")
                                return@read null
                            }
                        }
                    }
                    if (viewer == null) tree.agentSnapshot(origin, ::valid) else tree.documentSnapshot(origin, ::valid)
                }) { checked ->
                    if (!guard()) return@read
                    if (!fresh.fresh() || !expected.stillMatches(checked)) return@read fail(changed)
                    if (check != FrameCheck.Screen && service.keyboardVisible()) return@read fail(changed)
                    if (check is FrameCheck.Button && strip.bounds.intersects(check.target.left, check.target.top,
                            check.target.right, check.target.bottom)) return@read fail(changed)
                    PipTiming.mark("visual_target_verified")
                    plannedFrame = null
                    motionSample = null
                    proceed(fresh)
                }
            }
        }
    }

    private fun finishWithEvidence(quote: String, keepCursor: Boolean = false, selectedIn: AgentScreen? = null) {
        val current = source ?: return fail(R.string.agent_focus)
        val observed = screen ?: return fail(R.string.agent_unverified)
        val reached = journal.progress.scrollEvidence(observed, quote)
        if (!journal.progressed && !reached && !observed.canFinishHere(goal, namedApps)) {
            return retry("The task has not started. Choose a step that advances the goal.", R.string.agent_unverified)
        }
        if (!journal.progress.canFinish(observed, quote, privateCheck = output != null)) {
            return retry("Part of the goal still needs evidence. Continue from the observed steps. Do not repeat them.",
                R.string.agent_unverified)
        }
        PipTiming.mark("verification_start")
        val check = output?.outputCheck(quote)
        if (output != null) {
            if (check == null) return fail(R.string.agent_unverified)
            // A failed private comparison ends the run without feedback to the model.
            read({ tree.agentMatches(current, check, ::valid) }) { matches ->
                if (!guard()) return@read
                if (!matches) return@read fail(R.string.agent_unverified)
                PipTiming.mark("action_verified")
                finish(text(R.string.agent_evidence, quote), PipMood.DONE)
            }
            return
        }
        read({ tree.agentSnapshot(current, ::valid)?.let(observed::refreshed) }) { fresh ->
            if (!guard()) return@read
            if (fresh?.source?.requiresPerson() == true) return@read fail(R.string.agent_challenge)
            if (selectedIn != null && fresh?.sameNamedSelection(selectedIn, goal, quote) != true) {
                return@read fail(R.string.agent_unverified)
            }
            val keypad = journal.progress.keypad
            val result = fresh?.let {
                when {
                    keypad != null -> keypad.result(it)
                    reached && journal.progress.scrollEvidence(it, quote) -> quote
                    else -> it.result(goal, quote)
                }
            }?.takeIf {
                observed.source.canRefresh(fresh.source) && (keypad != null || reached || observed.evidence(quote)) &&
                    currentSearch?.verifiedOn(fresh) != false && journal.progress.canFinish(fresh, quote)
            }
            if (result.isNullOrBlank()) {
                val issue = if (screen?.evidence(quote) != true) {
                    "The quote cannot confirm completion. Use a different label marked read or selected. Skip tap-only rows."
                } else "The result could not be verified. Check the new screen."
                retry(issue, R.string.agent_unverified)
            } else {
                PipTiming.mark("action_verified")
                finish(text(R.string.agent_evidence, result), PipMood.DONE, keepCursor, evidence = fresh)
            }
        }
    }

    private fun reviewMatches(before: ControlScreen, fresh: ControlScreen): Boolean {
        if (before.matchesReview(fresh, reviewingLaunch) ||
            before.counterTick(fresh, reviewingPause, elapsedRealtime() - plannedAt)) return true
        if (reviewingStart?.blink(before, fresh) != true) return false
        PipTiming.mark("review_readout_blink")
        return true
    }

    private fun changedReview(observed: ControlScreen, current: ControlScreen) {
        PipTiming.mark(when {
            observed.targets.map { it.node } != current.targets.map { it.node } -> "review_nodes_changed"
            observed.targets.map { it.label } != current.targets.map { it.label } -> "review_labels_changed"
            observed.targets != current.targets -> "review_controls_changed"
            else -> "review_window_changed"
        })
        fail(R.string.agent_focus)
    }

    private fun preview(
        action: AgentAction, label: String, decision: Decision, requireSameScreen: Boolean = false,
        checkAfterCursor: Boolean = false, checkedForReview: Boolean = false, perform: (ScreenFrame?) -> Unit
    ) {
        if (!guard()) return
        if (decision == Decision.MANUAL) {
            if (action is AgentAction.Open || action is AgentAction.DefaultApp) return fail(R.string.agent_outside_goal)
            val search = action is AgentAction.Type && (journal.progress.requestedSearch ||
                screen?.item(action.id)?.target?.isSearchControl() == true)
            return fail(if (search) R.string.agent_search_scope else R.string.agent_manual)
        }
        if (decision == Decision.MISSING) return retry("The requested control is unavailable. Choose a different action.")
        val launching = action is AgentAction.Launch
        if (launching || action is AgentAction.Draw || action == AgentAction.Apps || action is AgentAction.LocateApp) {
            strip.reveal()
        }
        val review = !quickSetting
        if (!review && (decision == Decision.REVIEW || !quick || limitedLabel != null)) {
            val message = when (action) {
                is AgentAction.Open, is AgentAction.DefaultApp, is AgentAction.LocateApp -> R.string.agent_name_destination
                AgentAction.Apps -> R.string.agent_apps_private
                is AgentAction.Type, is AgentAction.Search, is AgentAction.AppSearch, AgentAction.Submit ->
                    R.string.agent_search_private
                else -> R.string.agent_finish_in_app
            }
            return finish(text(message), PipMood.PAUSED)
        }
        reviewingLaunch = review && action is AgentAction.Open && goal.supplies(action.app)
        reviewingPause = if (!plannedWithImage && action is AgentAction.Tap) {
            screen?.source?.pauseButton(goal)?.takeIf { it == screen?.item(action.id)?.target }
        } else null
        val token = generation
        fun run() {
            if (checkAfterCursor) return perform(null)
            val window = plannedWithImage && mayTrackMotion && binding == null &&
                action.usesWindowOnly(goal) && screen?.source?.idleFields() == true && !service.keyboardVisible()
            confirmFrame(if (window) FrameCheck.Window else FrameCheck.Screen, perform)
        }
        fun proceed() {
            if (!active || token != generation || phase !in setOf(Phase.PREVIEW, Phase.REVIEW)) return
            if (!guard()) return
            val observed = checkedScreen
            if (review) PipTiming.mark("approval_consumed")
            advance()
            if (!launching && !journal.begin(screen, action, currentSearch)) {
                return retry("Already tried on this screen. Do something different.")
            }
            if (action !is AgentAction.Tap) output = null
            phase = Phase.ACTING
            strip.update(PipMood.WORKING, heading, label)
            val origin = source
            if ((review || launching) && observed != null && origin != null) {
                read({ tree.agentSnapshot(origin, ::valid) }) { current ->
                    if (!guard()) return@read
                    when {
                        current == null -> fail(R.string.agent_private)
                        current.requiresPerson() -> fail(R.string.agent_challenge)
                        current.editorSizes != observed.editorSizes -> fail(R.string.agent_focus)
                        (review || requireSameScreen) && !reviewMatches(observed, current) -> {
                            changedReview(observed, current)
                        }
                        else -> run()
                    }
                }
            } else if (launching) {
                read(tree::sessionSource) { current ->
                    if (guard() && current == origin) run() else fail(R.string.agent_focus)
                }
            } else run()
        }
        fun show() {
            PipTiming.mark("preview")
            if (!review) {
                phase = Phase.PREVIEW
                strip.update(PipMood.WORKING, heading, label, pauseButton, clicked = ::pause)
                return strip.afterPreview(::proceed)
            }
            feed?.follow(null)
            phase = Phase.REVIEW
            val reviewTitle = if (call == null) text(R.string.agent_review)
                else text(R.string.agent_live_active, text(R.string.agent_review))
            strip.update(PipMood.PAUSED, reviewTitle, label, R.string.screen_allow, approve = true,
                truncated = { fail(R.string.agent_too_long) }) {
                proceed()
            }
            // Keep the deadline during the final read and cursor flight.
            val expires = elapsedRealtime() + APPROVAL_MS
            reviewUntil = expires
            main.postDelayed({
                if (active && reviewUntil == expires) fail(R.string.preview_expired)
            }, APPROVAL_MS)
        }
        // A list can replace a row or close a menu while the model is thinking.
        val page = screen ?: return show()
        val recheck = review || action is AgentAction.Point || action is AgentAction.Navigate || action is AgentAction.Type
        if (launching || checkedForReview || !recheck) return show()
        val origin = source ?: return fail(R.string.agent_focus)
        read({ tree.agentSnapshot(origin, ::valid) }) { fresh ->
            if (!guard()) return@read
            when {
                fresh == null -> fail(R.string.agent_private)
                fresh.requiresPerson() -> fail(R.string.agent_challenge)
                page.source.stillMatches(fresh) -> show()
                !page.source.canRefresh(fresh) -> fail(R.string.agent_focus)
                !review && action is AgentAction.Point && !plannedWithImage &&
                    page.item(action.id)?.let { page.beforePoint(fresh, it) } != null -> show()
                else -> refreshPlan()
            }
        }
    }

    private fun refreshPlan() {
        retry("The screen changed. No action was taken. Use the updated IDs for the next action.", R.string.agent_focus)
    }

    private fun startTimer(action: AgentAction.Timer) {
        val origin = source ?: return fail(R.string.agent_focus)
        val duration = durationLabel(action.request.seconds)
        read({ service.timerIntent(action.request) }) { intent ->
            if (!guard()) return@read
            if (intent == null) return@read fail(R.string.agent_timer_missing)
            PipTiming.mark("local_action")
            preview(action, text(R.string.agent_timer, duration), Decision.DIRECT) { frame ->
                read({
                    service.timerIntent(action.request)?.takeIf { intent.filterEquals(it) && tree.sessionSource() == origin }
                }) dispatch@{ checked ->
                    if (!guard() || checked == null || frame?.fresh() == false) return@dispatch fail(R.string.agent_focus)
                    phase = Phase.CHECKING
                    try {
                        PipTiming.mark("timer_dispatch")
                        service.startActivity(checked)
                    } catch (_: RuntimeException) {
                        return@dispatch fail(R.string.agent_unverified)
                    }
                    finish(text(R.string.agent_timer_sent, duration), PipMood.PAUSED)
                }
            }
        }
    }

    private fun volume(action: AgentAction.Volume) {
        if (goal.requestedVolume() != action.step || journal.progressed) return fail(R.string.agent_outside_goal)
        val origin = source ?: return fail(R.string.agent_focus)
        val level = runCatching { MediaLevel.current(service) }.getOrNull() ?: return fail(R.string.agent_volume_unavailable)
        val next = level.next(action.step) ?: return fail(R.string.agent_volume_limit)
        val summary = text(R.string.agent_volume, level.index, next, level.max)
        preview(action, summary, Decision.DIRECT) { frame ->
            read(tree::sessionSource) { current ->
                if (!guard() || origin != current || frame?.fresh() == false) return@read fail(R.string.agent_focus)
                phase = Phase.CHECKING
                val sent = runCatching { level.adjust(service, action.step) }.getOrElse {
                    return@read fail(R.string.agent_unverified)
                }
                if (!sent) return@read fail(R.string.agent_volume_changed)
                reviewUntil = Long.MAX_VALUE
                val started = elapsedRealtime()
                PipTiming.mark("verification_start")
                val expected = level.copy(index = next)
                fun verifyLevel(seen: Boolean) {
                    if (!guard()) return
                    val checked = runCatching { MediaLevel.current(service) }.getOrNull()
                    when {
                        checked == expected && seen -> {
                            PipTiming.mark("action_verified")
                            finish(summary, PipMood.DONE)
                        }
                        elapsedRealtime() - started >= 600 ||
                            checked != null && checked != level && checked != expected -> fail(R.string.agent_unverified)
                        else -> later(60) { verifyLevel(checked == expected) }
                    }
                }
                verifyLevel(false)
            }
        }
    }

    private fun shareApps() {
        if (availableApps.isNotEmpty()) return retry("Use the availableApps already supplied.")
        val labels = apps.map { it.label }.filter { apps.uniqueApp(it) != null }.take(200)
        if (labels.isEmpty()) return retry("No launchable apps were found.")
        val label = service.resources.getQuantityString(R.plurals.agent_apps, labels.size, labels.size, model.config.model)
        preview(AgentAction.Apps, label, Decision.REVIEW) { frame ->
            read({ tree.sessionSource() == source && service.agentDirectory().entries() == apps }) { unchanged ->
                if (!guard() || !unchanged || frame?.fresh() == false) return@read fail(R.string.agent_focus)
                reviewUntil = Long.MAX_VALUE
                availableApps = labels
                if (observing) observe() else plan(null)
            }
        }
    }

    private fun launch(proposal: AgentAction.Launch) {
        proposedTab = (proposal as? AgentAction.Open)?.takeIf { journal.turns == 1 && it.target != null }
        val named = if (proposal is AgentAction.Open) proposal.copy(app = apps.launchLabel(proposal.app, goal)) else proposal
        val action = journal.progress.checkedLaunch(named, conversation)
        if (action is AgentAction.Open && action.target != null && !goal.supplies(action.target)) {
            return retry("That target was not named. Open the app alone and use its current screen.")
        }
        val continuing = launched != null || currentSearch != null || navigatedInApp
        val browser = action is AgentAction.Search && action.browser
        if (action is AgentAction.Open && launched?.label.equals(action.app, true) &&
            screen?.source?.packageName == launched?.packageName) {
            return retry("This app is already open. Use its current rows.")
        }
        val searchDecision = when (action) {
            is AgentAction.Search -> action.request.agentDecision(goal, continuing, conversation?.goal, journal.progress)
            is AgentAction.AppSearch -> journal.progress.searchDestination(action.app, action.query, apps.map { it.label })
            else -> null
        }
        if (action is AgentAction.AppSearch && searchDecision != Decision.DIRECT) return fail(R.string.agent_search_scope)
        if (action is AgentAction.Search) {
            if (browser && action.request != currentSearch?.web || searchDecision == Decision.MANUAL)
                return fail(R.string.agent_search_scope)
        }
        val query = when (action) {
            is AgentAction.Search -> action.request.query
            is AgentAction.AppSearch -> action.query
            else -> null
        }
        if (query != null && goal.supplies(query) && !journal.progress.acceptsQuery(query)) {
            return retry("Use the topic of the current search. Ask if it is missing or ambiguous.", R.string.agent_unverified)
        }
        val origin = source ?: return fail(R.string.agent_focus)
        // Only infer a destination directly from an isolated user request.
        val firstRequest = !observing && !live && call == null && previous == null && journal.turns == 1
        val quickHandoff = firstRequest && (sharing || action is AgentAction.Settings)
        read({ service.agentLaunch(goal, action, apps, searchDecision, quickHandoff, journal.progress) }) { launch ->
            if (!guard()) return@read
            if (browser && launch == null) return@read fail(R.string.agent_browser_missing)
            if (launch == null) {
                val issue = when (action) {
                    is AgentAction.AppSearch -> "Native search unavailable. Open the app and use its controls."
                    is AgentAction.DefaultApp -> "Android has no unique default for that purpose. Use a named app or ask for available apps."
                    is AgentAction.Settings -> "This Android page is unavailable on this phone."
                    is AgentAction.Search -> "No verified app could open that public search."
                    is AgentAction.Open -> {
                        val hint = when {
                            observing -> " If the user meant an item on this screen, use its visible row."
                            sharing && !tree.isSettings(origin) -> " Inspect only if the user meant content in the current app."
                            else -> ""
                        }
                        "No unique app matched. For an explicit app request, ask the user to clarify its name.$hint"
                    }
                }
                return@read retry(issue, R.string.agent_missing)
            }
            if (sharing && !observing && !tree.isSettings(origin)) service.watchContent(true)
            if (!launch.systemPage && !action.launchOnly && sharing && !tree.isSettings(origin) && screen == null &&
                (!quick || launch.decision == Decision.REVIEW || changedDestination)) {
                return@read read({ tree.agentObservation(origin, ::valid)?.screen }) checked@{ before ->
                    if (!guard()) return@checked
                    if (before == null) return@checked fail(R.string.agent_private)
                    if (before.requiresPerson()) return@checked fail(R.string.agent_challenge)
                    launchReview = before
                    previewLaunch(action, launch, browser)
                }
            }
            previewLaunch(action, launch, browser)
        }
    }

    private fun previewLaunch(action: AgentAction.Launch, launch: AgentLaunch, browser: Boolean) {
        val origin = source ?: return fail(R.string.agent_focus)
        val label = when (action) {
            is AgentAction.Search -> text(if (browser) R.string.agent_browser_retry else R.string.agent_search,
                launch.label, action.request.query)
            is AgentAction.AppSearch -> if (launch.nativeSearch) text(R.string.agent_search, launch.label, action.query)
                else text(R.string.agent_open, launch.label)
            else -> text(R.string.agent_open, launch.label)
        }
        val switching = (launched != null || currentSearch != null) && source?.packageName != launch.packageName
        val alternative = switching && when (action) {
            is AgentAction.Open -> !journal.progress.requestsVisit(action.app)
            is AgentAction.DefaultApp -> !journal.progress.requestsVisit(launch.label) &&
                !journal.progress.requestsVisit(action.handler.tool)
            is AgentAction.Settings -> true
            is AgentAction.Search, is AgentAction.AppSearch -> false // Already checked against the current search.
        }
        val decision = when {
            launch.decision == Decision.MANUAL || launch.decision == Decision.MISSING -> launch.decision
            changedDestination || browser || alternative -> Decision.REVIEW
            restoring != null && restoring?.app == launch.app && goal.requestsReturn() -> Decision.DIRECT
            else -> launch.decision
        }
        preview(action, label, decision, requireSameScreen = browser) { frame ->
            read({ launch.checkedIntent(service) }) dispatch@{ intent ->
                if (!guard()) return@dispatch
                if (intent == null) {
                    // A default or installed app changed. Discard its approval before replanning.
                    apps = emptyList()
                    namedApps = emptyList()
                    availableApps = emptyList()
                    changedDestination = true
                    return@dispatch retry("The destination changed before launch. Select it again.", R.string.agent_missing)
                }
                if (frame?.fresh() == false) return@dispatch fail(R.string.agent_focus)
                if (!journal.begin(screen, action)) return@dispatch retry("This app was already opened. Try another action.")
                changedDestination = false
                phase = Phase.CHECKING
                feed?.follow(null)
                try {
                    PipTiming.mark("launch_dispatch")
                    service.startActivity(intent)
                    reviewUntil = Long.MAX_VALUE
                } catch (_: RuntimeException) {
                    return@dispatch fail(R.string.agent_missing)
                }
                if (launch.systemPage) {
                    source = null
                    return@dispatch finish(text(R.string.agent_system_handoff, launch.label), PipMood.PAUSED)
                }
                if (sharing && origin == initialSource && origin.packageName != launch.packageName) {
                    val from = apps.singleOrNull { it.packageName == origin.packageName }
                    returnPlace = from?.takeIf { it.label.safeActionLabel() }?.let { ReturnPlace(origin, it) }
                }
                val pending = PendingLaunch(launch, action, elapsedRealtime())
                awaitingLaunch = true
                if (sharing && action is AgentAction.Search) {
                    strip.update(PipMood.THINKING, heading, text(R.string.agent_wait))
                }
                afterChange(100) { awaitLaunch(pending) }
            }
        }
    }

    // A splash screen can be replaced by another window of the same app.
    private fun awaitLaunch(pending: PendingLaunch, candidate: SelectionSource? = null, previous: ControlScreen? = null) {
        if (!valid() || !strip.visible) return fail(R.string.agent_focus)
        if (elapsedRealtime() - pending.since >= LAUNCH_MS) return fail(R.string.agent_unverified)
        read(tree::launchWindow) { window ->
            if (!valid() || !strip.visible) return@read fail(R.string.agent_focus)
            when (pending.interruption(window)) {
                PendingLaunch.Interruption.HANDOFF -> return@read finish(text(R.string.agent_protected_handoff), PipMood.PAUSED)
                PendingLaunch.Interruption.HINT -> {
                    PipTiming.mark("launch_prompt_hint")
                    strip.update(PipMood.THINKING, heading, text(R.string.agent_check_prompt))
                }
                null -> Unit
            }
            val current = window.destination
            val stable = pending.stableFor(window)
            if (current == null || current == source && pending.firstWindowAt == null &&
                current.packageName != pending.launch.packageName) {
                return@read afterChange(100) { awaitLaunch(pending) }
            }
            if (current.packageName != pending.launch.packageName) return@read fail(R.string.agent_handoff)
            if (pending.firstWindowAt == null) pending.firstWindowAt = elapsedRealtime()
            val handoff = !sharing || pending.action.launchOnly
            if (!handoff && current != candidate) return@read afterChange(65) { awaitLaunch(pending, current) }
            if (handoff) {
                // Recheck focus, package and bounds across the transition without reading app contents.
                val remaining = service.resources.getInteger(android.R.integer.config_shortAnimTime) - stable
                if (current != candidate || remaining > 0) {
                    return@read afterChange(remaining.coerceAtLeast(16)) { awaitLaunch(pending, current) }
                }
                PipTiming.mark("launch_arrival")
                source = current
                if (restoring != null && restoring?.source != current) {
                    return@read finish(text(R.string.agent_return_unverified, pending.launch.label), PipMood.PAUSED)
                }
                if (!pending.launch.systemPage && (pending.action is AgentAction.Open || pending.action is AgentAction.DefaultApp))
                    journal.progress.objective.verified(EvidenceKind.APP, pending.launch.label)
                if (sharing) finish(text(R.string.agent_evidence, pending.launch.label), PipMood.DONE)
                else finish(text(R.string.agent_opened, pending.launch.label), PipMood.PAUSED,
                    handoff = if (pending.action.launchOnly) ExchangeStatus.COMPLETE else ExchangeStatus.UNVERIFIED)
                return@read
            }
            checkArrival(pending, current, previous)
        }
    }

    private fun checkArrival(pending: PendingLaunch, current: SelectionSource, previous: ControlScreen?) {
        val launch = pending.launch
        read({
            val name = launch.app?.label ?: service.appLabel(current.packageName)
            tree.agentObservation(current, ::valid)?.screen?.forTask(name)
        }) { fresh ->
            if (!valid() || !strip.visible) return@read fail(R.string.agent_focus)
            if (tree.activeWindowId() != current.windowId) return@read awaitLaunch(pending)
            val elapsed = elapsedRealtime() - (pending.firstWindowAt ?: pending.since)
            if (fresh == null) {
                if (elapsed >= pending.rootTimeout) return@read fail(R.string.agent_private)
                return@read afterChange(160, current.windowId) { awaitLaunch(pending, current) }
            }
            if (fresh.source.requiresPerson()) return@read fail(R.string.agent_challenge)
            // Android can report the whole window at its mid-animation offset.
            if (elapsed < 750) {
                val display = manager.maximumWindowMetrics.bounds
                val outside = fresh.items.any { row ->
                    val target = row.target
                    target.actionable && !display.contains(target.left, target.top, target.right, target.bottom)
                }
                if (outside) return@read later(65) { awaitLaunch(pending, current) }
            }
            val next = pending.nextSample(goal, quick, fresh, previous, elapsed)
            if (next != null) {
                fun resample() = awaitLaunch(pending, current, fresh.source)
                return@read if (next.onChange) afterChange(next.delay, current.windowId, work = ::resample)
                    else later(next.delay, ::resample)
            }
            acceptLaunch(pending, current, fresh)
        }
    }

    private fun acceptLaunch(pending: PendingLaunch, current: SelectionSource, fresh: AgentScreen) {
        awaitingLaunch = false
        val launch = pending.launch
        val action = pending.action
        PipTiming.mark("launch_arrival")
        source = current
        launched = launch.app
        navigatedInApp = false
        currentSearch = pending.search ?: currentSearch?.takeUnless { it.verifiedOn(screen) }
        observing = true
        service.watchContent(true)
        val arrival = if (action is AgentAction.Open) launch.app?.let { ReturnPlace(current, it) } else null
        journal.observed(pending.summary, "opened ${launch.label}", arrival)
        journal.progress.arrived(action, launch.label, fresh)
        journal.progress.results(currentSearch, fresh)
        screen = fresh
        phase = Phase.OBSERVING
        if (voiceSource != null && !tree.isSettings(current)) {
            service.monitorVoice(this, current, goal, strip, verifiedArrival = true)
        }
        if (quick && (pending.search?.input == PendingSearch.Input.MISSING ||
                action is AgentAction.Open && action.target != null)) {
            launchMotionUntil = (pending.firstWindowAt ?: pending.since) + service.windowMotionMs()
        }
        if (action is AgentAction.Open && action.target != null && quick) {
            val step = fresh.namedTarget(goal, action.target, action.pointOnly)
            if (step != null) {
                if (!journal.nextTurn()) return fail(R.string.agent_limit)
                feed?.follow(current.windowId)
                if (step is AgentAction.Tap && fresh.item(step.id)?.target?.selected == true) {
                    if (!journal.progress.canFinish(fresh, action.target)) return ready(current, fresh)
                    return finishWithEvidence(action.target, selectedIn = fresh)
                }
                return target(step, fresh, fromLaunch = true)
            }
        }
        ready(current, fresh)
    }

    private fun finishSearch(observed: AgentScreen): Boolean {
        val search = currentSearch ?: return false
        journal.progress.results(search, observed)
        if (!search.receiptOnly && (!search.resultsOnly || !journal.progress.allObserved) ||
            observed.emptyResults() || !search.verifiedOn(observed)) return false
        val window = source ?: return false
        phase = Phase.CHECKING
        read({ tree.agentSnapshot(window, ::valid) }) { fresh ->
            if (!guard()) return@read
            if (fresh == null || !observed.source.canRefresh(fresh)) return@read fail(R.string.agent_focus)
            val current = fresh.forTask(observed.app)
            if (search.verifiedOn(current) && !current.emptyResults()) {
                PipTiming.mark("action_verified")
                if (search.receiptOnly) return@read finish(text(R.string.agent_results, search.query), PipMood.PAUSED)
                publicSearch = journal.progress.verifiedPublicSearch(search, current)
                finish(text(R.string.agent_results, search.query), PipMood.DONE, evidence = current)
            } else if (search.receiptOnly) fail(R.string.agent_unverified)
            else retry("The search changed. Verify the current results.", R.string.agent_unverified)
        }
        return true
    }

    private fun locateApp(action: AgentAction.LocateApp) {
        val app = apps.uniqueApp(action.app) ?: return retry("No unique launchable app matched.", R.string.agent_missing)
        val origin = source ?: return fail(R.string.agent_focus)
        val decision = if (call != null || journal.progress.reading || !goal.supplies(app.label))
            Decision.REVIEW else Decision.DIRECT
        service.watchContent(true)
        preview(action, text(R.string.agent_locate, app.label), decision) { frame ->
            read({
                service.homePackage()?.takeIf {
                    controlApp(it, service.packageName) && service.agentDirectory().entries().uniqueApp(app.label) == app &&
                        tree.sessionSource() == origin
                }
            }) { launcher ->
                if (!guard()) return@read
                if (launcher == null || frame?.fresh() == false) return@read fail(R.string.agent_focus)
                feed?.follow(null)
                screen = null
                observing = false
                phase = Phase.CHECKING
                val finder = IconFinder(app, launcher)
                PipTiming.mark("gesture_dispatch")
                if (!service.performGlobalAction(SystemNavigation.HOME.action)) return@read fail(R.string.agent_unverified)
                reviewUntil = Long.MAX_VALUE
                later(90) { finder.scan() }
            }
        }
    }

    // This action ends on the phone. No drawer rows or screenshots enter a new model turn.
    private inner class IconFinder(val app: LaunchableApp, val launcher: String) {
        private val until = elapsedRealtime() + LAUNCH_MS
        private val pages = mutableSetOf<List<String>>()
        private val labels = apps.mapTo(mutableSetOf()) { it.label }
        private var home: ControlScreen? = null
        private var arrived = false

        private fun missing() = finish(text(R.string.agent_icon_missing, app.label), PipMood.PAUSED)

        fun scan(previous: ControlScreen? = null) {
            if (!valid() || !strip.visible) return fail(R.string.agent_focus)
            if (elapsedRealtime() >= until) return missing()
            read({
                val window = tree.sessionSource()
                val view = if (window?.packageName == launcher) tree.agentSnapshot(window, ::valid) else null
                window to view
            }) { (window, view) ->
                if (!valid() || !strip.visible) return@read fail(R.string.agent_focus)
                if (window == null || window.packageName != launcher) {
                    if (arrived || window != null && window != source) return@read fail(R.string.agent_focus)
                    return@read afterChange(110) { scan() }
                }
                if (arrived && window != source) return@read fail(R.string.agent_focus)
                source = window
                arrived = true
                phase = Phase.ACTING
                if (!guard()) return@read
                if (view == null || view != previous) return@read later(90) { scan(view) }
                if (view.requiresPerson() || view.editorSizes.any { it > 0 }) return@read fail(R.string.agent_challenge)
                if (home == null) {
                    // From another app some launchers show a system taskbar instead of the drawer.
                    home = view
                    arrived = false
                    phase = Phase.CHECKING
                    PipTiming.mark("gesture_dispatch")
                    if (!service.performGlobalAction(SystemNavigation.ALL_APPS.action)) return@read missing()
                    return@read later(service.resources.getInteger(android.R.integer.config_mediumAnimTime).toLong()) { scan() }
                }
                if (view == home) return@read missing()
                val icon = view.launcherIcon(app.label, labels)
                if (icon != null && service.area.contains(icon.left, icon.top, icon.right, icon.bottom)) {
                    return@read point(window, icon)
                }
                if (icon == null && view.targets.any { it.clickable && it.label.equals(app.label, true) }) return@read missing()
                val list = view.launcherList(labels) ?: return@read missing()
                val page = view.targets.filter { it.clickable }.map { it.label }
                if (pages.size >= 12 || !pages.add(page)) return@read missing()
                val down = ControlStep.Scroll(ScrollDirection.DOWN)
                read({ tree.agentPerform(window, list, down, view, running = ::valid) }) page@{ result ->
                    if (!guard()) return@page
                    if (result !is AgentDispatch.Sent) return@page missing()
                    later(180) { scan() }
                }
            }
        }

        private fun point(window: SelectionSource, icon: ControlTarget) {
            if (service.keyboardVisible()) return missing()
            strip.reveal(icon)
            service.pointAtIcon(icon) {
                if (!guard()) return@pointAtIcon
                read({
                    service.homePackage() == launcher && service.agentDirectory().entries().uniqueApp(app.label) == app &&
                        tree.agentSnapshot(window, ::valid)?.launcherIcon(app.label, labels) == icon
                }) { confirmed ->
                    if (!guard()) return@read
                    if (!confirmed || service.keyboardVisible()) return@read fail(R.string.agent_focus)
                    finish(text(R.string.agent_point, app.label), PipMood.DONE, keepCursor = true)
                }
            }
        }
    }

    private fun navigate(action: AgentAction.Navigate) {
        if (!sharing) return fail(R.string.agent_needs_screen)
        val origin = source ?: return fail(R.string.agent_focus)
        if (action.key == SystemNavigation.BACK && screen == null && !tree.isSettings(origin)) {
            // Check for unsaved text locally before previewing Back.
            return read({ tree.agentSnapshot(origin, ::valid) }) { before ->
                if (guard()) navigateFrom(action, origin, before)
            }
        }
        navigateFrom(action, origin, screen?.source)
    }

    private fun navigateFrom(action: AgentAction.Navigate, origin: SelectionSource, before: ControlScreen?) {
        // Returning to a known app goes through the checked launch in startFrom.
        if (goal.requestsReturn()) return fail(R.string.agent_unverified)
        val key = action.key
        val back = key == SystemNavigation.BACK
        val destination = if (back) journal.progress.backDestination else null
        val hide = key == SystemNavigation.HIDE_KEYBOARD
        val panel = !back && !hide && key != SystemNavigation.HOME
        val requested = journal.progress.requestsNavigation(key)
        if (!requested && (panel || !action.follow)) return fail(R.string.agent_outside_goal)
        val reveal = hide && !requested && action.follow
        if (reveal && (!observing || before == null)) return fail(R.string.agent_focus)
        val ime = (back || hide) && service.keyboardVisible(onFailure = false)
        if (hide && !ime) return retry("The keyboard is not visible. Do not navigate away.", R.string.agent_unverified)
        val review = when {
            // Only hide a visible keyboard. Recheck the editor and IME before dispatch.
            reveal -> false
            !requested || back && journal.progress.orderChoices(screen) == OrderChoices.UNRECOGNIZED -> true
            panel && (call != null || live) -> true
            back && before == null -> true
            back && !ime && before?.editorSizes?.any { it > 0 } == true -> true
            else -> false
        }
        val label = text(key.label)
        preview(action, label, if (review) Decision.REVIEW else Decision.DIRECT) { frame ->
            read({
                val expectedPackage = when {
                    key == SystemNavigation.HOME -> service.homePackage()
                    destination != null -> service.agentDirectory().entries().uniqueApp(destination)?.packageName
                    else -> null
                }
                val baseline = if (before != null) tree.agentSnapshot(origin, ::valid) else null
                val same = tree.sessionSource() == origin && (before == null || before.stillMatches(baseline))
                Triple(expectedPackage, baseline, same)
            }) { (expectedPackage, baseline, same) ->
                if (!guard() || !same || frame?.fresh() == false) return@read fail(R.string.agent_focus)
                if ((back || hide) && ime != service.keyboardVisible(onFailure = !ime)) return@read fail(R.string.agent_focus)
                phase = Phase.CHECKING
                dismissingKeyboard = hide
                feed?.follow(null)
                PipTiming.mark("gesture_dispatch")
                if (!service.performGlobalAction(key.action)) return@read fail(R.string.agent_unverified)
                reviewUntil = Long.MAX_VALUE
                if (panel) {
                    return@read finish(text(R.string.agent_panel_handoff), PipMood.PAUSED)
                }
                // An app may block its accessibility read while finishing.
                val timeout = Runnable { fail(R.string.agent_unverified) }
                main.postDelayed(timeout, SETTLE_MS)
                fun check(candidate: SelectionSource? = null): Unit = read(tree::sessionSource) settled@{ now ->
                    if (!valid() || !strip.visible) return@settled fail(R.string.agent_focus)
                    val home = key == SystemNavigation.HOME
                    val keyboardOnly = now == origin && ime && !service.keyboardVisible()
                    val changed = now != origin || keyboardOnly
                    if (hide && now != null && now != origin) return@settled fail(R.string.agent_focus)
                    if (now == null || candidate != now || home && now.packageName != expectedPackage)
                        return@settled later(80) { check(now) }
                    if (tree.activeWindowId() != now.windowId) return@settled later(80) { check() }
                    fun arrived() {
                        main.removeCallbacks(timeout)
                        dismissingKeyboard = false
                        source = now
                        val reached = destination?.takeIf { now.packageName == expectedPackage }
                        val matched = journal.progress.navigated(key, keyboardOnly, reached)
                        if ((keyboardOnly || destination != null) && !matched) return fail(R.string.agent_unverified)
                        if (matched && !action.follow && journal.progress.allObserved) {
                            val status = when {
                                home -> R.string.agent_at_home
                                keyboardOnly -> R.string.agent_keyboard_hidden
                                else -> R.string.agent_went_back
                            }
                            return finish(text(status), PipMood.DONE)
                        }
                        if (currentSearch?.verifiedOn(screen) == true) currentSearch = null
                        launched = null
                        navigatedInApp = false
                        screen = null
                        journal.observed(label, "navigation verified")
                        // Back can reveal an unrelated app. Continue from the goal before sharing new rows.
                        observing = !tree.isSettings(now) && (home || now.packageName == origin.packageName)
                        service.watchContent(observing)
                        observe()
                    }
                    if (keyboardOnly && reveal) {
                        // Dismissing the IME reveals the next screen. The user's goal is still pending.
                        return@settled read({ tree.agentSnapshot(origin, ::valid) }) hidden@{ fresh ->
                            if (!guard() || service.keyboardVisible() || baseline == null || fresh == null ||
                                !baseline.sameEditors(fresh)) return@hidden fail(R.string.agent_focus)
                            main.removeCallbacks(timeout)
                            dismissingKeyboard = false
                            journal.observed(label, "keyboard hidden, check the revealed controls")
                            phase = Phase.OBSERVING
                            feed?.follow(origin.windowId)
                            ready(origin, fresh.forTask(screen?.app ?: return@hidden fail(R.string.agent_focus)))
                        }
                    }
                    if (home || changed) return@settled arrived()
                    if (hide) return@settled later(80) { check(now) }
                    // Back can replace an app fragment without replacing its Android window.
                    read({ tree.agentSnapshot(now, ::valid) }) verified@{ after ->
                        if (!valid() || !strip.visible) return@verified fail(R.string.agent_focus)
                        // Back can also finish the activity while its old fragment is being read.
                        if (tree.activeWindowId() != now.windowId) return@verified check()
                        if (baseline != null && after != null && !after.requiresPerson() &&
                            baseline.forTask("").fingerprint() != after.forTask("").fingerprint()) {
                            return@verified arrived()
                        }
                        later(95) { check(now) }
                    }
                }
                afterChange(90) { check() }
            }
        }
    }

    private fun gesture(action: AgentAction, current: AgentScreen) {
        if (!journal.progress.acceptsGesture(current, action)) {
            return retry("The proposed gesture does not match the requested direction or named controls.")
        }
        val origin = source ?: return fail(R.string.agent_focus)
        val observed = current.source
        val area = (action as? AgentAction.Swipe)?.id?.let {
            current.item(it) ?: return retry("The requested area is not visible. Use the current IDs.")
        }
        val from = (action as? AgentAction.Drag)?.let { current.item(it.from)?.target }
        val to = (action as? AgentAction.Drag)?.let { current.item(it.to)?.target }
        val label = when {
            action is AgentAction.Swipe && observed.canAgentSwipe(area?.target) && !service.keyboardVisible() ->
                text(when (action.direction) {
                    ScrollDirection.UP -> R.string.agent_swipe_up
                    ScrollDirection.DOWN -> R.string.agent_swipe_down
                    ScrollDirection.LEFT -> R.string.agent_swipe_left
                    ScrollDirection.RIGHT -> R.string.agent_swipe_right
                }).let { if (area == null) it else text(R.string.agent_swipe_area, it, area.label) }
            from != null && to != null && observed.canAgentDrag(from, to) -> text(R.string.step_drag, from.label, to.label)
            else -> return retry("Gesture unavailable. Check for a keyboard, draggable source and visible destination.")
        }
        strip.reveal(area?.target ?: from, to)
        preview(action, label, Decision.REVIEW, checkAfterCursor = true) {
            val token = generation
            phase = Phase.CHECKING
            pendingClick = true
            fun running() = generation == token && valid()
            fun complete(sent: Boolean) {
                if (!active || generation != token) return
                pendingClick = false
                if (sent) outcome(current, label, action, tapped = true) else fail(R.string.agent_focus)
            }
            if (action is AgentAction.Swipe) {
                service.agentSwipe(origin, observed, action.direction, { strip.bounds }, ::running, ::complete,
                    target = area?.target, confirm = ::confirmFrame)
            } else {
                service.agentDrag(origin, observed, checkNotNull(from), checkNotNull(to), { strip.bounds }, ::running,
                    ::complete, ::confirmFrame)
            }
        }
    }

    private fun target(
        action: AgentAction, current: AgentScreen, fromLaunch: Boolean = false, checkedForReview: Boolean = false
    ) {
        val bound = current.bindTarget(action, goal, startingApp, namedApps, journal.progress, binding != null)
            ?: return retry("That ID is not available on the current screen. Read the current row IDs.")
        val item = bound.item
        val decision = bound.decision
        if (item.target.visualOnly && (!vision || !plannedWithImage || viewer != null || binding != null)) {
            return fail(R.string.agent_focus)
        }
        if (action is AgentAction.Scroll && !journal.progress.acceptsGesture(current, action)) {
            return retry("Recheck the requested list and scroll direction. Use its exact row ID.")
        }
        if (action is AgentAction.Tap || action is AgentAction.Hold) {
            if (journal.progress.requiresTiming(item.target)) return clarify(text(R.string.agent_timing_unverified))
            val visualReview = decision == Decision.REVIEW && plannedWithImage && plannedFrame != null && vision
            if (!journal.progress.acceptsButton(current, item.target, action is AgentAction.Hold, visualReview)) {
                return retry("Recheck the full control name and requested operation. A partial or ambiguous match is insufficient.",
                    R.string.agent_unverified)
            }
        }
        if (action is AgentAction.Tap) {
            if (journal.progress.ambiguousPlayback(current, item.target)) {
                return clarify(text(R.string.agent_multiple_matches))
            }
            val option = journal.progress.requestedOption
            if (option != null && item.target.checked != null) {
                if (decision != Decision.REVIEW || option.target(current) != item.target) return fail(R.string.agent_manual)
                if (journal.progress.proposedOption && item.target.checked == option.enabled)
                    return fail(R.string.agent_unverified)
                if (item.target.checked == option.enabled) return verifyOption(option, current, item.target, changed = false)
            }
            if (journal.reversesLayout(current, item.target)) {
                return retry("Changing the layout back would show the same controls. Find the requested item or ask.",
                    R.string.agent_unverified)
            }
            if (!journal.progress.canTap(current, item.target)) {
                if (journal.progress.repeatedOrderRejection(current, item.target)) {
                    return clarify(text(R.string.agent_order_unverified))
                }
                return retry("Check pending requirements and result order. Use a visible sort control if needed. " +
                    "If the order cannot be established, report blocked.", R.string.agent_unverified)
            }
        }
        if (action is AgentAction.Type && decision != Decision.MANUAL &&
            item.target.isSearchControl() && !journal.progress.acceptsQuery(action.text)) {
            return retry("The proposed text does not match the current search. Check the requested topic.",
                R.string.agent_unverified)
        }
        if (action is AgentAction.Point && (!journal.progress.canPointAt(current, item.target) ||
                currentSearch?.verifiedOn(current) == false)) {
            return retry("Pointing cannot complete the requested operation. Use the current controls.",
                R.string.agent_unverified)
        }
        // Bind a settled layout before showing a review. Approval still requires an exact match.
        if (!checkedForReview && binding == null && !plannedWithImage && action is AgentAction.Tap && decision == Decision.REVIEW) {
            val origin = source ?: return fail(R.string.agent_focus)
            return read({ tree.agentObservation(origin, ::valid)?.screen }) { fresh ->
                if (!guard()) return@read
                val pause = current.source.pauseButton(goal)?.takeIf { it == item.target }
                val checked = when {
                    current.source.stillMatches(fresh) -> current
                    reviewingStart?.blink(current.source, fresh) == true -> current
                    current.source.counterTick(fresh, pause, elapsedRealtime() - plannedAt) -> fresh?.forTask(current.app)
                    else -> current.afterLayout(fresh, item)
                }
                if (checked == null) {
                    PipTiming.mark("review_observation_changed")
                    if (fresh != null && current.source.canRefresh(fresh)) return@read refreshPlan()
                    return@read fail(R.string.agent_focus)
                }
                if (checked !== current) {
                    PipTiming.mark("review_layout_settled")
                    plannedAt = elapsedRealtime()
                }
                screen = checked
                target(action, checked, fromLaunch, checkedForReview = true)
            }
        }
        previewTarget(action, current, bound, fromLaunch, checkedForReview)
    }

    private fun previewTarget(
        action: AgentAction, current: AgentScreen, bound: AgentTarget, fromLaunch: Boolean, checkedForReview: Boolean
    ) {
        val label = bound.preview(service, action, journal.progress.requestedOption)
        if (action !is AgentAction.Scroll && bound.decision != Decision.MANUAL) strip.reveal(bound.item.target)
        val frame = plannedFrame
        // Keep the stricter layout check during the flight, even without a review button.
        val target = bound.item.target
        val counter = reviewingStart != null && current.hasReadout()
        val pause = binding != null && binding == conversation?.interval?.pause &&
            goal.referenceAction() == ReferenceAction.PAUSE && current.source.pauseButton(goal) == target
        val direct = action is AgentAction.Tap && bound.decision == Decision.REVIEW &&
            !target.visualOnly && !target.hiddenEffect() && !target.node.roleWords.riskyControl() &&
            !target.node.roleWords.sensitiveAction() && target.clickAction == null && (counter || pause)
        val permission = if (direct) Decision.DIRECT else bound.decision
        fun show() = preview(action, label, permission, checkAfterCursor = true, checkedForReview = checkedForReview) {
            val origin = source ?: return@preview fail(R.string.agent_focus)
            TargetFlight(action, current, bound, fromLaunch, origin, label, frame).start()
        }
        if (bound.item.target.visualOnly && action is AgentAction.Tap && bound.decision == Decision.REVIEW) {
            val token = generation
            service.fly(bound.item.target, ControlStep.Point(label)) {
                if (token == generation && guard()) show()
            }
        } else show()
    }

    // One preview owns the flight and the last check at the cursor tip.
    private inner class TargetFlight(
        val action: AgentAction, val current: AgentScreen, bound: AgentTarget, val fromLaunch: Boolean,
        val origin: SelectionSource, val label: String, val frame: ScreenFrame?
    ) {
        private val token = generation
        private val item = bound.item
        private val step = bound.step
        private val decision = bound.decision
        private val exactLayout = bound.exactLayout
        private val directTap = quick && decision == Decision.DIRECT && action is AgentAction.Tap
        private val byLabel = binding == null && (!plannedWithImage || fromLaunch)
        private val directPoint = quick && byLabel && action is AgentAction.Point && journal.progress.resultTopic == null
        private val launchPoint = directPoint && fromLaunch && item.target.node.navigationRole()
        private val followTab = launchPoint || directTap && byLabel && item.target.node.navigationRole()
        private val openingSearch = directTap && byLabel && !plannedWithImage && !navigatedInApp &&
            launched?.packageName == origin.packageName &&
            currentSearch?.nextControl(current, journal.progress, namedApps, justOpened = true) == action
        private val searchMenu = directTap && byLabel && !plannedWithImage && journal.progress.seekingResult &&
            currentSearch?.verifiedOn(current) == true &&
            current.resultControl(item.target, null, results = true) == ResultControl.MENU
        private var followedBlink = false
        private var verifiedAt = 0L
        private var blinkUntil = 0L

        private fun waitingForReadout(fresh: ControlScreen?): Boolean {
            if (reviewingStart?.blink(current.source, fresh) != true) return false
            if (blinkUntil == 0L) blinkUntil = elapsedRealtime() + 1_200
            if (elapsedRealtime() >= blinkUntil) return false
            PipTiming.mark("review_readout_hidden")
            phase = Phase.ACTING
            afterChange(180) { if (guard()) start() }
            return true
        }

        fun start() {
            read({
                if (directTap) tree.agentObservation(origin, ::valid)?.screen else tree.agentSnapshot(origin, ::valid)
            }, ::checkTarget)
        }

        private fun checkTarget(fresh: ControlScreen?) {
            if (!guard()) return
            val verified = when {
                current.source.stillMatches(fresh) -> current
                current.source.counterTick(fresh, reviewingPause, elapsedRealtime() - plannedAt) -> fresh?.forTask(current.app)
                exactLayout -> return fail(R.string.agent_focus)
                searchMenu -> menuOn(fresh)
                launchPoint -> current.repositionPoint(fresh, item, goal) ?: tabOn(current, fresh, item, true)
                directPoint -> current.beforePoint(fresh, item)
                directTap && byLabel -> current.afterLayout(fresh, item) ?: tabOn(current, fresh, item, true)
                else -> null
            }
            verifiedAt = elapsedRealtime()
            if (verified == null) {
                if (waitingForReadout(fresh)) return
                PipTiming.mark(current.targetChange(fresh, item.target, followTab))
                if (followTab && fresh != null && current.awaitingTabLayout(fresh, item, fromLaunch)) {
                    return resampleTab(current, item)
                }
                return changed(current, fresh, item.target)
            }
            val row = when {
                searchMenu -> verified.sameMenuButton(item.target)
                followTab -> verified.items.singleOrNull { it.target.node == item.target.node }
                else -> verified.button(item.id)
            } ?: return fail(R.string.agent_focus)
            if (verified !== current) strip.reveal(row.target)
            flyTo(verified, row, directPoint || followTab || searchMenu || openingSearch)
        }

        private fun menuOn(after: ControlScreen?): AgentScreen? {
            if (!searchMenu || after == null ||
                !current.source.playbackTick(after, elapsedRealtime() - plannedAt, item.target)) return null
            return after.forTask(current.app).takeIf {
                currentSearch?.verifiedOn(it) == true && !it.emptyResults() && it.sameMenuButton(item.target) != null
            }
        }

        private fun tabOn(view: AgentScreen, after: ControlScreen?, row: AgentItem, follow: Boolean): AgentScreen? {
            if (!followTab || !fromLaunch || followedBlink) return null
            return view.tabAfterBlink(after, row, goal, follow, elapsedRealtime() - plannedAt)?.also { followedBlink = true }
        }

        private fun changed(before: AgentScreen, after: ControlScreen?, target: ControlTarget) {
            if ((directTap || directPoint) && before.canReplan(after, target)) {
                journal.notDispatched(current, action, currentSearch)
                service.clearCursor()
                refreshPlan()
            } else fail(R.string.agent_focus)
        }

        private fun resampleTab(view: AgentScreen, row: AgentItem) {
            PipTiming.mark("tab_settling")
            phase = Phase.ACTING
            later(85) {
                if (!guard()) return@later
                read({ tree.agentSnapshot(origin, ::valid) }) { fresh ->
                    if (!guard()) return@read
                    val settled = view.afterLayout(fresh, row) ?: tabOn(view, fresh, row, false)
                    if (settled == null) {
                        PipTiming.mark(view.targetChange(fresh, row.target, true))
                        return@read fail(R.string.agent_focus)
                    }
                    val next = settled.items.singleOrNull { it.target.node == row.target.node }
                        ?: return@read fail(R.string.agent_focus)
                    strip.reveal(next.target)
                    flyTo(settled, next, false)
                }
            }
        }

        // No operation was sent. Follow at most one layout shift and one counter blink.
        private fun shifted(view: AgentScreen, row: AgentItem, follow: Boolean, after: ControlScreen?) {
            if (exactLayout) return fail(R.string.agent_focus)
            val target = row.target
            if (follow && followTab && after != null && view.awaitingTabLayout(after, row, fromLaunch)) {
                return resampleTab(view, row)
            }
            if (follow && searchMenu) {
                val refreshed = menuOn(after) ?: return changed(view, after, target)
                val menu = refreshed.sameMenuButton(target) ?: return changed(view, after, target)
                phase = Phase.ACTING
                return flyTo(refreshed, menu, false)
            }
            tabOn(view, after, row, follow)?.let { refreshed ->
                val tab = refreshed.items.singleOrNull { it.target.node == target.node }
                    ?: return fail(R.string.agent_focus)
                phase = Phase.ACTING
                strip.reveal(tab.target)
                return flyTo(refreshed, tab, follow && tab.target == target)
            }
            val moved = when {
                !follow -> null
                launchPoint -> view.repositionPoint(after, row, goal)
                else -> view.afterLayout(after, row)
            }
            val next = if (launchPoint) moved?.items?.singleOrNull { it.target.node == target.node }
                else moved?.item(row.id)
            if (moved == null || next == null || !followTab && next.target == target) {
                return changed(view, after, target)
            }
            if (openingSearch) {
                val refreshed = currentSearch?.nextControl(moved, journal.progress, namedApps, justOpened = true)
                if (refreshed != action || next.target.node != target.node) return fail(R.string.agent_focus)
                PipTiming.mark("search_layout_verified")
            }
            phase = Phase.ACTING
            strip.reveal(next.target)
            flyTo(moved, next, false)
        }

        private fun flyTo(view: AgentScreen, row: AgentItem, follow: Boolean) {
            // A refreshed ID must still point to the control the user saw.
            if (row != item && (row.label != item.label || row.target.node != item.target.node &&
                    !(searchMenu && view.sameMenuButton(item.target) == row))) return fail(R.string.agent_focus)
            service.fly(row.target, step) {
                if (token != generation || !guard()) return@fly
                val target = row.target
                val check = when {
                    frame == null || step !is ControlStep.Tap || step.hold -> FrameCheck.Screen
                    target.visualOnly && decision == Decision.REVIEW && view.iconNeedsOnlyLocalPixels(goal) ->
                        FrameCheck.Button(target)
                    action !is AgentAction.Tap || action.finishOnSelection || fromLaunch || exactLayout ||
                        binding != null || viewer != null || currentSearch != null || service.keyboardVisible() -> FrameCheck.Screen
                    view.independentTap(goal, target) -> FrameCheck.Button(target)
                    motionSample != null && view.tracksButton(goal, target) -> FrameCheck.Button(target, motionSample)
                    else -> FrameCheck.Screen
                }
                if (frame != null) PipTiming.mark(if (check is FrameCheck.Button) "visual_local_check" else "visual_full_check")
                confirmFrame(check) { dispatch(view, row, follow, it) }
            }
        }

        private fun dispatch(view: AgentScreen, row: AgentItem, follow: Boolean, verified: ScreenFrame?) {
            if (token != generation || !guard()) return
            val target = row.target
            if (target.visualOnly && (verified == null || service.keyboardVisible() ||
                    strip.bounds.intersects(target.left, target.top, target.right, target.bottom))) {
                return fail(R.string.agent_focus)
            }
            fun ready() = token == generation && valid() && verified?.fresh() != false
            if (step is ControlStep.Point) {
                read({ tree.agentSnapshot(origin, ::ready) }) { pointed ->
                    if (!guard()) return@read
                    if (!ready()) return@read fail(R.string.agent_focus)
                    if (!view.source.stillMatches(pointed) && !(directPoint && view.stableTarget(pointed, target))) {
                        PipTiming.mark(view.targetChange(pointed, target, followTab))
                        return@read shifted(view, row, follow, pointed)
                    }
                    val checked = if (pointed != null && view.source !== pointed) pointed.forTask(view.app) else view
                    if (journal.progress.anotherPointAfter(label)) {
                        journal.observed(label, "pointed at the verified control")
                        PipTiming.mark("action_verified")
                        binding = null
                        advance()
                        return@read observe()
                    }
                    if (!target.visualOnly) reference = binding ?: PointedControl(checked, target, frame, fromLaunch)
                    finish(label, PipMood.DONE, keepCursor = true, evidence = checked)
                }
                return
            }
            pendingClick = true
            phase = Phase.CHECKING
            feed?.follow(null)
            val pauseElapsed = if (target == reviewingPause) elapsedRealtime() - verifiedAt else null
            read({ tree.agentPerform(origin, target, step, view.source, pauseElapsed, verified, running = ::ready) }) { result ->
                if (result !is AgentDispatch.Sent) {
                    pendingClick = false
                    if (result is AgentDispatch.Changed && guard()) {
                        if (waitingForReadout(result.screen)) return@read
                        PipTiming.mark("dispatch_" + view.targetChange(result.screen, target, followTab))
                        return@read shifted(view, row, follow, result.screen)
                    }
                    PipTiming.mark("dispatch_rejected")
                    return@read fail(R.string.agent_focus)
                }
                val entry = if (step is ControlStep.Type) VerifiedEntry(target, step.text) else null
                val finalTab = action is AgentAction.Tap && decision == Decision.DIRECT &&
                    (action.finishOnSelection || view.requestedTab(goal, action) ||
                        binding?.target == target && view.source.tabGroupContains(target))
                val sent = if (action is AgentAction.Tap) action.copy(id = row.id) else action
                outcome(view, label, sent, entry, tapped = step is ControlStep.Tap,
                    selection = target.takeIf { finalTab }, submit = action is AgentAction.Type && action.submit)
            }
        }
    }

    private fun submitFocusedSearch(current: AgentScreen) {
        if (current.source.searchField == null) return retry("No focused Search key. Use a visible control if available.")
        val origin = source ?: return fail(R.string.agent_focus)
        val entered = currentSearch?.takeIf {
            it.packageName == origin.packageName && it.input == PendingSearch.Input.TYPED
        }
        val query = journal.progress.focusedQuery(entered?.query)
        if (!current.permitsSubmit(goal, query, journal.progress, origin.packageName == startingApp, namedApps)) {
            return fail(R.string.agent_search_scope)
        }
        val decision = query?.let(journal.progress::queryDecision) ?: Decision.REVIEW
        val label = if (query != null && quick && decision == Decision.DIRECT)
            text(R.string.agent_search, current.app, query) else text(R.string.agent_submit)
        preview(AgentAction.Submit, label, decision) { frame ->
            phase = Phase.CHECKING
            read({ tree.agentSubmitFocusedSearch(origin, current.source) { valid() && frame?.fresh() != false } }) { sent ->
                if (!sent) return@read fail(R.string.agent_focus)
                if (query != null && entered == null) {
                    currentSearch = PendingSearch(origin.packageName, query, input = PendingSearch.Input.TYPED)
                }
                outcome(current, label, AgentAction.Submit)
            }
        }
    }

    private fun outcome(
        before: AgentScreen, summary: String, action: AgentAction, entry: VerifiedEntry? = null,
        tapped: Boolean = false, selection: ControlTarget? = null, submit: Boolean = false
    ) {
        PipTiming.mark("verification_start")
        reviewUntil = Long.MAX_VALUE
        val since = elapsedRealtime()
        val outcome = PendingOutcome(before, action, journal.progress, entry != null, tapped, selection, binding?.target)
        val control = outcome.control
        val document = if (call == null && !live && control != null) journal.progress.documentToRead(before, control) else null
        var entering: Int? = null
        var connectionPoll = 100L
        fun check(): Unit = read(tree::selectionSource) settled@{ now ->
            pendingClick = false
            val remaining = elapsedRealtime() - since < SETTLE_MS
            if (document != null && (now != null && now.packageName != before.source.packageName ||
                    now == null && elapsedRealtime() - since > 350)) return@settled offerViewer(document)
            if (now == null && remaining) return@settled afterChange(95, work = ::check)
            if (now == null || now.packageName != before.source.packageName) return@settled fail(R.string.agent_handoff)
            if (outcome.pinned && now != source) return@settled fail(R.string.agent_focus)
            source = now
            if (now.windowId != before.source.windowId && entering != now.windowId) {
                if (!remaining) return@settled fail(R.string.agent_unverified)
                entering = now.windowId
                val delay = service.windowMotionMs() - (elapsedRealtime() - since)
                if (delay > 0) return@settled later(delay, ::check)
            }
            read({
                if (entry != null && !tree.agentMatches(now, entry, ::valid)) null
                else tree.agentSnapshot(now, ::valid)?.forTask(before.app)
            }) { observed ->
                if (observed != null && !guard()) return@read
                val result = outcome.assess(observed, elapsedRealtime() - since)
                when (result) {
                    is PendingOutcome.Wait -> return@read if (result.onChange) afterChange(result.delay, work = ::check)
                        else later(result.delay, ::check)
                    PendingOutcome.Challenge -> return@read fail(R.string.agent_challenge)
                    PendingOutcome.Edited -> return@read fail(R.string.agent_focus)
                    PendingOutcome.Unchanged -> {
                        journal.accepted(summary)
                        if (action is AgentAction.Scroll && journal.stalled(before, observed, action)) {
                            return@read retry("The scroll left this list unchanged. Do not repeat it. " +
                                "Choose a different visible list or a different route within the goal, or report blocked.",
                                R.string.agent_scroll_stalled)
                        }
                        return@read fail(R.string.agent_unverified)
                    }
                    PendingOutcome.Unverified -> return@read fail(R.string.agent_unverified)
                    is PendingOutcome.Option -> return@read verifyOption(result.requested, before, result.button, changed = true)
                    is PendingOutcome.Transition -> return@read verifyTransition(now, before, result.button,
                        result.replacement, summary, since, playback = outcome.playbackChoice)
                    is PendingOutcome.Updated -> Unit
                }
                val after = result.screen
                val typed = currentSearch
                if (action == AgentAction.Submit && typed?.input == PendingSearch.Input.TYPED &&
                    typed.packageName == now.packageName) {
                    val search = typed.copy(input = PendingSearch.Input.SUBMITTED,
                        resultsOnly = typed.resultsOnly || journal.progress.resultsOnly(typed.query))
                    if (search.receiptOnly) {
                        if (after.emptyResults()) return@read clarify(text(R.string.agent_search_empty))
                        if (!search.verifiedOn(after)) {
                            if (!remaining) return@read fail(R.string.agent_unverified)
                            return@read afterChange(375, work = ::check)
                        }
                    }
                    if (remaining && search.resultsOnly && after.searchInProgress() && !search.verifiedOn(after)) {
                        return@read afterChange(375, work = ::check)
                    }
                    currentSearch = search
                }
                if (entry != null && entry.target.isSearchControl()) {
                    val prior = currentSearch
                    if (prior == null || prior.verifiedOn(before)) {
                        currentSearch = PendingSearch(now.packageName, entry.text, input = PendingSearch.Input.TYPED,
                            receiptOnly = submit && !journal.progress.requestedSearch)
                    } else if (prior.packageName == now.packageName && prior.query.equals(entry.text, true)) {
                        currentSearch = prior.copy(input = PendingSearch.Input.TYPED)
                    }
                }
                if (submit && entry != null) {
                    if (after.source.searchField == null && elapsedRealtime() - since < 450) {
                        return@read afterChange(110, signal = Signal.CONNECTION, work = ::check)
                    }
                    if (!journal.begin(after, AgentAction.Submit, currentSearch)) return@read fail(R.string.agent_unverified)
                    return@read read({ tree.agentSubmitSearch(now, entry, ::valid) }) submitted@{ dispatch ->
                        if (!guard()) return@submitted
                        val timeLeft = SETTLE_MS - (elapsedRealtime() - since)
                        if (dispatch == SearchDispatch.CONNECTING && timeLeft > 0) {
                            PipTiming.mark("search_connection_pending")
                            journal.notDispatched(after, AgentAction.Submit, currentSearch)
                            val delay = minOf(timeLeft, connectionPoll)
                            connectionPoll = minOf(600L, connectionPoll * 2)
                            return@submitted afterChange(delay, signal = Signal.CONNECTION, work = ::check)
                        }
                        if (dispatch == SearchDispatch.CHANGED) return@submitted fail(R.string.agent_focus)
                        journal.progress.changed(action, before, summary)
                        if (dispatch == SearchDispatch.SENT) return@submitted outcome(after, summary, AgentAction.Submit)
                        if (dispatch == SearchDispatch.CONNECTING) return@submitted fail(R.string.agent_keyboard_unavailable)
                        read({ tree.agentMatches(now, entry, ::valid) }) verified@{ unchanged ->
                            if (!unchanged) return@verified fail(R.string.agent_focus)
                            journal.observed("Typed into the field", "text verified")
                            if (currentSearch?.receiptOnly == true) return@verified fail(R.string.agent_unverified)
                            retry("Text entered. No Search key was available. Check visible results or a search button. Do not type it again.")
                        }
                    }
                }
                if (tapped) {
                    val keypad = journal.progress.keypad
                    if (keypad != null && (action !is AgentAction.Tap || !keypad.record(before, action, after))) {
                        return@read fail(R.string.agent_unverified)
                    }
                    navigatedInApp = true
                    outcome.control?.let { currentSearch = currentSearch?.afterTap(before, it, after) }
                    // A sort or filter can leave the same query active on a new result list.
                    if (currentSearch?.verifiedOn(before) == true && (outcome.playbackChoice || currentSearch?.verifiedOn(after) != true)) currentSearch = null
                    output = after.newOutput(before, output)
                }
                journal.progress.changed(action, before, summary)
                journal.progress.observe(after)
                journal.progress.results(currentSearch, after)
                PipTiming.mark("outcome_observed")
                journal.observed(summary, when {
                    entry != null -> "text verified"
                    output != null -> "a new private result is ready to check"
                    else -> result.changes.ifBlank { "screen changed" }
                })
                if (control != null) journal.checkLayout(before, after, control)
                val tab = outcome.referencedTab
                if (tab != null) {
                    return@read read({ tree.agentSnapshot(now, ::valid)?.forTask(before.app) }) confirm@{ fresh ->
                        if (!guard()) return@confirm
                        if (fresh?.confirmsReferencedTab(before, tab) != true || !after.source.canRefresh(fresh.source))
                            return@confirm fail(R.string.agent_unverified)
                        PipTiming.mark("action_verified")
                        finish(text(R.string.agent_evidence, tab.label), PipMood.DONE, keepCursor = true, evidence = fresh)
                    }
                }
                if (output == null) journal.progress.keypad?.result(after)?.let { value ->
                    screen = after
                    return@read finishWithEvidence(value, keepCursor = true)
                }
                if (control != null && outcome.openingItem && journal.progress.allObserved && currentSearch == null) {
                    screen = after
                    return@read finishWithEvidence(control.label, keepCursor = true)
                }
                phase = Phase.OBSERVING
                feed?.follow(now.windowId)
                if (action is AgentAction.Tap && action.finishOnSelection && control?.checked == false &&
                    currentSearch == null && output == null && after.confirmsChoice(before, control, goal)) {
                    journal.progress.selected(control.label)
                    if (!journal.progress.canFinish(after, control.label)) return@read ready(now, after)
                    return@read read({ tree.agentSnapshot(now, ::valid)?.forTask(before.app) }) choice@{ fresh ->
                        if (!guard()) return@choice
                        if (fresh?.confirmsChoice(before, control, goal) != true ||
                            !journal.progress.canFinish(fresh, control.label)) return@choice fail(R.string.agent_unverified)
                        PipTiming.mark("action_verified")
                        finish(text(R.string.agent_evidence, control.label), PipMood.DONE, keepCursor = true, evidence = fresh)
                    }
                }
                if (selection != null && output == null && currentSearch == null &&
                    (outcome.tabRequest != null || after.confirmsSelection(before, selection, goal))) {
                    journal.progress.selected(selection.label)
                    if (!journal.progress.canFinish(after, selection.label)) return@read ready(now, after)
                    screen = after
                    return@read finishWithEvidence(selection.label, keepCursor = true)
                }
                // A one-control reference ends here. A new panel cannot request another action.
                if (control != null && binding?.target == control && journal.progress.refersTo(before, control)) {
                    return@read finish(text(R.string.agent_tapped, control.label), PipMood.PAUSED,
                        handoff = ExchangeStatus.UNVERIFIED)
                }
                // Reuse the settled rows for local checks, including a correction after a scroll.
                if (vision || after.items.isEmpty()) {
                    if (!finishSearch(after)) observe()
                } else ready(now, after)
            }
        }
        afterChange(85, signal = if (entry != null) Signal.TEXT else Signal.CONTENT, work = ::check)
    }

    private fun verifyOption(option: CheckedOption, before: AgentScreen, control: ControlTarget, changed: Boolean) {
        val origin = source ?: return fail(R.string.agent_focus)
        phase = Phase.CHECKING
        read({ tree.agentSnapshot(origin, ::valid)?.forTask(before.app) }) { now ->
            if (!guard()) return@read
            if (now == null || !option.confirmed(before, now, control) || !journal.progress.holdsSelection(now))
                return@read fail(R.string.agent_unverified)
            val message = text(if (option.enabled) R.string.agent_enabled else R.string.agent_disabled, control.label)
            journal.progress.confirmed(option, now)
            journal.observed(control.label, message)
            PipTiming.mark("action_verified")
            if (journal.progress.allObserved) return@read finish(message, PipMood.DONE, keepCursor = changed, evidence = now)
            phase = Phase.OBSERVING
            feed?.follow(origin.windowId)
            ready(origin, now)
        }
    }

    private fun verifyTransition(
        origin: SelectionSource, before: AgentScreen, target: ControlTarget, result: ControlTarget, summary: String,
        appliedAt: Long, playback: Boolean = false
    ) {
        read({ tree.agentSnapshot(origin, ::valid)?.forTask(before.app) }) { fresh ->
            if (!guard()) return@read
            val confirmed = if (playback) fresh?.playbackStarted(before, target.label)
                else fresh?.controlTransition(before, target)
            // A second inverse check independently matches the approved button while its bounds animate.
            if (fresh == null || confirmed?.label != result.label || playback && confirmed != result ||
                !journal.progress.acceptsButton(before, target, hold = false) ||
                !journal.progress.hasRequestedTitle(fresh) || !journal.progress.holdsSelection(fresh)) {
                return@read fail(R.string.agent_unverified)
            }
            PipTiming.mark("action_verified")
            val proposed = journal.progress.proposedTransition(target)
            journal.progress.transitioned(target, result.label, playback)
            journal.observed(summary, "verified control changed to " + result.label)
            if (currentSearch?.verifiedOn(before) == true) currentSearch = null
            if (proposed) {
                // Approval bound this tap. The model alone linked it to the wider request.
                return@read finish(text(R.string.agent_transition, target.label, result.label), PipMood.PAUSED,
                    keepCursor = true, clarify = true)
            }
            if ((journal.progress.allObserved || binding?.target == target) && currentSearch == null) {
                interval = VerifiedInterval.start(fresh, confirmed, appliedAt)
                    ?: conversation?.interval?.until(origin.windowId, target, appliedAt)
                val evidence = if (playback) text(R.string.agent_playing, target.label)
                    else text(R.string.agent_transition, target.label, result.label)
                return@read finish(evidence, PipMood.DONE, keepCursor = true, evidence = fresh)
            }
            phase = Phase.OBSERVING
            ready(origin, fresh)
        }
    }

    // No work runs while the user chooses a viewer. The next tap permits a single read.
    private fun offerViewer(title: String) {
        stop()
        service.endVoiceFollowUp()
        service.clearCursor()
        source = null
        strip.outside = null
        val token = generation
        fun close() {
            if (token == generation) service.showHandle()
        }
        strip.leaveTitleVisible()
        strip.update(PipMood.PAUSED, text(R.string.agent_viewer), text(R.string.agent_viewer_hint, title, model.config.model),
            R.string.agent_read_here, approve = true, truncated = ::close) {
            if (generation != token || !strip.visible) return@update
            val window = tree.activeWindowId()
            if (window == null || ModelSession.current !== model || !service.agentScreenAccess ||
                service.agentVision != vision || service.agentLive ||
                !service.beginAgent(goal, model, window, viewer = ViewerRead(title, returnPlace))) close()
        }
        main.postDelayed(::close, APPROVAL_MS)
    }

    private fun draw(action: AgentAction.Draw) {
        if (action.canvas != null && !observing) return fail(R.string.agent_needs_screen)
        val canvas = action.canvas?.let { screen?.item(it)?.takeIf(AgentItem::canvas) }
        if (action.canvas != null && canvas == null) return fail(R.string.agent_canvas_missing)
        val prior = if (action.append) conversation?.drawing ?: return fail(R.string.agent_canvas_missing) else null
        if (prior != null && action.canvas != null) return fail(R.string.agent_canvas_missing)
        val drawing = if (prior == null) action.drawing else prior.append(action.drawing)
            ?: return fail(R.string.agent_ink_full)
        val count = action.drawing.strokeCount
        if (canvas != null && screen?.source?.clearCanvas(canvas.target) != true) return fail(R.string.agent_canvas_missing)
        val label = if (canvas != null) service.resources.getQuantityString(R.plurals.agent_canvas, count, count, canvas.label)
            else service.resources.getQuantityString(R.plurals.agent_sketch, count, count)
        preview(action, label, if (canvas == null) Decision.DIRECT else Decision.REVIEW) { frame ->
            if (!guard()) return@preview
            val current = source ?: return@preview fail(R.string.agent_focus)
            val shown = if (canvas == null) {
                ink.show(drawing, strip.bounds, prior?.strokeCount ?: 0) {
                    if (guard()) offerDrawing(drawing)
                }
            } else {
                val target = canvas.target
                val area = Rect(target.left, target.top, target.right, target.bottom)
                val approved = screen?.source ?: return@preview fail(R.string.agent_focus)
                val token = generation
                ink.write(action.drawing, area, strip.bounds, {
                    approved.stillMatches(tree.agentSnapshot(current) { generation == token && valid() })
                }, frame) { ok ->
                    if (ok && focused()) finish(text(R.string.agent_ink_sent), PipMood.PAUSED)
                    else fail(R.string.agent_unverified)
                }
            }
            if (!shown) fail(R.string.agent_canvas_missing)
            else if (canvas == null) reviewUntil = Long.MAX_VALUE
        }
    }

    private fun offerDrawing(drawing: InkDrawing) {
        val complete = journal.progress.drawingCompletesGoal()
        val status = if (complete) ExchangeStatus.COMPLETE else ExchangeStatus.UNVERIFIED
        stop()
        service.clearCursor()
        val token = generation
        val message = if (complete) service.resources.getQuantityString(R.plurals.agent_drew, drawing.strokeCount, drawing.strokeCount)
            else text(R.string.agent_unverified)
        ChatTasks.finish(message, status)
        val resuming = call == null && source?.let {
            service.queueVoiceFollowUp(this, it, goal, message, keepAnswer = true, drawing = drawing, status = status)
        } == true
        if (!resuming) service.endVoiceFollowUp()
        val title = text(when {
            call != null -> R.string.call_title
            complete -> R.string.agent_done
            else -> R.string.agent_stopped
        })
        fun dismiss() {
            if (generation == token) call?.dismissDrawing() ?: service.showHandle()
        }
        call?.keepDrawing(message, drawing, status)
        strip.update(if (complete) PipMood.DONE else PipMood.PAUSED, title, message,
            R.string.agent_save, finished = call == null, keepStop = resuming,
            edit = if (call != null || resuming) null else { { showFollowUp(message, drawing, status) } }) {
            if (generation != token) return@update
            main.removeCallbacksAndMessages(null)
            strip.update(PipMood.WORKING, title, text(R.string.agent_saving), finished = call == null)
            service.reads.execute {
                val saved = service.saveDrawing(drawing) { generation == token }
                main.post {
                    if (generation != token) return@post
                    val mood = if (saved) PipMood.DONE else PipMood.ERROR
                    val saveStatus = if (saved) R.string.agent_saved else R.string.agent_save_error
                    strip.update(mood, title, text(saveStatus), R.string.close, finished = call == null) { dismiss() }
                    main.postDelayed({ dismiss() }, service.feedbackTimeout(8_000))
                }
            }
        }
        main.postDelayed({ dismiss() }, 90_000)
    }

    private fun fail(id: Int) {
        if (active && BuildConfig.DEBUG) PipTiming.mark("stop_" + service.resources.getResourceEntryName(id))
        finish(text(id), PipMood.ERROR)
    }

    private fun finish(
        message: String, mood: PipMood, keepCursor: Boolean = false, handoff: ExchangeStatus? = null,
        clarify: Boolean = false, evidence: AgentScreen? = null
    ) {
        if (!active) return
        val status = handoff ?: when {
            mood == PipMood.DONE -> ExchangeStatus.COMPLETE
            mood == PipMood.PAUSED -> ExchangeStatus.UNVERIFIED
            else -> unfinishedStatus
        }
        if (status == ExchangeStatus.COMPLETE && !journal.progress.objective.satisfiedOn(evidence))
            return fail(R.string.agent_unverified)
        val errorScreen = evidence ?: screen
        ChatTasks.finish(message, status)
        stop()
        if (!keepCursor) service.clearCursor()
        ink.clear()
        if (call != null) return call.finished(message, mood, if (keepCursor) source?.windowId else null,
            status = status, interval = interval, reference = reference, returnPlace = returnPlace,
            publicSearch = publicSearch, clarification = clarify, answeredAside = answeredAside)
        val state = when (mood) {
            PipMood.DONE -> R.string.agent_done
            PipMood.PAUSED -> R.string.agent_handed_off
            else -> R.string.agent_stopped
        }
        val canFollow = mood == PipMood.DONE || handoff != null
        val resuming = canFollow && source?.let { service.queueVoiceFollowUp(this, it, goal, message, status = status) } == true
        if (!resuming) service.endVoiceFollowUp()
        val followUp = !resuming && source != null && (canFollow || clarify) &&
            !draft && validAnswerText(message)
        if (mood == PipMood.ERROR && !resuming && !followUp) {
            service.positionInput(null)
            if (answer.showError(message, errorScreen)) {
                strip.close()
                return
            }
        }
        val button = when {
            resuming -> R.string.stop
            followUp -> R.string.agent_continue
            else -> R.string.close
        }
        strip.update(mood, text(if (resuming) R.string.pip_follow_up_soon else state), message,
            button, finished = true, keepStop = resuming) {
            if (followUp) showFollowUp(message, status = status) else service.showHandle()
        }
        if (!resuming) main.postDelayed({ if (!service.typing) service.showHandle() }, service.feedbackTimeout(if (followUp) 12_000 else 6_000))
    }

    private fun stop() {
        if (active) PipTiming.mark("task_end")
        active = false
        phase = Phase.FINISHED
        disconnect()
        advance()
        service.watchContent(false)
        main.removeCallbacksAndMessages(null)
        client?.cancel()
        client = null
        pendingClick = false
        screen = null
        plannedFrame = null
        motionSample = null
        apps = emptyList()
        namedApps = emptyList()
        availableApps = emptyList()
    }

    override fun close() {
        stop()
        source = null
        answer.close()
        ink.close()
        strip.close()
    }
}
