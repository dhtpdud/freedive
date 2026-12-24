package dev.freedive

import android.content.Context
import android.content.Intent

internal class PipDestination(val app: LaunchableApp, val handler: AgentLaunch? = null) {
    // Never fall back to the launcher if the chosen Android handler changed.
    fun checkedIntent(context: Context): Intent? = if (handler == null) {
        context.agentDirectory().checkedIntent(app)
    } else handler.checkedIntent(context)
}

internal class PipDirectory(
    val apps: List<LaunchableApp>, goal: String, private val context: Context
) {
    val labels: Set<String>
    private val quotedData: Boolean
    private val roles: List<AndroidHandler>
    private val routes: Map<AndroidHandler, PipDestination>
    val destinations: Map<String, String>

    init {
        fun names(text: String): Set<String> {
            // A launcher can have the same name as the operation at the start of a request.
            val rest = text.withoutSearchVerb()
            val operation = text.removeSuffix(rest).trimEnd().substringAfterLast(' ')
            return apps.mapNotNullTo(linkedSetOf()) { app ->
                app.label.takeIf { name ->
                    text.mentionsSpokenName(name) ||
                        text.supplies(name) && (rest.isBlank() || !operation.equals(name, true) || rest.supplies(name))
                }
            }
        }
        // A quoted title can itself be an installed app.
        val outside = controlLiteral.replace(goal, " ")
        val named = names(outside)
        val handlers = AndroidHandler.entries.filter { it.isNamedIn(outside) }
        quotedData = outside != goal && (named.isNotEmpty() || handlers.isNotEmpty())
        val request = if (quotedData) outside else goal
        labels = if (request == outside) named else names(request)
        roles = if (request == outside) handlers else AndroidHandler.entries.filter { it.isNamedIn(request) }

        // A role inside a longer app title does not authorize a second destination.
        val otherWords = labels.sortedByDescending { it.length }.fold(request) { text, title ->
            text.replace(title, " ", ignoreCase = true)
        }
        routes = buildMap {
            for (role in roles) {
                val launch = try {
                    context.defaultLaunch(role, apps, "")
                } catch (_: RuntimeException) {
                    null
                } ?: continue
                val app = launch.app ?: continue
                if (context.isSettingsName(app.label) || privateControl(app.label)) continue
                if (labels.any { it != app.label && role.isNamedIn(it) } && !role.isNamedIn(otherWords)) continue
                // A category alone can disagree with the user's chosen default.
                if ((role == AndroidHandler.BROWSER || role == AndroidHandler.MESSAGING) &&
                    !launch.usesLauncher(app)) continue
                put(role, PipDestination(app, launch))
            }
        }
        destinations = routes.entries.associate { (role, target) -> role.tool to target.app.label }
    }

    fun resolve(name: String, returning: ReturnPlace?, dispatched: Boolean): PipDestination {
        val app = apps.uniqueApp(name)
        if (app == null && apps.count { it.label.equals(name, true) } > 1)
            throw PipStop(R.string.pip_duplicate_app)
        if (app != null && (context.isSettingsName(app.label) || privateControl(app.label)))
            throw PipStop(R.string.agent_settings_private)
        if (returning != null) {
            if (app == null || app != returning.app || app.packageName != returning.source.packageName ||
                !app.label.safeActionLabel()) throw PipStop(R.string.agent_missing)
            return PipDestination(app)
        }
        if (app != null && app.label in labels) return PipDestination(app)
        routes.entries.singleOrNull { it.key.tool.equals(name, true) }?.let { return it.value }
        val matching = routes.values.filter { it.app == app }
        if (matching.size > 1)
            throw PipRetry("Several requested Android destinations use this app. Specify the role.", R.string.agent_ambiguous)
        matching.singleOrNull()?.let { return it }
        if (app == null)
            throw PipRetry("No unique launcher or default with that name. Use a listed destination or inspect the launcher.",
                R.string.agent_missing)
        if (labels.isNotEmpty() || roles.isNotEmpty() || quotedData || dispatched)
            throw PipRetry("Stay with the app or system role named by the user. Do not switch destinations.",
                R.string.agent_outside_goal)
        return PipDestination(app)
    }
}
