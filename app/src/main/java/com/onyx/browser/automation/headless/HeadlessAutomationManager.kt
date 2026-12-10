package com.onyx.browser.automation.headless

import android.content.Context
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Entry point for parallel headless automation.
 *
 *   HeadlessAutomationManager.setConcurrency(4)
 *   val result = HeadlessAutomationManager.run(context, request) { step -> log(step) }
 *
 * Concurrency note: all app WebViews share one renderer JS thread, so raising
 * concurrency mainly overlaps network + page load; 3-6 is the sweet spot.
 */
object HeadlessAutomationManager {

    @Volatile private var sem = Semaphore(4)
    private val cookieWipeMutex = Mutex()

    @Synchronized
    fun setConcurrency(n: Int) {
        sem = Semaphore(n.coerceIn(1, 8))
    }

    suspend fun run(
        context: Context,
        request: HeadlessRunRequest,
        onProgress: (HeadlessStepResult) -> Unit = {},
    ): HeadlessRunResult {
        // CookieManager is process-global. Isolated runs are wiped before/after and
        // serialized so two isolated runs never trample each other's jar.
        return if (request.config.isolateCookies) {
            cookieWipeMutex.withLock {
                HeadlessRunner(context.applicationContext).run(request, onProgress)
            }
        } else {
            sem.withPermit {
                HeadlessRunner(context.applicationContext).run(request, onProgress)
            }
        }
    }

    /** Fire-and-forget many scripts; results arrive via onDone. */
    suspend fun runBatch(
        context: Context,
        requests: List<HeadlessRunRequest>,
        onProgress: (HeadlessRunRequest, HeadlessStepResult) -> Unit = { _, _ -> },
        onDone: (HeadlessRunResult) -> Unit,
    ) {
        kotlinx.coroutines.coroutineScope {
            requests.forEach { req ->
                launch {
                    val res = run(context, req) { step -> onProgress(req, step) }
                    onDone(res)
                }
            }
        }
    }
}
