# Onyx Browser — Features & Roadmap

Single source of truth for Onyx Browser capabilities and status.

- [Architecture & Core Subsystems](ARCHITECTURE.md)
- [Android WebView Engineering Guide](WEBVIEW.md)

> **Golden Milestone Baseline**: Tag **`reference`** (commit `9a2ade9`).

**Status Legend**: `[x]` Working • `[-]` In Progress • `[ ]` Planned

---

## 1. Privacy, Security & Content Blocking

- `[x]` **Native Rust Adblock Engine**: Brave `adblock-rust` compiled via Android NDK across `arm64-v8a`, `armeabi-v7a`, `x86_64`, and `universal` ABIs with privileged scriptlets (`PermissionMask::from_bits(u8::MAX)`), `$csp` enforcement, `$removeparam` URL rewriting, uBO `denyallow=` (`$to=`) / `reason=` / `~popup` / `empty` / `fetch` / `inline-script` rule normalization, `RegexManagerDiscardPolicy` memory reclamation, FlatBuffers binary caching (`onyx_filters.bin`), and lock-free Kotlin LRU decision & cosmetic caches.
- `[x]` **54 Content Filter Lists & Auto-Update**: Built-in regional and privacy filter lists managed by `FilterListManager` and updated every 12h by default via `UpdateScheduler` (`UpdateTask.FILTERS`). Long-pressing the refresh button in Content Filters opens `UpdateActionButton` to pick 6h, 12h, 24h, 2 days, or disable auto-update.
- `[x]` **Dual-Tier Blocking & CNAME Uncloaking**: Standard and Aggressive blocking levels with dynamic document-start evaluation and dual-pass CNAME uncloaking (`AdBlockDomainManager`).
- `[x]` **Cosmetic, Procedural & Scriptlet Filtering**: Batched single-roundtrip `getDocumentStartPayload` pre-parse CSS injection (with pure-CSS `:style(...)` rules promoted via `ProceduralOrActionFilter::as_css()`), open Shadow DOM stylesheet propagation, 15-operator procedural filter engine (`adblock_procedural_engine.js`), Brave scriptlets with Trusted Types CSP compatibility, and `DsdHydrationFix` to prevent blank Declarative Shadow DOM pages.
- `[x]` **Streaming Video Ad & Clickjack Defusal**: Capture-phase clickjack trap neutralization, cross-domain ad redirect blocking, `google-ima.js` surrogate support, empty `<VAST version="3.0"/>` XML synthesis, and HTML5 video ad auto-skipping while preserving `worker-src blob:` MSE workers.
- `[x]` **Service Worker Interception**: Background Service Worker request filtering and surrogate redirection (`AdBlockServiceWorkerHelper`).
- `[x]` **In-Page Element Picker (Zapper)**: Visual element selector to hide page elements, persist custom CSS rules per domain across reloads, and manage/restore blocked elements per website or globally (`ManageBlockedElementsBottomSheet`).
- `[x]` **Per-Site Shields & Unified Script Control**: Domain-scoped shields, HTTPS upgrades, and bidirectional synchronization between Shields "Block Scripts" and Site Settings "JavaScript".
- `[x]` **Granular Clear Data & Clear on Exit**: `ClearBrowsingDataDialog` and `ClearOnExitBottomSheet` supporting independent selection of History, Open Tabs, Cookies & Site Data, and Cache across manual clearing, Back exit, Recents swipe-away (`ClearOnExitService`), and cold-start recovery.
- `[x]` **Network Privacy Pipeline**: `HttpsUpgradeInterceptor`, `AuthBypassInterceptor`, `AdBlockRequestInterceptor`, `PrivacyUrlSanitizer` (strips `utm_*`, `fbclid`, `gclid`, `msclkid`, etc.), WebRTC IP leak protection, Social SSO blocking, Google Safe Browsing, and DNS-over-HTTPS (Cloudflare, Google, NextDNS, Quad9, AdGuard, custom).
- `[x]` **SQLCipher AES-256 Storage Encryption**: Encrypted Room database (`AppDatabase`) for tabs, history, bookmarks, downloads, userscripts, and site permissions, backed by Android KeyStore master keys.
- `[x]` **User-Agent Switcher**: 12 desktop, mobile, tablet, and crawler presets plus custom User-Agent input.

---

## 2. Userscript Engine (Tampermonkey & Violentmonkey Compatible)

- `[x]` **Document-Start Renderer Injection**: Scripts are wrapped with `assets/scripts/userscript_wrapper.js` (cached via `AssetScriptLoader`) and injected via `WebViewCompat.addDocumentStartJavaScript` across main frames and subframes (`@noframes` supported) with full CSP and Trusted Types immunity.
- `[x]` **Metadata & Pattern Matching**: Parses `// ==UserScript==` headers (`@name`, `@namespace`, `@version`, `@match`, `@include`, `@exclude`, `@exclude-match`, `@run-at`, `@grant`, `@connect`, `@require`, `@resource`, `@noframes`, `@unwrap`, `@inject-into`, `@sandbox`, `@updateURL`, `@downloadURL`, `@icon`, and localized tags).
- `[x]` **Sandbox Hardening (`@inject-into`, `@sandbox`, `@connect` Prompt)**:
  - Supports `@inject-into` (`auto`, `page`, `content`) and `@sandbox` (`default`, `raw`, `JavaScript`, `DOM`).
  - Isolated scripts run inside a `Proxy`-backed sandbox `window` so globals do not leak onto the page while `unsafeWindow` accesses the host window.
  - First-use confirmation dialog per `(scriptId, domain)` on `GM_xmlhttpRequest` calls (Always Allow, Allow Once, Deny) persisted via `UserScriptManager`.
- `[x]` **Full `GM_*` & `GM.*` API Suite**: `GM_info`, `GM_getValue`, `GM_setValue`, `GM_deleteValue`, `GM_listValues`, batch `GM_getValues`/`GM_setValues`/`GM_deleteValues`, tab-scoped `GM_getTab`/`GM_saveTab`/`GM_getTabs`, `GM_addValueChangeListener`, `GM_removeValueChangeListener`, `GM_xmlhttpRequest` (including binary `blob`/`arraybuffer` and session cookies), `GM_download`, `GM_addStyle`, `GM_addElement`, `GM_registerMenuCommand`, `GM_unregisterMenuCommand`, `GM_openInTab`, `GM_setClipboard`, `GM_notification`, `GM_getResourceText`, `GM_getResourceURL`, and `GM_log`.
- `[x]` **120 FPS Code Editor (`UserScriptEditorActivity`)**: Native `ScriptCodeEditorView` + `LineNumberGutterView` with `OverScroller` fling physics, Android 11+ `setInitialSurroundingSubText` IME optimization, viewport-cached possessive-regex syntax highlighting (`UserScriptSyntaxHighlighter`), undo/redo (`EditHistoryTracker`), word-wrap toggle, Go to Line, and Find & Replace.
- `[x]` **One-Tap Web Install & Auto-Updates**: Intercepts `.user.js` links on GreasyFork, GitHub, and OpenUserJS with `InstallUserScriptBottomSheet`. Background update checks run via `UpdateScheduler` (`UpdateTask.USERSCRIPTS`, default 12h, configurable 6h/12h/24h/2d/off by long-pressing the refresh button).

---

## 3. Multi-Profile, Authentication & Incognito

- `[x]` **Chromium Multi-Profile Partitioning**: Physical session separation via AndroidX `ProfileStore` (`incognito` profile) with automated purge on session close and `IME_FLAG_NO_PERSONALIZED_LEARNING` keyboard privacy.
- `[x]` **Biometric Incognito Lock**: Optional fingerprint/face authentication via `BiometricPrompt`.
- `[x]` **WebAuthn Passkeys & Password Managers**: FIDO2 / WebAuthn Level 3 passkeys (`PasskeyWebAuthnBridge`) with verified origin + `clientDataHash`, canonical `clientDataJSON` injection, W3C `PasswordCredential`, and Android `AutofillManager` integration (`AutofillHelper`).
- `[x]` **Anti-Bot Reflection Masking**: `ChromeEnvironmentBridge` masks bridge properties from window reflection on challenge origins and provides authentic Chrome `navigator.userAgentData` brands.

---

## 4. Media, Audio & Video Playback

- `[x]` **Background Playback & Foreground Service**: Uninterrupted audio/video playback with Page Visibility interception, YouTube `_lact` keep-alive, `MediaPlaybackService` lockscreen controls, W3C `setPositionState` progress, high-res artwork resolution, and headphone disconnect pause.
- `[x]` **Picture-in-Picture (PiP)**: Stylesheet-only active video isolation, Android 12+ `setAutoEnterEnabled` + Android 8–11 `onUserLeaveHint` transitions, clamped `[0.5, 2.0]` aspect ratios, and deterministic expand-vs-close lifecycle handling (`PipController`).
- `[x]` **Battery & CPU Tab Governor**: Suspends background tabs while keeping timers active only on the media-playing tab.

---

## 5. Tabs, Navigation & Search

- `[x]` **Compose Visual Tab Switcher (`TabSwitcherBottomSheet`)**: Grid preview cards with live snapshots, favicons, bidirectional swipe-to-dismiss with spring physics and undo, normal/incognito segmented control, and `CloseAllTabsDialog`.
- `[x]` **Tab Groups & Idle Tab Auto-Archive**: Named, color-coded tab groups (`TabGroupItem`, `TabGroupDao`, Room v9 `MIGRATION_8_9`) with horizontal group filter chips, collapsible group section headers, in-group `+` tab creation, 8-color group editor, ungrouping, and full group closure with batch undo. Inactive background tabs exceeding the configurable auto-archive threshold (Never, 1 day, 3 days, 7 days [default], 14 days, or 30 days; configurable in the Tab Switcher and Settings > Accessibility & Gestures) are automatically hibernated and moved to **Archived Tabs** (`ArchivedTabsBottomSheet`) with one-tap restore, Restore All, and Close All with undo.
- `[x]` **RAM-Aware LRU WebView Pool (`TabCoordinator`)**: Scales live WebViews (3–5) by device memory class, hibernating inactive tabs to disk (or memory for incognito) and responding to `onTrimMemory`.
- `[x]` **Popup & Window Integrity**: User-gesture gated `onCreateWindow`, accurate `window.close()` tab targeting, transient popup retirement on download/intent handoff, and adjacent tab selection on close.
- `[x]` **Swipe-to-Switch Tabs (`TabSwipeController`)**: Swipe sideways on the address bar to move to the next / previous tab of the current mode (normal or incognito). The bar follows the finger, slides out on a long or fast swipe, the new tab's bar and page slide in from the opposite side; a short swipe or the first / last tab springs back. Disabled while the address field is being edited.
- `[x]` **Pull-to-Refresh circle**: The refresh circle slides out from under the address bar (its offsets are measured from the page layout's own top), snaps back or refreshes on release, and is reset when a pull is abandoned.
- `[x]` **Automation: Refresh Page step**: "Refresh Page" in Add Step / Function (and "+ Refresh" while recording) reloads the page and waits for it before the next step.
- `[x]` **Automation: data groups on the script screen**: Groups that fit the script's fields (by name, else by their entries) are ticked for a new script; the others sit in a collapsible "Other data groups" section. A group named like a field ("referral code") supplies that field whatever type its lines were guessed as.
- `[x]` **Automation: tick / untick steps** are named "Tick: <label>" / "Untick: <label>"; the tap that opens a collapsed section ("Referral Code (Optional)") is recorded as a click before the box inside it.
- `[x]` **Omnibox, Clipboard & Scanner**: Low-latency multi-engine suggestions (`SearchSuggestionRepository`), custom search engines with keyword triggers, zero-toast Android 12+ lazy clipboard suggestions with eye-reveal toggle, voice search, reverse image search, and CameraX + ML Kit QR/barcode scanner.

---

## 6. Downloads & Web Tools

- `[x]` **Multi-Threaded Downloader & External Handoff**: Native pause/resume download engine (`DownloadEngine`), POST form download replay (`FormBridge`), `DownloadPromptBottomSheet`, external downloader handoff (1DM, ADM, FDM), multi-select batch actions, and SHA-256/MD5 checksum inspector (`DownloadDetailsSheet`).
- `[x]` **Page Export (`PageExportCoordinator`)**: Save as original source, Web Archive (`.mht`), headless PDF (`.pdf`), or system print.
- `[x]` **In-Page Translation & DevTools**: CSP-immune 45+ language DOM translation engine, regex Find in Page, eTLD+1 persistent Desktop Mode with Client Hints synchronization, and bundled offline Eruda DevTools.
- `[x]` **Channel-Aware In-App Updater**: Unified Release/Prerelease update checker (`AppUpdateManager`, `ReleaseFeedParser`) with 12-hour background checks (`UpdateTask.APP`), status bar notification (`AppUpdateNotifier`), redesigned update dialog (`AppUpdatePromptHelper`), and rolling odometer versioning.

---

## 7. UI & Theming

- `[x]` **Jetpack Compose & Material 3 (`OnyxTheme`)**: Compose UI across settings, hubs (Bookmarks, History, Downloads, UserScripts), menus, and dialogs with dynamic accent color, `tonalElevation = 0.dp` neutral surfaces, Light/Dark/AMOLED themes, Force Dark Web Contents, Top/Bottom address bar placement, scroll auto-hide, 76dp pull-to-refresh, drag-to-reorder homepage shortcuts, and adaptive launcher icons.

---

## 8. Roadmap

- `[-]` **WebGL Shader Compatibility**: Ongoing polyfills for complex WebGL shaders on older mobile GPUs.

## Round 5 notes
- Recorder v42: rows of a country / dial-code list tapped inside a child frame (Zomato login) are dropped at the top page, including button-style rows; a collapsed section's header tap is recorded as a click and the box it opens is recorded when it takes focus.
- A country-code picker offering one country is a choice, not a field.
- Wheel pickers: the hidden-input date shortcut is skipped on Huawei and switched off after one failed write.
- Data groups: a group named with a small typo of a script field ("referral code" vs "refferal code") serves that field; groups auto-picked for a script are saved when it is run, not only when Save is pressed.
- Tabs: links opened from other apps no longer join the group of the tab last visited; single tabs reorder in the tab switcher (smaller merge zone).

## Round 6 notes
- Frames the document-start script cannot reach (about:srcdoc / about:blank written by script, with shadow DOM inside) get the recorder and executor placed by the parent page every 0.7 s (same-origin only).
- Wheels moved by a CSS transform (Huawei) are driven by slow real finger drags from the first move; scripted touches are not probed on them.
- A custom select whose caption sits in front of it ("Birth year") is typed from that caption; the year tapped in its list is not a second step.
- A list that opens in the page flow right next to its trigger is a dropdown (grouped React/div selects). The row already chosen counts as a value of the list.

## Round 7 notes
- Huawei-type wheels (old wheel module): a closed-loop controller drives the wheel from the page's own date text: it waits until nothing moves (the picture lags the text by about a second), reads the text, sizes the next real drag from what the last drag did, and shrinks the drag after an overshoot. It hands over to the older logic when the text does not follow the drags.
- Choice steps are checked after the page script says ok: the control is read again (executor call "shown"); if it still shows other text the pick is repeated, then made with a real tap on the open list; a pick that cannot be confirmed is reported as skipped instead of finished. A failed pick writes the markup it faced to the log ("[run] diag ...").
- Recorder: a focus that a tap just opened (a collapsed section) is no longer swallowed because of an unrelated earlier tap.

### Round 8 notes (dropdowns, pickers, wheels)

- **Recording a custom dropdown:** a box that was already on screen before the control was tapped (a standing multi-select, a tips box) is not
  taken for its list, and a list drawn inside the control's own wrapper is read as a list.
- **Floating labels:** a label drawn over an empty box counts as the box itself (one step, no extra "click the label" step).
- **Multi-pick sheets (Cancel / Set):** a pick is proven by the row's own tick; a ticked row is never clicked again.
- **A picker that opens as a new page:** replay notices the page change, picks the row on the new page and waits for the form to come back
  (`AutomationEngine.pickOnListPage`).
- **Wheels:** a column list longer than its window is never scrolled inside it, and every drag starts on the wheel.

### Round 10 notes

- **Page popups** (`alert`, `confirm`, `prompt`, "leave page?") no longer stall a replay. They are answered at once, as answered while recording
  (OK when nothing was recorded; a prompt gets the typed text, else its default, else "test"), also for 10 s after the run for delayed popups.
  While recording, the app shows its own dialog and stores the answer on the step that opened it.
- **A popup closed by tapping outside it** records a "Close popup" click, only when that tap really removed the full-screen layer.
- **Verification / SMS / e-mail code boxes** (also 验证码 and other languages) are `otp`: the run asks the person for the code.
- **Dates:** the "Date (not birth)" type is gone. Every date box is `dob`, `dob2`, `dob3`, and each takes its own value (see Round 11). A date-and-time box takes the time
  written in the dataset (`15/06/1995 14:30`), else a random one. Scripts saved with the old type are converted when loaded.
- **Setup Run** lists each missing dataset with the numbers of the steps that need it.
- A one-country picker that already shows the wanted code is no longer reported as a failed pick.
- After a value is picked and its list is gone, later taps are not treated as taps inside that list.

### Round 9 notes

- **A box is recorded only when it is tapped.** A box the page focuses by itself (the email box of a popup, the next page of a sign-up, a section
  that just opened) is not a step until the person taps it.
- **Drawn shapes:** each clickable shape inside an `<svg>` is its own step; a wrapper holding several clickable things is not one control.
- **One-country code pickers** are a choice as soon as their list opens.
- **Country search:** the name is written in the language and script whose country names appear on the page (Simplified or Traditional Chinese,
  Russian, ...), and the search waits for late results.
- **Field types added:** Father Name, Mother Name, Referral Code, Promo / Coupon Code, ID Number, Passport Number, Nationality, Date (not birth).
  A date whose own words say it is something else (target / start / appointment...) is made up for the run, not read from My Data.
- **"Button (click only)"** in the type picker turns a recorded field into a plain tap.
- **Data groups:** a group made after a script was saved is ticked for it if nothing ticked serves that field; a script that needs no data shows
  its groups collapsed; Setup Run says "Picking data…" while the choice is being made.

### Round 11 notes

- **One value per date box:** `dob2` / `dob3` use their own dataset when there is one; otherwise they take the next value of the `dob` dataset
  (each value used counts as used). Only when `dob` has no value left is the first one repeated.
- **Message dialogs:** a heading, a message and a button bar are not the rows of a list. Their buttons record as clicks, and an outside tap that
  closes the dialog is a step even right after the button that opened it.
- **A picker that redraws itself** (a new element replaces the control, the list sits inside the surrounding box) is followed, and the taps after
  the list closes are steps again.
- **One-country picker:** replay reads the dial code from the whole option, not only from the country name, so an unchanged "+27" is a success.
- **Masked phone boxes** that hold fewer digits than the dataset number count as filled when the box is full (phone types only).

### Round 12 notes

- **Country shown as its dial code** (`+27` after picking "South Africa") passes the engine's "what does the control show" check.
- **A masked phone box** that takes fewer digits than the data, or writes its own dial code in front, counts as filled (phone types only).
- **Day / month / year** drop-downs in a long form are date parts. A card or document expiry box is not a date of birth.
- **Colour, slider and time** boxes keep the picked value on the step. **File boxes** record no step (a script cannot choose a file).
- Switches, tick boxes, radios and pressed / not pressed buttons are never treated as drop-downs; tree menus record every tap.
- **Not replayed as such:** double click, right click, click-and-hold (replayed as one tap), drag and drop, drawing, text selection, hover menus.
- `tools/automation-tests/fixtures/practicelab.html` is the practice page these are tested on.

### Round 13 notes
- A 2nd / 3rd / 4th box of any type with no dataset of its own ("phone3", "phone4") takes the next value of the plain dataset, one per box; it is no longer reported as missing.
- An Email/Mobile box is served by e-mail or phone data. Beside a country-code box the phone data is ticked first.
- A verification-code step with nothing to type asks for the code instead of being skipped.
- A code box with no id or name is found again by its caption when the page changes above it (a captcha appearing after "Send code").
- A drop-down counts as picked when the control shows one part of the row ("High Priority" of "High Priority priority-high").
- A search-type drop-down is cleared before a pick, and a filter that finds nothing for the whole value is retried with its first words. The replay never types into another control's search box.
- (Changed in round 14: fields are named by their detected type again.)
- The address bar offers the copied item only when the latest copy is a link. On Android 12+ this uses the system's own classification (the text is not read); a copy the system has not classified is not offered.

### Round 14 notes
- A recorded field is named by its detected type ("Phone Input"); the page's own words are used only when no type is detected.
- A list of country names beside a phone box is Country, not Country Code. A drop-down with no label is named by its prompt option ("Platform").
- A search box whose list opens on focus is focused before the pick, and nothing is dragged while the box says its list is closed.
- A confirm popup after a pick ("Use BOTSWANA") is not the list redrawn: its button is a click step of its own, matched at replay by the value just picked.
- Deleting a drop-down step ends its list session, so the next pick records it again.

### Round 15 notes (recorder v53)

- A list whose option values are numbers is a dial-code list only when it sits beside the phone box and is not labelled as a country list.
- A box labelled Phone / Mobile is a phone box even when its `name` says username. A search box is skipped only while a picker is really open.
- Six unnamed narrow boxes under an "OTP / verification" heading are one Verification Code step.
- A second e-mail / phone box right after the first is "Confirm" only when it says so or repeats the same placeholder and label.
- Many more field types (number, time, age, card, bank, work, education, social accounts and more), detected from the box's own words and listed in "Pick a type". Typing in the name box filters that list. They are filled only from data of their own name; a time with no data is made up.
- Page waiting: up to 45 s for a page that is not ready and 25 s for real work (requests, changes); a "loading" element with nothing happening for 5 s is ignored. A replay step looks for its element for 15 s, or up to 25 s while the page is still busy.

### Round 16 notes (recorder v54)

- A "date and time" step takes its date from the date-of-birth data and its time from the time data; the time data is ticked automatically. With no time data a time is made up.
- Setup Run re-checks the script when data is added while it is open.
- A frame is named by host and path, so a page inside a page of the same site keeps its own fields. An e-mail box in another frame is not a "Confirm" box. Old scripts (host only) still run.
- "Next", "Continue", "Submit" and the like never open a list session unless they say they have a popup.
- A box asking for the full name, or first and last name together, is Full Name.
- Text typed into a page's prompt popup is stored on the tap that opened the popup.
- Selects that share an id, and a multi-choice drop-down inside a "multi-select" wrapper, are found correctly.
- After a tap the run moves on once nothing is loading or changing; a page that loads shortly after a tap counts as the tap's doing and is not tapped again.

### Round 17 notes

- Picking several options quickly keeps all of them, also when the list only shows it is multi-choice after the first pick. A tick-list row is proven by its tick and never tapped a second time.
- Plain text, e-mail, password, phone and code boxes start no drop-down watch, so recording on very large pages is not delayed or misread.
- A wheel column whose step was deleted can be recorded again.
- A nationality the site spells differently ("Nigerien" for "Nigerian") is matched when the exact spelling is not offered.
- A confirm button after a pick ("Use BOTSWANA") is waited for up to 6 s; if the page does not ask, the step is passed, not skipped.
- My Scripts: the text a step types into a page's prompt popup can be edited (tap the step, then "Save Script").

### Round 18 notes

- A tag's remove button ("×", "Remove …") is a plain button: it opens no list, so each one is recorded and the search box after it is not skipped.
- A search box that was on screen before a tap is never treated as that tap's list search box.
- A row's tick mark ("○ React" / "✓ React") is not part of its name; a changed mark proves the pick at replay.
- "Nigerian" is no longer matched to "Nigerien" (Niger).
- A dataset that was deleted or renamed is dropped from a script's selected data, and a newly made one can be picked in its place.
- The page's console.* is no longer wrapped at load. DevTools shows console lines from the moment it is opened; earlier errors are still replayed.

## Round 19 notes
- Recording: the recording panel shows "Starting…" until the page's recorder can take a tap, then "Ready". Recorder messages (recorded, not recorded, skipped, saving) appear in the panel, not over the page.
- Scripts can be shared as text (My Scripts → menu → Share) and imported (Import, reads the copied text). Site and steps travel; My Data and dataset names do not. Text typed into page pop-ups and recorded picks are part of the steps.
- My Data has one list (the former Default Data groups are in it); scripts no longer have a Default Data choice; "Generate Full Form Data" is gone from Add Data.
- Page menu: Add bookmark, Open tabs and Close tab removed. Settings: the User Scripts row removed.
- Pages that use speech synthesis get an API with no voices where the WebView has none (`SpeechCompatBridge`).

## Round 20 notes
- While a recording captures or a replay works the page, the keyboard does not come up (`AutomationEngine.keyboardBlocked()`); paused, saving, captcha/data waits and normal browsing are unaffected.
- Script import: a paste box (My Scripts → Import).
- The tab list opens at the current tab. A link from another app closes the tab list and shows its tab, also when Android had destroyed the screen.
- About: no update check, no update popup, no Support & Community section.
- Homepage shortcuts: one sideways row; Bookmarks, History and Downloads tiles removed.

## Round 21 notes
- Keyboard during recording/replay: the main window is flagged `FLAG_ALT_FOCUSABLE_IM` (unless an app text box has focus), so no keyboard appears at all; the OTP prompt, paused, saving and captcha/data waits are unaffected.
- A link from another app always opens in a new tab; open homepage tabs stay.
- The tab list is laid out at the current tab from the first frame.
- Scripts are shared as a `.txt` file and imported by picking a `.txt` file.
