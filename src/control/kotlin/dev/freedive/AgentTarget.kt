package dev.freedive

import android.content.Context

// One binding for both the preview and the eventual dispatch.
internal data class AgentTarget(
    val item: AgentItem, val step: ControlStep, val decision: Decision, val exactLayout: Boolean = false
) {
    fun preview(context: Context, action: AgentAction, option: CheckedOption?) = when (step) {
        is ControlStep.Tap -> if (item.target.visualOnly) context.getString(R.string.agent_review_icon)
            else context.getString(when {
                step.hold -> R.string.step_hold
                option != null && item.target.checked != null ->
                    if (option.enabled) R.string.agent_enable else R.string.agent_disable
                item.target.dropdown -> R.string.agent_inspect_options
                else -> R.string.agent_tap
            }, item.label)
        is ControlStep.Type -> context.getString(
            if (action is AgentAction.Type && action.submit) R.string.agent_type_search else R.string.agent_type,
            step.text, item.label
        )
        is ControlStep.Scroll -> context.getString(step.direction.label)
        is ControlStep.Point -> if (item.target.visualOnly) context.getString(R.string.agent_point_icon)
            else context.getString(R.string.agent_point, item.label)
        else -> error("Unbound step")
    }
}

private fun ControlTarget.simpleControl(): Boolean {
    if (editor || checkable || selected || draggable || scrollable || caption != null ||
        node.navigationRole() || label.isDocumentName() || label.riskyControl()) return false
    if (hiddenEffect() || label.sensitiveAction()) return false
    val id = node.roleWords
    return !id.riskyControl() && !id.requestsChange() && (id.operation() == null || id.operation() == "play")
}

private fun ControlTarget.safeResult(): Boolean {
    if (!simpleControl()) return false
    // Structured media has a separately validated title and action.
    if (mediaDescription != null) return clickAction == null || clickAction.equals("play", true) ||
        clickAction.equals("play video", true)
    return !hasDetails && clickAction == null && !label.requestsChange() && label.operation() == null
}

private fun AgentScreen.simpleReference(target: ControlTarget, policy: Decision): Boolean {
    if (policy == Decision.DIRECT && !target.selected && !target.node.navigationRole() &&
        target.navigationOnly(source)) return true
    if (target.hasDetails || target.clickAction != null || target.selected ||
        target.editor || target.checkable || target.draggable || target.scrollable ||
        target.label.requestsChange() || target.node.roleWords.requestsChange()) return false
    if (source.tabGroupContains(target)) return policy == Decision.DIRECT && !target.mayChangeState()
    return target.simpleControl() && target.playButton() &&
        source.targets.singleOrNull { it.clickable && it.operation() == "play" } == target
}

internal fun AgentScreen.bindTarget(
    action: AgentAction, goal: String, startingApp: String?, namedApps: List<String>,
    progress: AgentProgress, referenced: Boolean
): AgentTarget? {
    return when (action) {
        is AgentAction.Tap -> {
            val item = button(action.id) ?: return null
            if (item.target.visualOnly) {
                if (action.finishOnSelection || referenced || !progress.permitsIcon(this)) return null
                return AgentTarget(item, ControlStep.Tap(item.label), Decision.REVIEW, exactLayout = true)
            }
            val policy = item.tapDecision(goal, screen = source)
            val result = progress.resultDecision(this, item.target)
            val playback = item.target.operation() == "play" && progress.directPlayback(this, item.target)
            val order = progress.seekingResult && progress.directOrder(this, item.target)
            val decision = when {
                policy == Decision.MANUAL || policy == Decision.MISSING -> policy
                progress.keypad?.accepts(this, action) == true && item.target.simpleControl() &&
                    !item.target.hasDetails && item.target.clickAction == null -> Decision.DIRECT
                progress.proposedTransition(item.target) -> Decision.REVIEW
                result != null && item.target.safeResult() -> result
                // Only a verified position can turn an otherwise unknown row into a requested destination.
                result == Decision.DIRECT && !item.target.selected &&
                    item.target.navigationOnly(source, orderedResult = progress.openingItem) -> Decision.DIRECT
                referenced && progress.refersTo(this, item.target) && simpleReference(item.target, policy) -> Decision.DIRECT
                result != null || referenced -> Decision.REVIEW
                (playback || order) && item.target.simpleControl() && !item.target.hasDetails &&
                    item.target.clickAction == null -> Decision.DIRECT
                else -> policy
            }
            AgentTarget(item, ControlStep.Tap(item.label), decision,
                exactLayout = referenced || result != null || playback || order ||
                    item.target.clickAction != null || item.target.caption != null)
        }
        is AgentAction.Hold -> {
            val item = item(action.id) ?: return null
            AgentTarget(item, ControlStep.Tap(item.label, hold = true), item.tapDecision(goal, hold = true))
        }
        is AgentAction.Type -> {
            val item = item(action.id) ?: return null
            val decision = if (action.submit && !item.target.isSearchControl()) Decision.MANUAL
                else item.entryDecision(goal, action.text, app, source.packageName == startingApp,
                    action.submit, namedApps, progress)
            if ((decision == Decision.DIRECT || action.submit && decision == Decision.REVIEW) &&
                source.targets.singleOrNull {
                    it.editor && it.available && it.isSearchControl()
                } != item.target) return null
            AgentTarget(item, ControlStep.Type(item.label, action.text), decision)
        }
        is AgentAction.Scroll -> {
            val item = scrollItem(action) ?: return null
            val decision = if (action.direction in item.target.scrollActions) Decision.DIRECT else Decision.MISSING
            AgentTarget(item, ControlStep.Scroll(action.direction), decision)
        }
        is AgentAction.Point -> {
            val item = button(action.id) ?: return null
            AgentTarget(item, ControlStep.Point(item.label), Decision.DIRECT, exactLayout = item.target.visualOnly)
        }
        else -> null
    }
}
