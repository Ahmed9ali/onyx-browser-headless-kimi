# Android WebView Engineering Guide — Onyx Browser

This document provides a technical guide on Android WebView integration, architecture, security policies, navigation, and lifecycle management within Onyx Browser. It consolidates guidance from the official [Android WebView Guide](https://developer.android.com/develop/ui/views/layout/webapps/webview) adapted to the requirements of a standalone privacy browser.

---

## 1. Overview & WebView Fundamentals in Onyx

### 1.1 Full Browser vs. Embedded WebView
In simple utility apps, `WebView` typically displays static content (e.g., terms of service or help pages). In Onyx Browser, `BrowserWebView` functions as a full-fledged browser rendering engine:
- Manages multi-tab navigation, address bar coordination, tab switching, and window management.
- Coordinates between the Android presentation layer (Jetpack Compose screens/sheets + XML ViewBinding host in `MainActivity`) and the underlying Chromium Blink engine.
- Implements strict security boundaries, tracking protection, and isolated multi-profile sessions.

### 1.2 AndroidX WebKit Integration (`androidx.webkit:webkit`)
Onyx integrates the modern Jetpack WebKit library (`androidx.webkit:webkit:1.12.0+`):
- Provides feature-checked compat wrappers (`WebViewFeature.isFeatureSupported(...)`).
- Enables modern Chromium features across varied Android OS versions:
  - **Multi-Profile Partitioning**: `ProfileStore` and `WebViewCompat.setProfile` for true incognito isolation.
  - **Document-Start Script Injection**: `WebViewCompat.addDocumentStartJavaScript` to inject polyfills and security guards before any document scripts run.
  - **Client Hint & Header Manipulation**: `WebSettingsCompat.setRequestedWithHeaderOriginAllowList` and `WebSettingsCompat.setUserAgentMetadata`.
  - **Safe Browsing & Error Handling**: `WebViewCompat.startSafeBrowsing`.

---

## 2. WebSettings & Hardened Configuration Standards

All WebViews in Onyx Browser are configured through `BrowserWebView.configureSettings()`.

### 2.1 Core Settings
```kotlin
with(settings) {
    javaScriptEnabled = true
    domStorageEnabled = true
    databaseEnabled = true
    setSupportMultipleWindows(true)
    javaScriptCanOpenWindowsAutomatically = false

    // Hardware acceleration and viewport scaling
    useWideViewPort = true
    loadWithOverviewMode = true
    setSupportZoom(true)
    builtInZoomControls = true
    displayZoomControls = false

    // Cache policy
    cacheMode = WebSettings.LOAD_DEFAULT

    // Filesystem security: local assets only, file access from URLs strictly blocked
    allowFileAccess = true
    allowContentAccess = true
    allowFileAccessFromFileURLs = false
    allowUniversalAccessFromFileURLs = false

    // Media streaming (audio/video playback)
    mediaPlaybackRequiresUserGesture = false

    // Chrome/Brave Android parity: block active mixed scripts/XHR while permitting passive HTTP media streams
    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
}
```

### 2.2 Suppressing `X-Requested-With` Header
By default, Android WebView injects the application ID header:
```http
X-Requested-With: com.onyx.browser
```
This identifies the app as an embedded WebView to backend anti-bot systems (Cloudflare, Arkose Labs, Meta Risk Engine). Onyx strips this globally:
```kotlin
if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
    WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
}
```

### 2.3 Network-Level User-Agent Client Hints (`WebSettingsCompat.setUserAgentMetadata`)
Standard User-Agent string overriding (`settings.userAgentString`) does not stop Chromium from transmitting default mobile client hints in HTTP request headers (`Sec-CH-UA-Mobile: ?1`, `Sec-CH-UA-Platform: "Android"`). Servers checking client hints before serving HTML/JS (Google, Wikipedia, cloud services) would still deliver mobile layouts.

Onyx Browser synchronizes network-level client hints dynamically via `DesktopModeManager.applyClientHintsMetadata()`:
- **Desktop Mode**: Configures `setMobile(false)` (`Sec-CH-UA-Mobile: ?0`), `setPlatform("Windows")` (or chosen desktop OS spoofing target), `setArchitecture("x86")`, `setBitness(64)`, and sanitizes the `brandVersionList` to replace `"Android WebView"` with `"Google Chrome"`.
- **Mobile Mode**: Asserts `setMobile(true)` (`Sec-CH-UA-Mobile: ?1`), `setPlatform("Android")`, and removes the `"Android WebView"` brand signature across HTTP headers to prevent Google Sign-In `disallowed_useragent` blocks.

### 2.4 Hardware Rasterization & 120Hz Displays
To ensure zero stutter and native 120Hz frame rates:
- Layer type set to `View.LAYER_TYPE_NONE` (relies directly on window hardware acceleration).
- `offscreenPreRaster = true` on Android M+ (API 23+) to rasterize offscreen DOM components ahead of scroll movements.
- Vertical/horizontal fading edges disabled (`isVerticalFadingEdgeEnabled = false`) to reduce composition overhead.

---

## 3. Navigation Architecture & Lifecycle

### 3.1 `shouldOverrideUrlLoading` vs. `shouldInterceptRequest`

| Callback | Execution Point | Primary Responsibility in Onyx |
| :--- | :--- | :--- |
| `shouldOverrideUrlLoading` | User clicks a link or page redirects (top-level navigation) | External app scheme dispatch (`tg://`, `whatsapp://`, `intent:`), HTTPS upgrades, tracking param stripping, AMP canonical resolution. |
| `shouldInterceptRequest` | Network request for any resource (HTML, JS, CSS, images, XHR/Fetch) | Network-level ad & tracker blocking via `AdBlockEngine` (Rust JNI), local archive interception, surrogate script responses, and CAPTCHA/OAuth bypass. |

### 3.2 Loading Pages: `loadUrl` with Custom Headers
- **`loadUrl(url, headers)`**: Primary navigation method used for all direct navigations with custom `DNT: 1` (Do Not Track) header attachment and `javascript:` execution.
- **`loadDataWithBaseURL`**: Used for synthetic content (error pages, HTML data) loaded into the WebView without polluting session history.
- **Error Page & Asset Isolation via `WebViewAssetLoader`**: When loading synthetic error pages, document previews, or internal assets, Onyx routes through `androidx.webkit.WebViewAssetLoader` targeting `https://onyx.browser/` and `https://appassets.androidplatform.net/`. `AssetsPathHandler`, `ResourcesPathHandler`, and `InternalStoragePathHandler` serve `/assets/`, `/res/`, and `/preview/` under a valid HTTPS origin, enabling standard Web APIs, enforcing strict path traversal security, and completely avoiding `file://` scheme vulnerabilities. The original failing URL is passed as the history URL parameter so back navigation works correctly.

### 3.3 History Stack Navigation & State Preservation
- **Back/Forward Stack**: Controlled via `webView.canGoBack()` and `webView.goBack()`.
- **State Serialization**:
  ```kotlin
  // Saving tab state across app backgrounding
  val bundle = Bundle()
  webView.saveState(bundle)

  // Restoring saved tab
  webView.restoreState(bundle)
  ```
- **Synthetic Navigation Guards**: When an error page is displayed, `BrowserWebView.reload()` re-requests the actual failing URL (`lastFailingUrl`) instead of reloading the synthetic error document.

### 3.4 Progressive Hydration & DSD Safety Net (`com.onyx.browser.web.adblock.DsdHydrationFix`)
Websites using Declarative Shadow DOM (DSD) progressive hydration patterns commonly render with `<body dsd-pending>` and stylesheet rules hiding unhydrated content (`[dsd-pending] { display: none !important; }`). When adblocking or tracking protection blocks any script in the bootstrap/telemetry pipeline, the removal callback fails to execute, leaving the page completely blank.

Onyx Browser guards against this in `BrowserWebViewClient.onPageFinished` via `DsdHydrationFix.applyFix()`:
- Recursively removes `dsd-pending` from `document.documentElement`, `document.body`, light DOM nodes, and open shadow roots.
- Executes an immediate pass and a deferred 800ms backstop pass to ensure all server-rendered content is visible to the user.

---

## 4. Window Management & Popup Protection

### 4.1 `setSupportMultipleWindows(true)` Architecture
To support modern web applications (OAuth popups, payment processors, multi-window apps):
1. `settings.setSupportMultipleWindows(true)` is enabled.
2. `settings.javaScriptCanOpenWindowsAutomatically = false` prevents automatic popups from executing without routing through native callbacks.
3. Link clicks with `target="_blank"` or JavaScript `window.open()` trigger `BrowserWebChromeClient.onCreateWindow`.

### 4.2 User Gesture Gate Enforcement
To prevent malicious ad scripts from spamming background popup tabs:
```kotlin
override fun onCreateWindow(
    view: WebView?,
    isDialog: Boolean,
    isUserGesture: Boolean,
    resultMsg: Message?
): Boolean {
    // Require a recent human touch/click gesture, with a 1500ms touch window
    // fallback for OAuth/payment async flows where Blink clears isUserGesture
    val recentTouch = (view as? BrowserWebView)?.isWithinRecentTouchWindow() ?: false
    if ((!isUserGesture && !recentTouch) || resultMsg == null) {
        return false // Reject automatic ad popups
    }

    // Allocate popup tab in TabCoordinator and pass transport message to the new WebView
    val newTab = tabCoordinator.createNewTab(url = "", isIncognito = isIncognito, parentId = parentTab?.id)
    val newWebView = tabCoordinator.getOrCreateWebView(newTab)
    newWebView.isPopupPendingDisplay = true
    newWebView.isPopupTab = true
    val transport = resultMsg.obj as? WebView.WebViewTransport
    transport?.webView = newWebView
    resultMsg.sendToTarget()
    return true
}
```

### 4.3 JavaScript Dialogs (`alert`, `confirm`, `prompt`, `beforeunload`)
`BrowserWebChromeClient` passes `onJsAlert`, `onJsConfirm`, `onJsPrompt` and `onJsBeforeUnload` to `AutomationEngine.onPageDialog`. A dialog that
nobody answers blocks the page's JavaScript, so during a replay the engine answers it at once, and while recording it shows its own dialog and
keeps the answer on the recorded step (`RecordedStep.dialogAnswer`). At any other time the default WebView dialog is used.

---

## 5. JavaScript Bridge & IPC Security

### 5.1 `@JavascriptInterface` Security Rules
Exposing native Java/Kotlin methods to JavaScript via `addJavascriptInterface` introduces security considerations:
1. **Explicit Annotation**: Only methods annotated with `@JavascriptInterface` are accessible to JavaScript.
2. **Thread Safety**: JavaScript interface methods execute on a background thread (`JavaBridge`), not the Android Main thread. Never call `WebView` methods (such as `webView.url` or `webView.evaluateJavascript`) directly inside `@JavascriptInterface` bodies; marshal onto `Looper.getMainLooper()` first to avoid `WebViewChromium.checkThread()` runtime exceptions on `targetSdk = 35`.
3. **Parameter Validation**: All arguments passed from JavaScript must be strictly sanitized and type-checked before processing.

### 5.2 Bridge Property Masking on Sensitive Domains
Security challenge providers (Arkose Labs FunCaptcha, Cloudflare Turnstile, Meta Risk Engine) inspect `window` properties for presence of test automation or WebView wrapper bridges.
- **Bot-check frames are left untouched.** `ChallengeFrameGuard.wrap()` makes every all-frames document-start script (Notification polyfill, form hook, user scripts) do nothing inside Cloudflare Turnstile / hCaptcha / reCAPTCHA / DataDome / PerimeterX / Kasada / GeeTest / Arkose frames; `ChromeEnvironmentBridge` and the automation dropdown module return at once there. `navigator.userAgentData` and `navigator.webdriver` are patched on the prototype only (never as own properties of `navigator`), and `webdriver` only when the engine reports `true`.
- `ShadowRootTracker.SCRIPT` records every shadow root from document start (shared `window.__ddgShadow` store), so automation started after the page loaded can still reach closed roots.
- `ChromeEnvironmentBridge.SCRIPT` runs at document-start:
  - Deletes and masks `OnyxShieldBridge`, `OnyxMediaBridge`, `OnyxTouchBridge`, etc. on authentication, CAPTCHA, and Meta domains.
  - Retains `_OnyxPasskeyBridge` so FIDO2 / WebAuthn passkeys remain active on authentication domains (`github.com`, `accounts.google.com`).
  - Restores `window.chrome = {}` and polyfills `navigator.userAgentData` (with clean Chromium/Chrome brands) to eliminate the embedded `"Android WebView"` signature that causes Google Sign-In to be blocked (`disallowed_useragent`).
  - Enforces `navigator.webdriver = false`.

### 5.3 Asynchronous Script Evaluation
All script injections from the host app use `evaluateJavascript`:
```kotlin
webView.evaluateJavascript(script) { result ->
    // Non-blocking callback on Main thread
}
```
This avoids UI thread blocking and prevents deadlocks associated with legacy synchronous `loadUrl("javascript:...")` patterns.

### 5.4 Modern WebMessageListener IPC Architecture
To eliminate anti-bot detection signatures and `JavaBridge` background-thread reflection overhead, asynchronous bridges (`TouchBridge`, `FormBridge`, `BlobBridge`) leverage `WebViewCompat.addWebMessageListener`:
- **Zero Java Reflection on `window`**: Chromium exposes standard W3C `postMessage()` channel ports (`window.onyxTouchBridge`, `window.onyxFormBridge`, `window.onyxBlobBridge`) without Java reflection wrappers or `.getClass()` properties.
- **Main Thread Delivery**: Incoming messages via `WebMessageListener.onPostMessage` execute directly on the Android UI thread, eliminating manual `Looper.getMainLooper()` marshaling and thread-race conditions.
- **Backward Compatibility**: Seamlessly falls back to `@JavascriptInterface` on platforms where `WebViewFeature.WEB_MESSAGE_LISTENER` is unavailable. Synchronous APIs (such as `ShieldBridge.isUrlBlocked`) retain direct `@JavascriptInterface` methods.

---

## 6. Memory Management, Resource Cleanup & Multi-Profile

### 6.1 Preventing Activity Leaks & Memory Leaks
Because `WebView` retains native Chromium engine pointers and GPU memory:
1. **Explicit View Hierarchy Removal**: Before destroying a tab, it must be removed from its parent container:
   ```kotlin
   (webView.parent as? ViewGroup)?.removeView(webView)
   ```
2. **Audio/Video Pausing & DOM Cleanup**: All active `<video>` and `<audio>` tags are paused and source pointers cleared before teardown.
3. **Safe Teardown (`destroySafely`)**:
   ```kotlin
   fun destroySafely() {
       stopLoading()
       clearHistory()
       (parent as? ViewGroup)?.removeView(this)
       removeAllViews()
       destroy()
       coroutineScope.cancel()
   }
   ```

### 6.2 Multi-Profile Incognito Isolation
Onyx implements total data separation between Normal and Incognito modes using AndroidX `ProfileStore`:
- **Incognito Partition**:
  ```kotlin
  val store = ProfileStore.getInstance()
  val incognitoProfile = store.getOrCreateProfile("incognito")
  WebViewCompat.setProfile(webView, "incognito")
  ```
- **Profile-Scoped Storage**:
  - `incognitoProfile.cookieManager` maintains a separate, ephemeral cookie jar.
  - `incognitoProfile.webStorage` holds isolated `localStorage` and `IndexedDB`.
  - Cache set to `WebSettings.LOAD_NO_CACHE`.
- **Complete Purge on Session Exit**:
  When all incognito tabs are closed or on app launch, `TabCoordinator.purgeIncognitoProfileStatic()`:
  1. Purges all incognito cookies (`removeAllCookies`).
  2. Deletes all origin storage (`deleteAllData`).
  3. Deletes the incognito profile from `ProfileStore`.

### 6.3 Background Media Playback Architecture
To sustain uninterrupted audio and video playback when switching tabs, locking the screen, or minimizing the app:
1. **Page Visibility Interception**:
   - Capturing event listeners intercept `visibilitychange` and `webkitvisibilitychange` events with `stopImmediatePropagation()`.
   - `Document.prototype.visibilityState` is proxied to return `'visible'` and `Document.prototype.hidden` returns `false` when background playback is active.
2. **User-Intent Pause vs System-Occlusion Pause**:
   - `userHitPause` is recorded on player touch interactions (`window.__onyx_last_player_touch < 2500`).
   - Non-user pauses triggered by OS blur, tab switch, or background occlusion automatically call `origPlay()` and suppress native bridge pause notifications.
3. **Timer & Wi-Fi Keep-Alive**:
   - Detached WebViews running media retain timer execution (`resumeTimers()`).
   - `MediaPlaybackService` holds both `PARTIAL_WAKE_LOCK` and high-performance `WifiLock` to prevent device sleep and network streaming timeouts with screen off.
   - Refreshes YouTube mobile inactivity (`window._lact`) every 30 seconds to bypass "Video paused. Continue watching?" interruptions.

### 6.4 Multi-Process Renderer Priority Policy
On Android 8.0+ (API 26+), Onyx dynamically manages Chromium renderer process priorities via `WebView.setRendererPriorityPolicy`:
- **Active Foreground Tab**: Assigned `RENDERER_PRIORITY_IMPORTANT, waiveWhenNotVisible = false`. The kernel Low Memory Killer (LMK) protects the active browsing tab.
- **Background Inactive Tabs**: Assigned `RENDERER_PRIORITY_WAIVED, waiveWhenNotVisible = true` upon tab switch or app backgrounding. Under memory pressure, background renderers are reclaimed first without terminating the browser process or the active tab. Dead renderers are gracefully recovered upon re-selection via `onRenderProcessGone` and `restoreTabState`.
- **Background Media Tab Protection**: Tabs actively playing background audio or video retain `RENDERER_PRIORITY_IMPORTANT, waiveWhenNotVisible = false` to guarantee continuous, uninterrupted playback.

### 6.5 Subresource Interception Allocations & Fast-Path Optimization
During typical web browsing on ad-heavy websites, `BrowserWebViewClient.shouldInterceptRequest` and `AdBlockServiceWorkerHelper` intercept between 50 and 150 tracker and advertisement subresources per page load.
1. **`Content-Length: 0` Stream Pipe Termination**:
   - Android WebView does not automatically deduce the stream length when wrapping an empty `InputStream`. Without an explicit `Content-Length`, Blink's C++ `ResourceLoader` reads the stream in chunks until EOF (`-1`), keeping subresource connection pipes and worker threads allocated unnecessarily.
   - Supplying explicit `"Content-Length": "0"` informs Blink immediately that no body payload follows, allowing the browser engine to close the subresource stream pipe in 0ms.
2. **Stateless `EmptyInputStream` Singleton**:
   - Replaces repeated `ByteArrayInputStream(ByteArray(0))` instantiations with a stateless, thread-safe `EmptyInputStream` singleton that returns EOF immediately.
3. **Pre-Allocated Static Headers**:
   - Common wildcard CORS responses (`EMPTY_403_WILDCARD_HEADERS`, `EMPTY_JS_WILDCARD_HEADERS`, `EMPTY_CSS_WILDCARD_HEADERS`, etc.) are cached as immutable static singletons, eliminating temporary `HashMap` allocations and reducing Dalvik/ART GC churn during rapid page navigation.

### 6.6 Memory Pressure Handlers (`ComponentCallbacks2.onTrimMemory`)
To prevent the Android Low Memory Killer (LMK) from killing Onyx during heavy device multitasking or low-RAM events:
1. **`ComponentCallbacks2.onTrimMemory` Lifecycle Handling**:
   - Implemented in `BrowserApplication`, `MainActivity`, and `TabCoordinator`.
   - On `TRIM_MEMORY_UI_HIDDEN` (app backgrounded): Tab switcher bitmap thumbnails are evicted from Dalvik/ART heap, all active normal tab states are persisted to disk, and background tabs idle for over 15 minutes are hibernated.
   - On `TRIM_MEMORY_RUNNING_CRITICAL` or `TRIM_MEMORY_COMPLETE`: In-memory rule caches in `AdBlockEngine` (`requestDecisionCache`, `checkUrlCache`, `exceptionsCache`, `genericHideCache`) and CNAME alias caches in `AdBlockDomainManager` are flushed. Normal background tabs (strictly preserving any tab actively playing media) are hibernated to disk, freeing native Chromium buffers and GPU textures.
   - On `TRIM_MEMORY_RUNNING_LOW` or `TRIM_MEMORY_MODERATE`: In-memory thumbnail LRU cache is trimmed to 50% capacity.

### 6.7 Chromium Runtime Async Pre-Warming (`WebViewCompat.startUpWebView`)
To eliminate the 200–400ms main-thread hitch caused by loading `libwebviewchromium.so`, spawning Chromium sandbox processes, and initializing the V8 JavaScript engine during cold launch:
- In `BrowserApplication.onCreate()`, `preWarmChromiumRuntimeAsync()` leverages `androidx.webkit:webkit:1.16.0+`'s `WebViewCompat.startUpWebView`.
- Offloads Chromium C++ native runtime and sandbox initialization to a dedicated background worker thread (`OnyxChromiumPreWarm`), priming the webview subsystem concurrently while the application initializes databases and UI resources.

### Speech synthesis compatibility
`SpeechCompatBridge.script` is added at document start in `BrowserWebView`; it only defines `speechSynthesis` / `SpeechSynthesisUtterance` when the engine lacks them (no voices; `speak()` fires an `error` event).

### Recorder status
The engine prefixes the recorder with `window.__automationHudNotes=true` and polls `__automationRecorderStatus()` for `{ready, note}`; the recording panel draws both.
