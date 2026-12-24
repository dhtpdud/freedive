package dev.freedive

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.content.edit
import androidx.core.view.doOnPreDraw
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import dev.freedive.ControlStep.*

internal var Context.quickNavigation: Boolean
    get() = getSharedPreferences("control_options", Context.MODE_PRIVATE).getBoolean("quick_navigation", true)
    set(value) {
        if (value != quickNavigation) ModelSession.current?.let(LiveCallService::revoke)
        if (!value) earlyPlanning = false
        getSharedPreferences("control_options", Context.MODE_PRIVATE).edit {
            putBoolean("quick_navigation", value)
        }
    }

internal class ControlPanel(
    private val service: ControlService,
    private val manager: WindowManager,
    private val voice: LocalVoice,
    private val previous: PreviousExchange? = null
) {
    private val ui = ControlViews(service)
    private val main = Handler(Looper.getMainLooper())
    private val model = ModelSession.current
    private val runner = ControlRunner(service, this)
    private val colors = PillColors(ui.card, ui.stroke, ui.primaryText, ui.muted, ui.mint)
    private val voicePill = VoicePill(service, colors)
    private var feed: LiveFeed? = null
    private var warm: RealtimeChannel? = null
    var launchers: List<LaunchableApp>? = null
        private set
    var agentStrip: AgentStrip? = null
        private set
    private var artwork: ScreenArtwork? = null
    private val root = object : LinearLayout(service) {
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (hasWindowFocus && editing) windowInsetsController?.show(WindowInsets.Type.ime())
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (active && event.actionMasked == MotionEvent.ACTION_OUTSIDE && !editing) {
                if (service.onHandle(event)) return true
                // Android reports our own accessibility clicks as outside touches too.
                val ownClick = clicking && event.deviceId == 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_UNKNOWN
                if (!ownClick && (followUpWindow == null || !service.retireAnswerMic())) service.showHandle()
                return true
            }
            if (active && running && event.actionMasked == MotionEvent.ACTION_DOWN) {
                service.showHandle()
                return true
            }
            return super.dispatchTouchEvent(event)
        }
    }.apply {
        orientation = LinearLayout.VERTICAL
        isFocusableInTouchMode = true
        id = R.id.screen_panel
        clipChildren = false
        importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
    }
    private val stop = PipButton(service).apply {
        id = R.id.screen_cancel
        badge = PipButton.Badge.STOP
        contentDescription = service.getString(R.string.stop)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setOnClickListener { service.showHandle() }
    }
    private val entry = ui.pipBar { openConversation() }.apply {
        submit.contentDescription = service.getString(R.string.screen_run)
    }
    private val input = entry.input.apply {
        id = R.id.screen_text
        isSingleLine = false
        maxLines = 3
        setRawInputType(inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE.inv())
        imeOptions = (imeOptions and EditorInfo.IME_MASK_ACTION.inv()) or EditorInfo.IME_ACTION_GO
    }
    private val options = ui.column()
    private val guidance = ui.column()
    private val inspect = ui.button(R.string.screen_labels, R.id.screen_inspect)
    private val ask = ui.button(R.string.model_ask, R.id.screen_model)
    private var canAsk = false
    private var canAttach = false
    private val review = ui.button(R.string.screen_allow, R.id.screen_approve, ui.mint)
    private val quick = ui.check(R.string.screen_quick, R.id.screen_quick).apply {
        isChecked = service.quickNavigation
        setOnClickListener { service.quickNavigation = isChecked }
    }
    private val useAgent = ui.check(R.string.agent_use_model, R.id.agent_enabled).apply { isChecked = model != null }
    private val access = model?.access
    private val attachment = ui.check(
        if (access == ScreenAccess.IMAGES) R.string.agent_include_image else R.string.agent_include_text,
        R.id.agent_include
    )
    private val share = ui.check(R.string.screen_include, R.id.screen_share)
    private val app = ui.label(R.string.screen_title, 14, ui.mint).apply { id = R.id.screen_info }
    private val status = ui.label(R.string.screen_checking, 15, ui.primaryText).apply {
        setPadding(ui.dp(10), ui.dp(8), ui.dp(10), ui.dp(8))
        id = R.id.screen_progress
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val labels = ui.label(size = 15).apply { id = R.id.screen_readout }
    private val body = object : ScrollView(service) {
        init {
            background = ui.shape(ui.card, 22).apply { setStroke(ui.dp(1), ui.stroke) }
            setPadding(ui.dp(6), ui.dp(5), ui.dp(6), ui.dp(5))
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val limit = ui.dp((ui.config.screenHeightDp * 0.39f).toInt())
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(
                minOf(MeasureSpec.getSize(heightMeasureSpec), limit), MeasureSpec.AT_MOST))
        }
    }
    private val above = service.anchorY + service.size / 2 > service.area.height() / 2
    private val position = service.layout().apply {
        flags = flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
    }
    private var keyboardShown = false
    private var availableHeight = service.area.height()
    private val collapse = Runnable { service.showHandle() }
    private var writing = false
    private var active = false
    private var followUpWindow: SelectionSource? = null
    private var voiceGeneration = 0L
    private var editing = false
    private var closeOnBack: Any? = null
    var inspection: ControlScreen? = null
        private set
    private var ready = false
    private var whenReady: (() -> Unit)? = null
    private var inspectionForFollowUp = false
    private var previewedSearch: PhoneTask? = null
    var clicking = false

    private var running = false
    val stopReady get() = running && stop.isShown && root.width == service.size && !root.hasWindowFocus()

    private val verifyWindow = Runnable {
        val id = runner.windowId ?: return@Runnable
        if (!active) return@Runnable
        val changed = !service.sameWindow(id) ||
            followUpWindow?.let { model == null || !service.canResumeVoice(model, it) } == true
        if (changed) {
            service.showHandle()
            Toast.makeText(service, R.string.screen_changed, Toast.LENGTH_SHORT).show()
        }
    }

    // Keep the prompt at the finger's last position, clear of the keyboard.
    fun place() {
        val speaking = voicePill.isVisible
        val showAsk = canAsk && !speaking && entry.isVisible && options.isVisible && !useAgent.isChecked
        ask.isVisible = showAsk
        val details = !speaking && (showAsk || status.isVisible || options.isVisible)
        val showStop = !speaking && !entry.isVisible
        if (showStop && service.composerBounds == null) service.positionInput(null)
        if (entry.isVisible && service.composerBounds != null && followUpWindow == null) service.dismissComposer()
        val wasRunning = running
        running = showStop && !details
        root.id = if (running) View.NO_ID else R.id.screen_panel
        stop.isVisible = showStop
        body.isVisible = details
        // Clear the old frame before moving it. A transparent window would pass Stop taps through.
        val shrinking = running && !wasRunning && root.isHardwareAccelerated && root.width > service.size
        root.minimumHeight = if (shrinking) root.height else 0
        if (shrinking) {
            stop.visibility = View.INVISIBLE
            root.viewTreeObserver.registerFrameCommitCallback {
                if (active && stop.isInvisible) place()
            }
            return
        }
        val bar = service.barFrame()
        val inset = minOf(ui.dp(8), service.area.width() / 4)
        position.width = when {
            running -> service.size
            showStop -> minOf(ui.dp(284), service.area.width())
            else -> bar.width()
        }
        val left = if (!showStop) bar.left - service.area.left else
            (service.anchorX + (service.size - position.width) / 2).coerceIn(0, service.area.width() - position.width)
        if (details) {
            // Inset the card without moving the stop target.
            val margins = body.layoutParams as LinearLayout.LayoutParams
            margins.leftMargin = (inset - left).coerceAtLeast(0)
            margins.rightMargin = (left + position.width + inset - service.area.width()).coerceAtLeast(0)
        }
        if (showStop) {
            stop.layoutParams = LinearLayout.LayoutParams(service.size, service.size).apply {
                gravity = service.horizontalGravity
                leftMargin = service.anchorX - left
            }
        }
        root.measure(View.MeasureSpec.makeMeasureSpec(position.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(availableHeight, View.MeasureSpec.AT_MOST))
        val offset = if (above && !speaking) service.size - root.measuredHeight else 0
        val input = service.composerBounds
        val safeTop = if (input != null && (followUpWindow != null || showStop && !running)) input.bottom - service.area.top + ui.dp(6) else 0
        val top = maxOf(service.anchorY + offset, safeTop).coerceIn(0, availableHeight - root.measuredHeight)
        position.x = service.area.left + left
        position.y = service.area.top + top
        service.leaveVisible(listOf(Rect(position.x, position.y,
            position.x + position.width, position.y + root.measuredHeight)))
        if (active) manager.updateViewLayout(root, position)
    }

    fun show(initialGoal: String? = null, listenNow: Boolean = false, resumeAt: SelectionSource? = null,
        optionsNow: Boolean = false) {
        followUpWindow = resumeAt
        if (optionsNow) whenReady = ::toggleOptions
        else if (initialGoal != null || listenNow || resumeAt != null) whenReady = {
            if (resumeAt != null) {
                if (inspectionForFollowUp && runner.observationSource == resumeAt) listen(resumeAt) else service.showHandle()
            } else if (listenNow) listen() else {
                writing = true
                input.setText(initialGoal)
                writing = false
                run(false)
            }
        }
        with(ui) {
            val hide = button(R.string.screen_hide, R.id.screen_hide).apply {
                setOnClickListener { service.hide() }
            }
            if (above) root.line(body, 0)
            root.line(entry, 0)
            root.line(voicePill, 0)
            root.addView(stop, service.size, service.size)
            if (!above) root.line(body, 0)
            val content = column()
            body.addView(content, MATCH_PARENT, WRAP_CONTENT)
            content.line(status, 0)
            content.line(review, 0)
            content.line(options, 0)
            options.setPadding(dp(8), dp(6), dp(8), dp(8))
            options.line(quick, 0)
            options.line(option(R.string.live_sessions, R.string.live_sessions_detail, R.drawable.model_device,
                R.drawable.model_next, R.id.live_sessions).apply {
                setOnClickListener { openConversation(live = true) }
            }, 4)
            if (model != null) {
                useAgent.text = service.getString(R.string.agent_use_named, model.config.model)
                options.line(useAgent, 0)
                options.line(attachment, 0)
                fun reflectMode() {
                    updateAttachment()
                    input.setHint(when {
                        !useAgent.isChecked -> R.string.screen_hint
                        attachment.isChecked -> R.string.agent_included
                        service.agentScreenAccess -> R.string.agent_goal
                        else -> R.string.agent_goal_only
                    })
                    guidance.isVisible = !useAgent.isChecked
                    if (useAgent.isChecked) share.isChecked = false
                }
                attachment.setOnCheckedChangeListener { _, _ -> reflectMode() }
                useAgent.setOnCheckedChangeListener { _, _ ->
                    if (!useAgent.isChecked) endFeed()
                    reflectMode()
                    place()
                }
                reflectMode()
            }
            options.line(guidance, 0)
            // The one-shot planner accepts text requests only.
            if (model != null && !model.config.isRealtime) {
                val description = model.description(service)
                guidance.line(label(size = 14).apply {
                    text = service.getString(R.string.screen_model_intro, description, model.quote(service))
                }, 4)
                guidance.line(share, 2)
                ask.text = service.getString(R.string.model_ask_named, model.config.model)
                ask.maxLines = 2
                ask.ellipsize = android.text.TextUtils.TruncateAt.END
                guidance.line(ask, 0)
            }
            options.line(app, 4)
            options.row(inspect, hide, stack = config.fontScale > 1.6f)
            guidance.line(label(R.string.screen_help, 14), 4)
            options.line(labels, 2)
        }
        options.visibility = View.GONE
        status.visibility = View.GONE
        review.visibility = View.GONE
        labels.visibility = View.GONE
        entry.options = ::toggleOptions
        voicePill.cancel = { stopVoice() }
        voicePill.type = {
            stopVoice()
            keyboard(true)
        }
        voicePill.options = { toggleOptions() }
        voicePill.resized = { place() }
        entry.submit.setOnClickListener { run(false) }
        ask.setOnClickListener { run(true) }
        review.setOnClickListener { runner.confirm() }
        entry.speak.setOnClickListener { if (voicePill.isVisible) stopVoice() else listen() }
        inspect.setOnClickListener {
            service.endVoiceFollowUp()
            cancelRecognizer()
            keyboard(false)
            if (labels.isVisible) {
                share.isChecked = false
                showList(false)
            } else runner.inspect()
        }
        share.setOnCheckedChangeListener { _, checked ->
            if (checked) runner.inspect() else showList(false)
        }
        input.setOnFocusChangeListener { _, focused ->
            if (active && focused && entry.isShown) keyboard(true)
        }
        input.setOnClickListener { keyboard(true) }
        input.onEditorSubmit(EditorInfo.IME_ACTION_GO) { run(false) }
        input.setOnKeyListener { _, key, event ->
            if (key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                keyboard(false)
                true
            } else false
        }
        input.onEdit {
            entry.refresh()
            if (!writing && ready) {
                if (voicePill.isVisible) stopVoice()
                runner.cancel()
                service.clearCursor()
                share.isChecked = false
                previewedSearch = null
                val target = if (useAgent.isChecked) null
                    else (parseCommand(input.text.toString()) as? Command.Launch)?.destination
                val preview = target?.searchPreview()
                if (preview != null || status.isVisible) done(preview.orEmpty(), false)
                if (preview != null) {
                    // Only a displayed preview can turn Run into approval.
                    status.doOnPreDraw {
                        if (input.isShown && showsPreview(preview)) previewedSearch = target
                    }
                }
            }
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val ime = WindowInsets.Type.ime()
            val visible = insets.isVisible(ime)
            if (active && editing && keyboardShown && !visible) keyboard(false)
            keyboardShown = editing && visible
            if (active && keyboardShown && insets.getInsets(ime).bottom > 0) fitAboveKeyboard()
            insets
        }
        entry.speak.isEnabled = false
        input.isEnabled = false
        place()
        manager.addView(root, position)
        active = true
        // Establish the session here. No screen or words leave the panel until mic or submit.
        if (service.agentLive && model != null && model === ModelSession.current && model.config.isValid) {
            warm = model.connectRealtime()
        } else if (model != null && model === ModelSession.current && service.quickNavigation &&
            service.agentScreenAccess && !service.classicPlanner && !service.earlyPlanning) {
            // Prepare local candidates while the user speaks. Launch still resolves the component again.
            service.requests.execute {
                val apps = service.agentDirectory().entries()
                main.post {
                    if (active && apps.isNotEmpty() && model === ModelSession.current) launchers = apps
                }
            }
        }
        main.postDelayed(collapse, 120_000)
        runner.start(resumeAt?.takeIf { service.checkingVoiceDestination })
    }

    fun uses(session: ModelSession) = model === session

    private fun openConversation(live: Boolean = false) {
        if (!active || !entry.isShown || !input.text.isNullOrEmpty()) return
        service.openConversation(live)
    }

    fun windowProtected(source: SelectionSource) {
        if (!active || runner.observationSource != source) return
        service.showHandle()
        Toast.makeText(service, R.string.agent_private, Toast.LENGTH_SHORT).show()
    }

    fun checkWindow() {
        if (!active || runner.windowId == null || main.hasCallbacks(verifyWindow)) return
        main.postDelayed(verifyWindow, 100)
    }

    fun contentChanged(id: Int, edited: Boolean) {
        val live = feed ?: return
        if (id != runner.windowId) return
        if (edited) lostFocus() else live.changed(id)
    }

    private fun lostFocus() {
        service.endVoiceFollowUp()
        followUpWindow = null
        endFeed()
        cancelRecognizer()
        voicePill.reset()
        done(service.getString(R.string.agent_focus), true)
    }

    private fun endFeed(goal: String? = null): ListeningState? {
        val idle = warm
        warm = null
        val live = feed
        feed = null
        val submit = goal != null && model != null && model === ModelSession.current &&
            validAgentGoal(goal) && !wantsEmailDraft(goal)
        if (live == null) {
            if (idle != null && idle.available && submit && service.agentLive) return ListeningState(idle)
            idle?.close()
            return null
        }
        val next = live.finish(if (submit) goal else null)
        if (next == null) service.watchContent(false)
        return next
    }

    fun annotate(request: GuideAnnotation, target: ControlTarget?, screen: ControlScreen): Boolean {
        val area = service.area
        val safe = Rect(0, 0, area.width(), area.height()).apply { inset(ui.dp(5), ui.dp(5)) }
        fun local(item: ControlTarget) = Rect(item.left, item.top, item.right, item.bottom).apply {
            offset(-area.left, -area.top)
        }
        val position = IntArray(2)
        stop.getLocationOnScreen(position)
        val controls = Rect(0, 0, stop.width, stop.height).apply {
            offset(position[0] - area.left, position[1] - area.top)
        }
        val occupied = screen.targets.filterNot { it.scrollable && !it.clickable && !it.editor }.map(::local)
        val layer = ScreenArtwork(service)
        if (!layer.render(request, target?.let(::local), safe, occupied, controls)) return false
        val params = service.layout(area.width()).apply {
            height = area.height()
            flags = flags or LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try {
            manager.addView(layer, params)
        } catch (_: RuntimeException) {
            layer.clear()
            return false
        }
        artwork = layer
        stop.stateDescription = service.getString(R.string.guide_annotation)
        main.postDelayed(collapse, 12_000)
        return true
    }

    fun close() {
        active = false
        launchers = null
        endFeed()
        main.removeCallbacksAndMessages(null)
        runner.cancel()
        artwork?.let {
            it.clear()
            if (it.parent != null) manager.removeViewImmediate(it)
        }
        artwork = null
        cancelRecognizer()
        voicePill.reset()
        service.clearCursor()
        if (root.parent != null) {
            keyboard(false)
            manager.removeViewImmediate(root)
        }
    }

    // Move the prompt once, with a small gap above the keyboard.
    private fun fitAboveKeyboard() {
        val metrics = manager.currentWindowMetrics
        val top = metrics.bounds.bottom - metrics.windowInsets.getInsets(WindowInsets.Type.ime()).bottom
        val space = (top - service.area.top - ui.dp(8)).coerceAtLeast(service.size)
        val limit = minOf(space, service.area.height())
        if (availableHeight == limit) return
        availableHeight = limit
        root.post { if (active && keyboardShown) place() }
    }

    private fun keyboard(open: Boolean) {
        if (open && voicePill.isVisible) stopVoice()
        if (editing == open) {
            if (open) input.windowInsetsController?.show(WindowInsets.Type.ime())
            return
        }
        editing = open
        backCloses(open)
        val ime = service.getSystemService(InputMethodManager::class.java)
        if (open) {
            service.endVoiceFollowUp()
            cancelRecognizer()
            position.flags = position.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            manager.updateViewLayout(root, position)
            input.requestFocus()
            if (input.hasWindowFocus()) input.windowInsetsController?.show(WindowInsets.Type.ime())
        } else {
            ime.hideSoftInputFromWindow(input.windowToken, 0)
            root.requestFocus()
            keyboardShown = false
            availableHeight = service.area.height()
            position.flags = position.flags or LayoutParams.FLAG_NOT_FOCUSABLE
            if (active) place()
        }
    }

    // Android 16 sends Back here instead of KEYCODE_BACK.
    private fun backCloses(open: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        val dispatcher = root.findOnBackInvokedDispatcher() ?: return
        (closeOnBack as? OnBackInvokedCallback)?.let(dispatcher::unregisterOnBackInvokedCallback)
        closeOnBack = if (open) OnBackInvokedCallback { keyboard(false) }.also {
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, it)
        } else null
    }

    private fun toggleOptions() {
        if (!ready) return
        keyboard(false)
        if (voicePill.isVisible) stopVoice()
        val open = !options.isVisible
        options.isVisible = open
        if (!open) share.isChecked = false
        place()
    }

    private fun cancelRecognizer() {
        voiceGeneration++
        voice.cancel()
    }

    private fun stopVoice() {
        service.endVoiceFollowUp()
        followUpWindow = null
        if (!active) return
        endFeed()
        cancelRecognizer()
        voicePill.reset()
        done("", false)
    }

    private fun listen(resumeAt: SelectionSource? = null) {
        if (!ready || !active) return
        if (resumeAt != null && (model == null || !useAgent.isChecked || !service.canResumeVoice(model, resumeAt))) {
            service.showHandle()
            return
        }
        previewedSearch = null
        if (service.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            service.endVoiceFollowUp()
            return done(service.getString(pipMicrophoneOffMessage(voice)), false)
        }
        keyboard(false)
        service.clearCursor()
        share.isChecked = false
        attachment.isChecked = false
        options.visibility = View.GONE
        entry.isVisible = service.composerBounds == null
        voice.language = VoicePreference.language
        val window = runner.windowId
        val followUpRequested = model != null && !model.config.isRealtime &&
            useAgent.isChecked && service.followUpVoiceEnabled
        val initialVoiceWindow = if (resumeAt == null && followUpRequested && inspectionForFollowUp) {
            runner.observationSource?.takeIf { service.voiceWindowMatches(it) }
        } else null
        val followUp = resumeAt != null || (initialVoiceWindow != null && model != null &&
            service.startVoiceFollowUp(model, voice, initialVoiceWindow))
        followUpWindow = if (followUp) resumeAt ?: initialVoiceWindow else null
        // If a standard follow-up cannot be armed, a one-shot request must still wait for final speech.
        if (!followUp && !followUpRequested && model != null && model === ModelSession.current && useAgent.isChecked &&
            (service.agentLive || service.earlyPlanning) &&
            window != null && model.config.isValid) {
            val channel = if (service.agentLive) warm?.takeIf { it.available } ?: model.connectRealtime() else null
            warm = null
            feed = LiveFeed(service, model, channel, ::lostFocus)
            if (agentStrip == null) agentStrip = AgentStrip(service, manager)
        }
        val listening = when {
            followUp -> service.getString(R.string.pip_follow_up_listening)
            feed == null -> null
            feed?.channel == null -> service.getString(R.string.pip_preparing_voice)
            else -> service.getString(R.string.agent_live_listening)
        }
        val streaming = feed?.channel != null
        fun liveLabel(id: Int) = service.getString(R.string.agent_live_active, service.getString(id))
        val starting = when {
            followUp -> service.getString(R.string.pip_follow_up_starting)
            streaming -> liveLabel(R.string.pill_starting)
            else -> null
        }
        voicePill.begin(listening, starting, if (streaming) liveLabel(R.string.pill_finishing) else null)
        val generation = ++voiceGeneration
        fun recognize() {
            if (!active || generation != voiceGeneration || !voicePill.isShown) return
            if (followUp && followUpWindow?.let { model != null && service.canResumeVoice(model, it) } != true) {
                service.showHandle()
                return
            }
            if (feed != null && window != null) {
                service.watchContent(true)
                feed?.listen(window)
            }
            voice.start(voicePill, { partial ->
                // A partial "Stop" can still become "Stop the stopwatch".
                if (feed != null && (isVoiceFollowUpStop(partial) || wantsEmailDraft(partial))) {
                    endFeed()
                    voicePill.endLive()
                }
                feed?.speech(partial)
                if (feed?.channel == null) voicePill.partial(partial)
                else voicePill.partial(partial, service.getString(R.string.agent_live_active, "").trimEnd())
            }, { final ->
                run(false, final, fromVoiceFollowUp = followUp)
            }, { message ->
                service.endVoiceFollowUp()
                followUpWindow = null
                endFeed()
                voicePill.reset()
                done(message, false)
            })
        }
        voicePill.afterStopIsVisible(::recognize) {
            if (active && generation == voiceGeneration) stopVoice()
        }
    }

    private fun String.typedGoal(): String? {
        val goal = replace("\r\n", " ").replace('\n', ' ')
        // Check controls before trimming. AgentRun checks the length and privacy of the submitted goal.
        if (!goal.isVisibleValue(goal.length)) return null
        if ('\n' in this && controlLiteral.findAll(this).any { '\n' in it.value }) return null
        return goal
    }

    private fun run(withModel: Boolean, spoken: String? = null, fromVoiceFollowUp: Boolean = false) {
        if (voice.isListening || (spoken == null && voicePill.isVisible)) return stopVoice()
        if (!fromVoiceFollowUp) service.endVoiceFollowUp()
        if (fromVoiceFollowUp && followUpWindow?.let { model != null && service.canResumeVoice(model, it) } != true) {
            service.showHandle()
            return
        }
        if (!ready || spoken == null && input.text.hasAmbiguousFormatting()) {
            attachment.isChecked = false
            service.endVoiceFollowUp()
            voicePill.reset()
            endFeed()
            done(service.getString(R.string.screen_no_match), !ready)
            return
        }
        val text = spoken ?: input.text.toString()
        if (spoken != null && isVoiceFollowUpStop(text)) {
            service.showHandle()
            return
        }
        if (!withModel && model != null && useAgent.isChecked && parseCommand(text) != Command.Stop) {
            val window = runner.windowId
            val goal = spoken ?: text.typedGoal()
            val include = spoken == null && attachment.isChecked
            attachment.isChecked = false
            val attached = runner.observationSource.takeIf { include && model.access == access && service.agentScreenAccess }
            if (include && attached == null) return lostFocus()
            val stream = endFeed(goal)
            if (goal == null) return done(service.getString(R.string.model_refused), false)
            if (window == null || ModelSession.current !== model || !service.beginAgent(
                    goal, model, window, stream, previous = previous, voiceSource = followUpWindow.takeIf { fromVoiceFollowUp },
                    attached = attached, spoken = spoken != null
                )) {
                stream?.cancel()
                service.endVoiceFollowUp()
                service.watchContent(false)
                if (active) {
                    voicePill.reset()
                    done(service.getString(R.string.model_cancelled), true)
                }
            }
            return
        }
        service.endVoiceFollowUp()
        if (spoken != null) {
            voicePill.reset()
            writing = true
            input.setText(spoken)
            writing = false
        }
        service.clearCursor()
        keyboard(false)
        endFeed()
        val include = share.isChecked
        share.isChecked = false
        runner.run(input.text.toString(), quick.isChecked && service.quickNavigation, if (withModel) model else null, include)
    }

    private fun updateAttachment() {
        attachment.isVisible = canAttach && useAgent.isChecked && service.agentScreenAccess &&
            model != null && model.access == access && !service.agentLive
        if (!attachment.isVisible) attachment.isChecked = false
    }

    fun showScreen(screen: ControlScreen?, canLaunch: Boolean, observation: ControlScreen? = screen) {
        inspectionForFollowUp = observation != null && !observation.requiresPerson()
        canAttach = inspectionForFollowUp && canLaunch
        updateAttachment()
        ready = true
        canAsk = model != null && !model.config.isRealtime && (screen != null || canLaunch)
        input.isEnabled = true
        entry.speak.isEnabled = true
        if (screen != null) {
            changed(screen)
        } else {
            app.setText(when {
                attachment.isVisible -> R.string.agent_filtered_screen
                canLaunch -> R.string.screen_launch_only
                else -> R.string.screen_local_only
            })
            inspect.visibility = View.GONE
            if (!canLaunch) quick.visibility = View.GONE
            guidance.visibility = View.GONE
        }
        done("", false)
        val action = whenReady
        whenReady = null
        action?.invoke()
    }

    fun changed(screen: ControlScreen, clearNumber: Boolean = false) {
        if (clearNumber) {
            writing = true
            input.text.clear()
            writing = false
        }
        app.text = service.getString(R.string.screen_header, screen.packageName,
            screen.numberedTargets.size)
        labels.text = ""
        showList(false)
    }

    private fun showList(show: Boolean) {
        if (!show) inspection = null
        labels.isVisible = show
        inspect.setText(if (show) R.string.screen_hide_labels else R.string.screen_labels)
    }

    fun showLabels(screen: ControlScreen) {
        inspection = screen.takeUnless { share.isChecked }
        labels.text = if (share.isChecked) {
            val names = screen.shareableLabels()
            if (names.isEmpty()) service.getString(R.string.screen_empty)
            else service.getString(R.string.screen_names, names.joinToString(" · "))
        } else {
            screen.numberedTargets.mapIndexed { index, target ->
                val role = when {
                    target.editor -> R.string.screen_role_field
                    target.draggable -> R.string.screen_role_drag
                    target.checked != null -> R.string.screen_role_toggle
                    target.clickable -> R.string.screen_role_button
                    target.longClickable -> R.string.screen_role_hold
                    target.scrollable -> R.string.screen_role_scroll
                    else -> R.string.screen_role_text
                }
                service.getString(R.string.screen_entry, (index + 1).toString(), service.getString(role), target.label)
            }.joinToString("\n").ifEmpty { service.getString(R.string.screen_no_labels) }
        }
        done(if (share.isChecked) "" else service.getString(R.string.screen_number_help), false)
        options.visibility = View.VISIBLE
        showList(true)
        place()
    }

    fun working(message: String) {
        entry.visibility = View.GONE
        options.visibility = View.GONE
        review.visibility = View.GONE
        status.text = message
        status.visibility = View.GONE
        stop.stateDescription = message
        // Resize the same touch window so a fast Stop cannot hit the app underneath.
        place()
        body.scrollTo(0, 0)
    }

    fun previewed(task: PhoneTask) = input.isShown && previewedSearch == task &&
        task.searchPreview()?.let(::showsPreview) == true

    fun showsPreview(message: String) = status.text == message && status.fullyReadable()

    fun previewSearch(message: String, ready: () -> Unit) {
        review(message, confirm = false)
        status.doOnPreDraw { status.post(ready) }
    }

    fun review(message: String, confirm: Boolean = true) {
        working(message)
        status.visibility = View.VISIBLE
        if (confirm) review.visibility = View.VISIBLE
        place()
    }

    fun done(message: String, clear: Boolean) {
        clicking = false
        if (clear) {
            ready = false
            showList(false)
            options.visibility = View.GONE
            service.clearCursor()
            app.setText(R.string.screen_title)
        }
        status.text = message
        status.isVisible = message.isNotEmpty()
        review.visibility = View.GONE
        entry.isVisible = ready
        place()
        body.scrollTo(0, 0)
        if (clear) main.postDelayed(collapse, 4500)
    }

    fun completed(message: String, receipt: Boolean) {
        stop.stateDescription = message
        if (receipt) {
            done(message, true)
        } else {
            main.postDelayed(collapse, 550)
        }
    }

    private fun PhoneTask.searchPreview(): String? = when (this) {
        is WebSearch -> service.getString(R.string.web_search, site.label, query)
        is MapSearch -> service.getString(R.string.web_search, Destination.MAPS.displayName(service), place)
        else -> null
    }

    fun describeLaunch(step: Open) = step.destination.searchPreview()
        ?: service.getString(R.string.step_open, step.destination.displayName(service))

    fun describe(step: ControlStep, screen: ControlScreen): String = with(service) {
        when (step) {
            is Tap -> getString(if (step.hold) R.string.step_hold else R.string.step_tap, step.label)
            is Numbered -> {
                val label = screen.resolve(step)?.label.orEmpty()
                val action = getString(if (step.point) R.string.step_point else R.string.step_tap, label)
                getString(R.string.screen_target, action, "#${step.number}")
            }
            is TapAt -> {
                val description = getString(R.string.step_xy, step.x, step.y)
                val label = screen.resolve(step)?.label
                if (label == null) description else getString(R.string.screen_target, description, label)
            }
            is Drag -> getString(R.string.step_drag, step.source, step.destination)
            is Type -> getString(R.string.step_type, step.text, step.label ?: screen.resolve(step)?.label.orEmpty())
            is Point -> getString(R.string.step_point, step.label)
            is ReadSelection -> getString(R.string.step_read_selection, step.label)
            is ReadRow -> getString(if (step.durationOnly) R.string.step_duration else R.string.step_read_row, step.label)
            is ScrollUntil -> getString(R.string.step_seek, describe(Scroll(step.direction), screen), step.label)
            is Search -> getString(R.string.step_search_app, step.text)
            is WaitFor -> getString(R.string.step_wait, step.label)
            is Open -> describeLaunch(step)
            is Scroll -> getString(step.direction.label)
            Back -> getString(R.string.step_back)
            Home -> getString(R.string.step_home)
            Recents -> getString(R.string.step_recents)
            Inspect -> getString(R.string.screen_read)
            Stop -> getString(R.string.stop)
        }
    }
}

internal val ScrollDirection.label get() = when (this) {
    ScrollDirection.UP -> R.string.step_up
    ScrollDirection.DOWN -> R.string.step_down
    ScrollDirection.LEFT -> R.string.step_left
    ScrollDirection.RIGHT -> R.string.step_right
}

internal fun pipMicrophoneOffMessage(voice: LocalVoice) =
    if (voice.isAvailable()) R.string.pip_mic_setup else R.string.voice_error_engine
