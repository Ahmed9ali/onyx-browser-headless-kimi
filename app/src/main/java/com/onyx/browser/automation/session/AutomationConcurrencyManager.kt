package com.onyx.browser.automation.session

/**
 * Decides how many scripts may run at once and queues the rest. Pure Kotlin: memory and CPU are read through [probe],
 * so the rule can be unit tested and the Android side only supplies the numbers (ActivityManager.MemoryInfo, cores).
 *
 * A session that is not admitted is QUEUED, never started "anyway". When a session ends, [release] hands back the id of the
 * next queued session (if the limit allows it) for the caller to start.
 */
class AutomationConcurrencyManager(
    private val probe: () -> Resources,
    userLimit: Int = DEFAULT_LIMIT,
) {
    data class Resources(val availableMemoryMb: Long, val lowMemory: Boolean, val lowRamDevice: Boolean, val cpuCores: Int)

    sealed class Admission {
        object Start : Admission()
        data class Queued(val position: Int) : Admission()
    }

    private val running = LinkedHashSet<String>()
    private val queue = ArrayDeque<String>()
    @Volatile var userLimit: Int = userLimit.coerceIn(1, HARD_MAX)
        set(value) { field = value.coerceIn(1, HARD_MAX) }

    /** The number of scripts that may run now: the user's limit, lowered by what the device can carry. Never below 1. */
    fun safeLimit(): Int {
        val r = probe()
        if (r.lowMemory || r.lowRamDevice) return 1
        val byMemory = (r.availableMemoryMb / MB_PER_SESSION).toInt()
        val byCpu = (r.cpuCores / 2).coerceAtLeast(1)
        return minOf(userLimit, byMemory, byCpu).coerceAtLeast(1)
    }

    @Synchronized
    fun request(sessionId: String): Admission {
        if (sessionId in running) return Admission.Start
        val pos = queue.indexOf(sessionId)
        if (pos >= 0) return Admission.Queued(pos + 1)
        return if (running.size < safeLimit() && queue.isEmpty()) {
            running.add(sessionId); Admission.Start
        } else {
            queue.addLast(sessionId); Admission.Queued(queue.size)
        }
    }

    /** Called when a session completed, failed or was stopped (also for a queued one: it is simply dropped). Returns the next session to start. */
    @Synchronized
    fun release(sessionId: String): String? {
        queue.remove(sessionId)
        running.remove(sessionId)
        if (queue.isNotEmpty() && running.size < safeLimit()) {
            val next = queue.removeFirst()
            running.add(next)
            return next
        }
        return null
    }

    /** After the limit was raised: starts queued sessions that now fit. Returns the next one to start, or null. */
    @Synchronized
    fun promote(): String? {
        if (queue.isNotEmpty() && running.size < safeLimit()) {
            val next = queue.removeFirst()
            running.add(next)
            return next
        }
        return null
    }

    @Synchronized fun runningCount(): Int = running.size
    @Synchronized fun queuedCount(): Int = queue.size

    companion object {
        const val DEFAULT_LIMIT = 2
        const val HARD_MAX = 4
        /** A WebView with a typical page needs roughly this much; the number is deliberately conservative. */
        const val MB_PER_SESSION = 300L
    }
}
