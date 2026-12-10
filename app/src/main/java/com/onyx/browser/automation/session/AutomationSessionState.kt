package com.onyx.browser.automation.session

enum class SessionStatus { QUEUED, RUNNING, PAUSED, COMPLETED, FAILED, STOPPED }

/** Everything the dashboard shows about ONE run. Immutable: a session's state is replaced, never shared and mutated. */
data class AutomationSessionState(
    val sessionId: String,
    val scriptId: String,
    val scriptName: String,
    val headless: Boolean,
    val status: SessionStatus = SessionStatus.QUEUED,
    val currentUrl: String = "",
    val currentStep: Int = 0,
    val totalSteps: Int = 0,
    val completedSteps: Int = 0,
    val currentOperation: String = "",
    val queuedAtMillis: Long = System.currentTimeMillis(),
    val startedAtMillis: Long = 0L,
    val finishedAtMillis: Long = 0L,
    val error: String = "",
    val emailProvider: String = "",
    /** Repeat runs of the script: how many are done / planned. */
    val cyclesDone: Int = 0,
    val cyclesTotal: Int = 1,
) {
    val remainingSteps: Int get() = (totalSteps - completedSteps).coerceAtLeast(0)
    val progressPercent: Int get() = if (totalSteps <= 0) 0 else (completedSteps * 100 / totalSteps).coerceIn(0, 100)
    val isFinished: Boolean get() = status == SessionStatus.COMPLETED || status == SessionStatus.FAILED || status == SessionStatus.STOPPED
    fun durationMillis(now: Long = System.currentTimeMillis()): Long = when {
        startedAtMillis == 0L -> 0L
        finishedAtMillis != 0L -> finishedAtMillis - startedAtMillis
        else -> now - startedAtMillis
    }
}
