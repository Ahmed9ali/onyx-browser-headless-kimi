package com.onyx.browser.automation.headless

import com.onyx.browser.automation.RecordedStep

data class HeadlessRunConfig(
    /** Logical size of the offscreen WebView in px. CSS viewport matches this. */
    val widthPx: Int = 540,
    val heightPx: Int = 960,
    val pageTimeoutMs: Long = 30_000L,
    val stepTimeoutMs: Long = 90_000L,
    val stepRetryCount: Int = 1,
    val blockImages: Boolean = true,
    val blockMedia: Boolean = true,
    val blockFonts: Boolean = true,
    val desktopUa: Boolean = false,
    /** Headless cannot solve captchas. Auto-continue after this wait, or fail the run. */
    val captchaWaitMs: Long = 20_000L,
    val autoContinueAfterCaptchaWait: Boolean = true,
    /** Save/restore the global cookie jar around the run. Manager serializes these. */
    val isolateCookies: Boolean = false,
    /** Human-ish delay between steps (ms). 0 = fastest. */
    val stepDelayMs: Long = 0L,
)

data class HeadlessStepResult(
    val stepIndex: Int,
    val kind: String,
    val ok: Boolean,
    val status: String,
    val payloadJson: String = "{}",
    val durationMs: Long = 0L,
)

data class HeadlessRunResult(
    val scriptName: String,
    val ok: Boolean,
    val status: String,
    val steps: List<HeadlessStepResult>,
    /** Merged extracted payloads from Extract*/EvalJs steps, keyed by step index. */
    val extractedJson: String,
    val startedAt: Long,
    val finishedAt: Long,
)

/** Data provider for Field steps: dataKey -> value, then fieldType -> value. */
typealias FieldData = Map<String, String>

data class HeadlessRunRequest(
    val scriptName: String,
    val steps: List<RecordedStep>,
    val startUrl: String,
    val data: FieldData = emptyMap(),
    val config: HeadlessRunConfig = HeadlessRunConfig(),
)
