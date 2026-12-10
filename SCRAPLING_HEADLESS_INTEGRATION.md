# Scrapling-style automation + headless parallel runs — integration notes

## What changed

1. `RecordedStep.kt` — new `StepKind`s: `ExtractText`, `ExtractAll`, `ExtractAttribute`,
   `EvalJs`, `WaitForSelector`, `WaitForText`, `ScrollTo`, `ScrollBottom`.
   Old recorded scripts still load (new enum values appended, JSON tolerant).
2. `AutomationBridge.kt` — 3 new optional callbacks: `onExtractionResult`, `onEvalResult`,
   `onStepResult` (old 5 callbacks unchanged).
3. `assets/automation/automation_actions_ext.js` — NEW. Implements the new kinds in-page
   (CSS + XPath, visibility filtering, per-item fields, timeouts).
4. `automation_executor.js` — `local()` now delegates unknown kinds to `__onyxExt` (1 line).
5. `AutomationEngine.kt` — `loadExecutor()` injects the ext right after the executor
   (covers top page + document-start frames); `ensureExecutor()` probes both globals;
   `execStep()` timeout raised to 90s for heavy extracts.
6. `automation/headless/` — NEW package: invisible offscreen WebViews running the SAME
   `RecordedStep` scripts, with retries, real-touch fallback, batch/parallel manager.

## Quick start (headless)

```kotlin
HeadlessAutomationManager.setConcurrency(4)
val result = HeadlessAutomationManager.run(context, HeadlessRunRequest(
    scriptName = "demo",
    steps = listOf(
        RecordedStep(sequenceIndex = 0, kind = StepKind.WaitForSelector,
                     cssSelector = ".item", waitMs = 10_000),
        RecordedStep(sequenceIndex = 1, kind = StepKind.ExtractAll,
                     cssSelector = ".item"),
    ),
    startUrl = "https://example.com",
    config = HeadlessRunConfig(blockImages = true, blockMedia = true),
)) { step -> Log.d("HL", "$step") }
val items = result.extractedJson
```

## Honest limits

- All WebViews share one renderer JS thread: "parallel" overlaps network/page loads;
  3-6 runners is the sweet spot.
- `CookieManager` is process-global. Use `HeadlessRunConfig(isolateCookies = true)` for
  account isolation — such runs are serialized and the jar is wiped before/after.
- `CaptchaWait` auto-continues after `captchaWaitMs` headlessly (set
  `autoContinueAfterCaptchaWait = false` to fail instead).
- Scrapling was used as a feature reference only; no Python code is included.
