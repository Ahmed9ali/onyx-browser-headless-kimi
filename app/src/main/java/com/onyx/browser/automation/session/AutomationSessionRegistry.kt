package com.onyx.browser.automation.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The list the dashboard observes: one [AutomationSessionState] and one [AutomationSessionLogger] per session id.
 * There is no global "current status": every update names its session.
 */
class AutomationSessionRegistry {
    private val _sessions = MutableStateFlow<List<AutomationSessionState>>(emptyList())
    val sessions: StateFlow<List<AutomationSessionState>> = _sessions.asStateFlow()
    private val loggers = HashMap<String, AutomationSessionLogger>()

    @Synchronized
    fun add(state: AutomationSessionState): AutomationSessionLogger {
        _sessions.value = _sessions.value.filter { it.sessionId != state.sessionId } + state
        return loggers.getOrPut(state.sessionId) { AutomationSessionLogger() }
    }

    @Synchronized
    fun update(sessionId: String, change: (AutomationSessionState) -> AutomationSessionState) {
        _sessions.value = _sessions.value.map { if (it.sessionId == sessionId) change(it) else it }
    }

    @Synchronized fun logger(sessionId: String): AutomationSessionLogger? = loggers[sessionId]

    /** Removes a FINISHED session (and its log) from the dashboard. A running or queued one is left alone. */
    @Synchronized
    fun remove(sessionId: String): Boolean {
        val s = _sessions.value.firstOrNull { it.sessionId == sessionId } ?: return false
        if (!s.isFinished) return false
        _sessions.value = _sessions.value.filter { it.sessionId != sessionId }
        loggers.remove(sessionId)
        return true
    }
}
