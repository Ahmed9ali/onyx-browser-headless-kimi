/*
 * Automation Recorder v32
 *
 * v31: tap-vs-swipe is decided by the FINGER only (moved > MOVE_PX, lifted far away, or browser took over the pan).
 *      Page / element scrolling never cancels a tap by itself, so auto carousels, marquees, scroll-linked pages and
 *      iframes cannot swallow real taps. No fling guard, no click drop. A near-miss tap (finger moved 12-30 px)
 *      shows a grey "Skipped" toast; a clear swipe stays quiet.
 *
 * v23: records inside iframes. The recorder now runs in every frame (document-start script), a child frame posts each
 *      captured tap to the top page with postMessage, the top page queues it for Kotlin and sends the result back so the
 *      toast appears inside the frame. Pause / resume / stop are relayed to all frames. Each step carries frameHost.
 * v22: toasts render inside open <dialog>/top-layer modals (Zomato login), arrival counter + "ready" badge for diagnosis
 *
 * v21 on top of v20:
 *  - FIX: "Country/Region" (and any country selector) is classified as "country", not "state"
 *    (the word "region" used to win and the step became a ClickNext)
 *  - FIX: "state" custom dropdowns are treated as fields too
 *  - FIX: every silent drop now shows a grey toast with the reason, so "nothing detected" is diagnosable
 *
 * v18/v19/v20 features kept:
 *  - toasts appear ON the tapped element, with sequence numbers acknowledged by Kotlin
 *  - __automationRecorderDrain(): Kotlin pulls queued events with evaluateJavascript
 *  - canary + watchdog re-binds listeners if a page erases them
 *  - taps swallowed with stopPropagation() are still recorded
 *  - keyboard suppressed with inputmode=none before focus
 *  - top frame only
 */
(function __ddgRecorderMain() {
  "use strict";
  try { if (!window.__ddgRecSrc) window.__ddgRecSrc = "(" + String(__ddgRecorderMain) + ")();"; } catch (_) {}
  // v37: never run inside anti-bot / captcha frames: injected code there makes Cloudflare Turnstile, hCaptcha, reCAPTCHA, Arkose,
  // DataDome, PerimeterX and eBay's bot check fail ("Verification failed", "Pardon our interruption")
  try {
    const h0 = String(location.hostname || "").toLowerCase(), p0 = String(location.pathname || "").toLowerCase();
    if (/(^|\.)(challenges\.cloudflare\.com|hcaptcha\.com|arkoselabs\.com|funcaptcha\.com|captcha-delivery\.com|geo\.captcha-delivery\.com|px-cdn\.net|px-cloud\.net|perimeterx\.net|px-client\.net|geetest\.com|recaptcha\.net|turnstile\.com|kasada\.io)$/.test(h0) ||
        (/(^|\.)google\.[a-z.]+$/.test(h0) && /^\/recaptcha\//.test(p0)) ||
        /\/cdn-cgi\/(challenge-platform|cf-challenge)|\/splashui\/challenge|\/captcha\/(arkose|challenge)/.test(p0)) return;
  } catch (_) {}
  const g = globalThis;
  const VERSION = "v55";
  const DEBUG = true;

  function log() {
    if (!DEBUG) return;
    try { console.log("WebConsole: " + Array.prototype.slice.call(arguments).join(" ")); } catch (_) {}
  }
  function warn() {
    try { console.warn("WebConsole: " + Array.prototype.slice.call(arguments).join(" ")); } catch (_) {}
  }

  // v23: the recorder also runs inside iframes. A child frame never talks to Kotlin itself: it posts to the top page.
  let IS_TOP = true;
  try { IS_TOP = window.top === window; } catch (_) { IS_TOP = false; }
  // host AND path: two frames of one site (a page inside a page) must not be taken for each other
  function frameKey() {
    try {
      const h = location.hostname; if (!h) return location.protocol;
      const p = location.pathname.replace(/\/+$/, "");
      return h + (p.length > 1 && p.length <= 80 ? p : "");
    } catch (_) { return ""; }
  }
  function frameDepth() {
    let d = 0, w = window;
    try { while (w !== w.top && d < 10) { d++; w = w.parent; } } catch (_) {}
    return d;
  }
  function relayForget(fid) {
    try {
      for (let i = 0; i < window.frames.length; i++) {
        try { window.frames[i].postMessage({ __ddgRec: "forget", fid: fid }, "*"); } catch (_) {}
      }
    } catch (_) {}
  }
  function relayCtl(cmd) {
    try {
      for (let i = 0; i < window.frames.length; i++) {
        try { window.frames[i].postMessage({ __ddgRec: "ctl", cmd: cmd }, "*"); } catch (_) {}
      }
    } catch (_) {}
  }

  // Shadow roots made with mode "closed" cannot be reached from outside (el.shadowRoot is null, and a tap inside is reported as a tap on the
  // host). A document-start script sees them being made: keep each root, so taps inside can be recorded and fields inside can be filled.
  // (a Proxy keeps attachShadow looking native)
  try {
    if (!g.__ddgShadow) {
      const SH = { map: new WeakMap(), closed: new WeakSet(), roots: [], onRoot: null };
      g.__ddgShadow = SH;
      const origAttach = Element.prototype.attachShadow;
      if (origAttach) {
        Element.prototype.attachShadow = new Proxy(origAttach, {
          apply: function (target, thisArg, args) {
            const root = Reflect.apply(target, thisArg, args);
            try {
              SH.map.set(thisArg, root);
              if (args[0] && args[0].mode === "closed") { SH.closed.add(thisArg); SH.roots.push(root); if (SH.onRoot) SH.onRoot(root); }
            } catch (_) {}
            return root;
          }
        });
      }
    }
  } catch (_) {}
  // v27: remember which elements the PAGE gave a click handler (addEventListener). Icons wrapped in a plain div with a
  // JS handler have no tag, role or cursor that says "button"; this is the only reliable sign.
  try {
    if (!g.__ddgClicky) g.__ddgClicky = new WeakSet();
    const origAdd = EventTarget.prototype.addEventListener;
    if (!g.__ddgAddPatched) {
      g.__ddgAddPatched = true;
      // a Proxy keeps the native look (name, length, toString "[native code]") that bot checks compare
      EventTarget.prototype.addEventListener = new Proxy(origAdd, {
        apply: function (target, thisArg, args) {
          try {
            const type = args[0];
            if (thisArg && thisArg.nodeType === 1 && /^(click|pointerdown|pointerup|mousedown|mouseup|touchstart|touchend)$/.test(type)) g.__ddgClicky.add(thisArg);
          } catch (_) {}
          return Reflect.apply(target, thisArg, args);
        }
      });
    }
  } catch (_) {}

  const CFG = { TOASTS: true, OUTBOX_MAX: 200, PUMP_MS: 300, TAP_MAX_MS: 800, MOVE_PX: 12, SCROLL_DRIFT_PX: 4, SCROLL_MIN_PX: 8, POINTER_SCAN_DEPTH: 6 };

  // ---- re-injection: only skip when we are really bound to THIS document ----
  const prev = g.__ddgRecorderState;
  if (prev && prev.active && prev.doc === document && prev.listeners.length > 0) {
    log("already active on this document, skipping re-install (" + prev.version + ")");
    return;
  }
  const carriedPause = !!(prev && prev.isPaused);
  if (prev && typeof prev.stop === "function") { try { prev.stop(); } catch (_) {} }

  const S = {
    version: VERSION, doc: document, active: false, isPaused: carriedPause,
    listeners: [], outbox: [], pumpTimer: null, watchdog: null, styleEl: null, onReady: null, stop: null,
    captured: 0, ignored: 0, rebinds: 0, frameCaptured: 0, patched: false, seq: 0, pending: new Map(),
  };

  let lastTarget = null;
  // ======== dropdowns: ONE model (automation_dropdown.js) ========
  // A tap on a candidate control starts ONE session. What appears within 1.5 s decides: a popup of values (it owns every tap inside it),
  // a navigation (the whole next page is the popup), or nothing (an ordinary click). The session resolves a pick exactly once:
  // short list -> the step becomes a CHOICE that remembers the value; long list -> the step stays a FIELD typed by the popup's content.
  const DD = g.__ddgDD;
  if (!DD) { warn("automation_dropdown.js is not loaded: the recorder cannot start"); return; }
  const MAX_CHOICE = DD.MAX_CHOICE;
  let fidCounter = 0;
  const FID_BASE = "f" + Date.now().toString(36) + Math.floor(Math.random() * 1e6).toString(36);
  const newFid = function () { return FID_BASE + "-" + (++fidCounter); };
  const DDRECORDED = [];   // v38: the control hosts of the dropdown-like controls recorded in THIS document, in order
  const DDHOSTS = new WeakMap();   // control host -> {fid, ...}: once a popup proved it is a dropdown, opening it again never adds a step
  const FIELDREC = new WeakMap();   // field element -> fid of the step it became
  const FORGOTTEN = new Set();     // fids of steps the person deleted in the HUD: their field / dropdown can be recorded again
  const OTPFID = new WeakMap();    // code-box group -> fid (every box of one code is ONE step)
  let SESSION = null;              // the one open dropdown session
  let SESSION_FID = "";            // the step it belongs to
  let SESSION_EL = null;           // the control it was opened by
  // a list was seen, or the control is not a box one types into (a box for a URL or a name opens no list to search in)
  function pickerOpen(info, el) {
    try { return !!info || (!!el && (!isTextField(el) || el.readOnly)); } catch (_) { return false; }
  }
  let RECENT = null;               // the last control whose tap opened no list we could see
  const GENERIC_TYPE = /^(|text|unknown|clickonly|choice)$/;
  function sendUpdate(meta, op, extra) {
    const upd = Object.assign({ kind: "Update", op: op, fid: meta.fid, cssSelector: meta.css, xpath: meta.xpath, frameHost: meta.frameHost, frameDepth: meta.frameDepth,
      displayLabel: meta.displayLabel, label: meta.displayLabel, ariaLabel: meta.ariaLabel, placeholder: meta.placeholder, seq: ++S.seq }, extra);
    S.pending.set(upd.seq, { el: meta.el, label: op + " " + (extra.chosen || extra.fieldType || "") });
    sendToBridge(upd, meta.el);
  }
  function sendSession(op, meta, extra) {
    sendToBridge(Object.assign({ kind: "Session", op: op, fid: meta.fid, type: meta.type, url: String(location.href).slice(0, 300), css: meta.css, seq: ++S.seq }, extra || {}), meta.el);
  }
  // the popup's content says what the control is (dial codes -> country code, countries, currency codes); only a control that is still generic is retyped
  function typeFromContent(info, meta) {
    if (!GENERIC_TYPE.test(String(meta.type || ""))) return;
    // a control that itself shows "+86" is a dial-code picker whatever its list is made of (names in Chinese, flags only, ...)
    // ... and so is any list opened by the control attached to the phone box: it chooses the calling code
    let beside = false;
    let openerOk = true;
    try { const ot = String(meta.openerText || "").replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\s+/g, " ").trim(); openerOk = !ot || ot.length <= 6 || dialOnly(ot); if (ot && DD.COUNTRY_NAMES.has(DD.norm(ot))) openerOk = false;   // "Italy" is short, but it is a country, not a dial code
      if (meta.el && meta.el.matches && meta.el.matches("button[type=submit],input[type=submit]")) openerOk = false; } catch (_) {}
    try { beside = !!(openerOk && meta.el && (!info.type || info.type === "country") && !isTextField(meta.el) && besidePhoneBox(DD.controlOf(meta.el) || meta.el) && !/\b(country|countries|region)\b/i.test(splitWords(String(meta.displayLabel || meta.ariaLabel || "")))); } catch (_) {}
    const type = ((meta.openerText && dialOnly(meta.openerText)) || beside) ? "countryCode" : info.type;
    if (!type || type === meta.type) return;
    log("popup content says " + type + " (the control was " + (meta.type || "generic") + ")");
    meta.type = type;
    sendUpdate(meta, "retype", { fieldType: type });
  }
  // v38: a list that opens as a PAGE of its own is a new document: the recorder there knows nothing of the tap that opened it. The tab
  // remembers that a picker was tapped (sessionStorage: same tab, same site), so the rows of that page are values, not links to follow.
  // v40: also kept in memory (a frame without storage access, e.g. a sandboxed login frame, throws on sessionStorage), and set when the
  // picker's step is CAPTURED (a picker that is a submit button, like NerdWallet's, never starts a dropdown session).
  let PICKTAP = 0;
  function markPickerTap() {
    PICKTAP = Date.now();
    try { sessionStorage.setItem("__ddgPick", JSON.stringify({ t: PICKTAP })); } catch (_) {}
  }
  function pickerTappedRecently() {
    if (PICKTAP && Date.now() - PICKTAP < 90000) return true;
    try { const o = JSON.parse(sessionStorage.getItem("__ddgPick") || "null"); return !!o && Date.now() - o.t < 90000; } catch (_) { return false; }
  }
  function clearPickerTap() { PICKTAP = 0; try { sessionStorage.removeItem("__ddgPick"); } catch (_) {} }
  // v41: a tap on "Algeria +213" / "American Samoa +1684": a ROW of a country / dial-code list. Judged by the text of the tapped element and of
  // the boxes around it (the name and the code are often two spans of one row), so it works however the page builds its rows.
  const DIAL_ROW_RX = /^[\p{L}][\p{L}\p{M} .,'\u2019()\/&-]{0,60}?\s*[(\[]?\s*\+\s?\d{1,4}\s*[)\]]?$/u;
  function tapIsDialRow(path) {
    try {
      for (let i = 0; i < path.length && i < 7; i++) {
        const n = path[i]; if (!n || n.nodeType !== 1) continue;
        if (/^(INPUT|TEXTAREA|SELECT)$/.test(n.tagName)) return false;
        const t = (n.innerText || n.textContent || "").replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\s+/g, " ").trim();
        if (t.length > 70) break;
        if (DIAL_ROW_RX.test(t)) return true;
      }
    } catch (_) {}
    return false;
  }
  // v45: the search box of a list (placeholder / label / name says search, filter, find): part of the list, never a step
  function isSearchBox(n) {
    try {
      if (!n || n.nodeType !== 1 || !/^(INPUT|TEXTAREA)$/.test(n.tagName)) return false;
      if ((n.type || "").toLowerCase() === "search" || (n.getAttribute("role") || "").toLowerCase() === "searchbox") return true;
      return /\b(search|filter|find)\b/i.test([n.placeholder, n.getAttribute("aria-label"), n.name, n.id].join(" "));
    } catch (_) { return false; }
  }
  let FRAMEPICK = null;   // top document: the last country / code picker captured from a child frame {fh, t}
  // v47: a dial-code picker that offers ONE country (mrd.com: only "South Africa +27") has nothing to choose: it is a choice the moment its
  // list opens, holding that one value. Waiting for a tap on the row left the step as "Country Code" for My Data until a tap got through.
  function loneDialPick(info, meta) {
    try {
      if (meta.chosen || !info || !info.rows || info.rows.length !== 1 || (info.count || 1) > 1) return;
      const t = String(DD.rowText(info.rows[0]) || "").replace(/\s+/g, " ").trim();
      if (t.length > 70 || !/\+\s?\d{1,4}\b/.test(t)) return;
      meta.chosen = t;
      sendUpdate(meta, "choice", { makeChoice: true, chosen: t });
    } catch (_) {}
  }
  // the step was deleted in the HUD: its list session must not live on, or the next pick only "updates" a step that is gone
  function forgetSession(fid) {
    try {
      if (RECENT && RECENT.meta && RECENT.meta.fid === fid) RECENT = null;
      if (SESSION && SESSION_FID === fid) SESSION.end("step deleted");
    } catch (_) {}
  }
  function startSession(el, meta, opts) {
    if (meta && /^(country|countrycode|currency|state|city)/i.test(String(meta.type || meta.fieldType || ""))) markPickerTap();
    if (SESSION) SESSION.end("another control tapped");
    opts = opts || {};
    const host = DD.controlOf(el);
    meta.el = el;
    // search boxes already on screen before this tap cannot be the search box of a list it opens
    const boxesBefore = new Set();
    try { document.querySelectorAll("input,textarea").forEach(function (n) { if (isSearchBox(n) && inputOnScreen(n)) boxesBefore.add(n); }); } catch (_) {}
    if (meta.openerText == null) meta.openerText = DD.valueOf(host);
    log("session start: host=<" + String(host.tagName || "").toLowerCase() + " class=" + String(host.className && host.className.baseVal != null ? host.className.baseVal : host.className || "").slice(0, 40) + "> type=" + (meta.type || "-") + " native=" + (host.tagName === "SELECT"));
    const sess = new DD.Session({
      host: host, type: meta.type, native: host.tagName === "SELECT", log: log, page: !!opts.page, openerUrl: opts.openerUrl, info: opts.info,
      onOpen: function (info) { DDHOSTS.set(host, meta); clearToast(); typeFromContent(info, meta); loneDialPick(info, meta); },
      onResolve: function (r) { const cv = String(r.value || "").replace(/(^|\u2016)\s*trial\s+/gi, "$1").replace(/(^|\u2016)\s*[\u25CB\u25CF\u25EF\u25C9\u2713\u2714\u2610\u2611\u2612]\s*(?=[^\u2016])/g, "$1"); meta.chosen = cv; sendUpdate(meta, "choice", { makeChoice: true, chosen: cv }); },
      onEnd: function (reason, opened) {
        if (SESSION === sess) SESSION = null;
        // a tap that opened nothing we could see: keep the control, a row of a list near it may still be tapped
        RECENT = opened ? null : { meta: meta, el: el, host: host, t: Date.now(), href: location.href, boxesBefore: boxesBefore };
        // a picker that opened nothing YET may still navigate to its list page (a slow network: the page arrives after our 1.5 s are over):
        // the app keeps the session for the next page (it forgets it itself after 45 s or back on the opener page)
        const slowNav = !opened && /^no popup opened/.test(String(reason)) && /^(countryCode|country|state|city|currency)$/.test(String(meta.type || ""));
        if (slowNav) return;
        if (IS_TOP && !opts.page) sendSession("end", meta); else if (opts.page) sendSession("end", meta);
      },
    });
    SESSION = sess;
    SESSION_FID = meta.fid;
    SESSION_EL = el;
    if (IS_TOP && !opts.page && !opts.info) sendSession("open", meta);
  }
  // the list is a page of its own (nerdwallet): the app remembers the control that was tapped, this fresh page continues the session
  function resumePageSession() {
    try {
      const b = g.AutomationBridge;
      const raw = IS_TOP && b && b.pendingSession ? b.pendingSession(location.href) : "";
      if (!raw) return;
      const p = JSON.parse(raw);
      if (!p || !p.fid) return;
      // only a PICKER (a country / code / state / currency control) can have a list page of its own: the "Next" button that was tapped on the
      // previous page, or any other plain control, never hands its page over as a list
      if (!/^(countryCode|country|state|city|currency|choice)$/.test(String(p.type || ""))) { log("session not resumed: the control tapped on the previous page was not a picker (" + (p.type || "generic") + ")"); return; }
      log("session resumed on the list page: fid=" + p.fid + " type=" + p.type + " opener=" + String(p.url).slice(0, 80));
      const meta = { fid: p.fid, type: p.type || "", css: p.css || "", xpath: "", frameHost: "", frameDepth: 0, displayLabel: "", ariaLabel: "", placeholder: "", el: document.body };
      const host = document.createElement("span");   // the opener lives on the previous document: a stand-in that is never visible
      host.style.display = "none";
      startSession(host, meta, { page: true, openerUrl: p.url });
    } catch (e) { warn("resume failed: " + (e && e.message)); }
  }
  let lastDateOpen = null;   // v43: the last box recorded as a date part (Birth year) whose list is open: a row tapped in it is its answer
  let lastTextCap = null;   // v35: the last text box recorded (a year list's search box)
  let lastWheelCol = null, lastWheelAt = 0;
  const wheelSeen = new WeakMap();   // column -> time it was recorded
  const wheelFid = new WeakMap();    // column -> the step made for it (a deleted step leaves the column free again)
  let lastTime = 0;
  let lastFieldContext = "";
  let lastFieldContextAt = 0;
  let highlightedElement = null;
  let highlightedPreviousOutline = "";
  let highlightGeneration = 0;

  const INTERACTIVE =
    'input, textarea, select, button, a, summary, [contenteditable=""], [contenteditable="true"], ' +
    '[role="button"], [role="link"], [role="checkbox"], [role="radio"], [role="switch"], ' +
    '[role="combobox"], [role="textbox"], [role="tab"], [role="menuitem"], [role="option"], ' +
    '[tabindex]:not([tabindex="-1"]), [onclick], ' +
    '[role="spinbutton"], [role="listbox"], [role="option"], [role="treeitem"], [role="menuitemradio"], [aria-haspopup], [aria-expanded], [aria-controls], [data-value], ' +
    '[class*="callingCode"], [class*="calling-code"], [class*="countryDropDown"], [class*="country-code"], ' +
    '[class*="countryCode"], [class*="dial-code"], [class*="dialCode"], [class*="birthday"], [class*="bday"], ' +
    '[class*="date-root"], [class*="date-picker"], [class*="datepicker"], ' +
    '.iti__selected-flag, .iti__selected-country, .iti__flag-container, .PhoneInputCountry, .selected-flag, .flag-dropdown, ' +
    '[data-dial-code], [data-country-code], [data-datepicker], [data-type="fydeos_select"], .choose_value, ' +
    '#selectedCountry, .hwid-selectedCountryName, [id*="selectedCountry"], ' +
    '.MuiSelect-select, .ant-select-selector, .react-select__control';
  const CLICK_INPUT_TYPES = ["submit", "button", "image", "reset"];
  const FIELD_ROLES = ["checkbox", "radio", "switch", "combobox", "textbox"];

  // ---- make disabled controls tappable (lazy: document.head does not exist at document-start) ----
  function ensureStyle() {
    try {
      if (S.styleEl && S.styleEl.isConnected) return true;
      const parent = document.head || document.documentElement;
      if (!parent) return false;
      const el = document.createElement("style");
      el.id = "__automation_recorder_style";
      el.textContent =
        'button:disabled, input:disabled, select:disabled, textarea:disabled, [aria-disabled="true"], [class*="--is-disabled"], [class*="isDisabled"], fieldset:disabled * { pointer-events: auto !important; cursor: crosshair !important; opacity: 0.7 !important; }';
      parent.appendChild(el);
      S.styleEl = el;
      return true;
    } catch (_) { return false; }
  }

  // ---- keyboard blocking: wrapper is chain-safe (scanner may wrap on top of us) ----
  const proto = HTMLElement.prototype;
  const currentFocus = proto.focus;
  const originalFocus = (currentFocus && currentFocus.__ddgOrig) ? currentFocus.__ddgOrig : currentFocus;
  // The keyboard is kept away with inputmode=none (suppressKeyboard). Programmatic focus() is NEVER swallowed: pages open their own
  // lists from it (react-select, combobox widgets), and a list that can not open can not be recorded.
  function wrappedFocus() { return originalFocus.apply(this, arguments); }
  wrappedFocus.__ddgOrig = originalFocus;

  // ---- helpers ----
  function isVisible(el) {
    if (!el || !el.isConnected) return false;
    try {
      const st = window.getComputedStyle(el);
      if (!st || st.display === "none" || st.visibility === "hidden") return false;
      const r = el.getBoundingClientRect();
      return r.width > 0 || r.height > 0 || el.offsetParent !== null || el.getClientRects().length > 0;
    } catch (_) { return false; }
  }

  function isBoxy(el) {
    return !!el && el.tagName === "INPUT" && (el.type === "checkbox" || el.type === "radio");
  }

  // An id that survives a reload. Counters (react-select-3-input, :r5:, ember123, id_17) and hashes change every time.
  function stableId(id) {
    if (!id) return false;
    if (/\d{4,}/.test(id) || /^:/.test(id) || /^\d/.test(id)) return false;
    if (/(^|[-_:.])\d+([-_:.]|$)/.test(id)) return false;       // a whole number between separators
    if (/^(ember|react|radix|headlessui|mui|rc|ui|id|input|field|auto)[-_]?\d+/i.test(id)) return false;
    if (/[a-f0-9]{8,}/i.test(id) && /\d/.test(id)) return false; // hash-like
    return true;
  }

  // The tree an element lives in: the document, or the open shadow root that holds it. A selector is unique only inside its own tree;
  // counting in the document made a field inside a shadow root look like the (different) light-DOM field with the same name.
  let CSS_ROOT = document;
  function rootOf(el) { try { const r = el.getRootNode && el.getRootNode(); return r && r.nodeType === 11 && r.host ? r : document; } catch (_) { return document; } }
  function countMatches(sel) {
    try { return CSS_ROOT.querySelectorAll(sel).length; } catch (_) { return 0; }
  }

  // ---- selectors ----
  // Inside shadow DOM the selector is the chain of hosts and the inner selector, joined with " >>> " (the executor walks it the same way).
  function getCssSelector(el) {
    if (!el || el.nodeType !== 1) return "";
    const parts = [];
    let cur = el, guard = 0;
    while (cur && guard++ < 6) {
      const root = rootOf(cur);
      CSS_ROOT = root;
      parts.unshift(cssWithin(cur));
      cur = root === document ? null : root.host;
    }
    CSS_ROOT = document;
    return parts.join(" >>> ");
  }
  function cssWithin(el) {
    const tag = el.nodeName.toLowerCase();

    if (stableId(el.id)) {
      const s = "#" + CSS.escape(el.id);
      if (countMatches(s) === 1) return s;
    }

    const attrs = ["data-testid", "data-test", "data-cy", "name", "aria-label", "title", "placeholder"];
    for (const a of attrs) {
      const v = el.getAttribute(a);
      if (v && v.length > 1 && v.length < 60 && !/\d{4,}/.test(v)) {
        const s = tag + "[" + a + '="' + CSS.escape(v) + '"]';
        if (countMatches(s) === 1) return s;
      }
    }

    // inside a box with a fixed id ("#state"): "#state input" is shorter and survives layout changes
    try {
      let anc = el.parentElement, hops = 0;
      while (anc && anc !== document.body && hops < 8) {
        if (stableId(anc.id) && countMatches("#" + CSS.escape(anc.id)) === 1) {
          const s1 = "#" + CSS.escape(anc.id) + " " + tag;
          if (countMatches(s1) === 1) return s1;
          const ty = el.getAttribute("type");
          if (ty) { const s2 = s1 + '[type="' + CSS.escape(ty) + '"]'; if (countMatches(s2) === 1) return s2; }
          break;
        }
        anc = anc.parentElement; hops++;
      }
    } catch (_) {}

    const path = [];
    let cur = el;
    while (cur && cur.nodeType === 1 && cur !== document.documentElement) {
      let name = cur.nodeName.toLowerCase();
      if (stableId(cur.id) && countMatches("#" + CSS.escape(cur.id)) === 1) {
        path.unshift("#" + CSS.escape(cur.id));
        break;
      }
      const parent = cur.parentElement;
      if (!parent) break;
      const sibs = Array.from(parent.children).filter(function (c) { return c.nodeName === cur.nodeName; });
      if (sibs.length > 1) name += ":nth-of-type(" + (sibs.indexOf(cur) + 1) + ")";
      path.unshift(name);
      cur = parent;
    }
    return path.join(" > ");
  }

  function getXPath(el) {
    if (!el || el.nodeType !== 1) return "";
    if (rootOf(el) !== document) return "";   // an XPath cannot enter a shadow root
    if (stableId(el.id) && el.id.indexOf('"') === -1) return '//*[@id="' + el.id + '"]';

    const tag = el.tagName.toLowerCase();
    if (tag === "button" || tag === "a") {
      const text = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
      if (text.length > 0 && text.length < 40 && text.indexOf('"') === -1) {
        return "//" + tag + '[contains(normalize-space(.), "' + text + '")]';
      }
    }

    const path = [];
    let cur = el;
    while (cur && cur.nodeType === 1) {
      let i = 1;
      let sib = cur.previousSibling;
      while (sib) {
        if (sib.nodeType === 1 && sib.nodeName === cur.nodeName) i++;
        sib = sib.previousSibling;
      }
      path.unshift(cur.nodeName.toLowerCase() + "[" + i + "]");
      cur = cur.parentElement;
    }
    return "/" + path.join("/");
  }

  // the words of a <label>, without the control it wraps ("Grade" + <select> with 4 options is "Grade", not "Grade Select 9 10 11 12")
  function captionOf(lab) {
    try {
      if (!lab.querySelector("select,textarea")) return lab.innerText || lab.textContent || "";
      const c = lab.cloneNode(true);
      Array.prototype.forEach.call(c.querySelectorAll("select,textarea,input"), function (n) { n.remove(); });
      return c.textContent || "";
    } catch (_) { return ""; }
  }
  // a box with no label, name or placeholder: the caption written just before it ("Email verification code")
  function captionNear(el) {
    try {
      for (let q = el, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
        if (q !== el && q.querySelectorAll("input:not([type=hidden]),select,textarea").length > 1) break;
        const pv = q.previousElementSibling;
        if (!pv || pv.querySelector("input,select,textarea,button")) continue;
        const t = String(pv.innerText || pv.textContent || "").replace(/\s+/g, " ").replace(/[\s*:]+$/, "").trim();
        if (t.length >= 2 && t.length <= 40) return t;
      }
    } catch (_) {}
    return "";
  }
  // the first option of a <select> when it is a prompt and not a value ("Platform", "Expertise", "Select currency")
  function placeholderOption(sel) {
    try {
      const o = sel.options && sel.options[0];
      if (!o || (o.value !== "" && !o.disabled)) return "";
      const t = String(o.text || "").replace(/\s+/g, " ").replace(/^[\s\-\u2013\u2014*]+|[\s\-\u2013\u2014*.:\u2026]+$/g, "").replace(/^(please\s+)?(select|choose|pick)(\s+(a|an|the|your|one))?\b\s*/i, "").trim();
      return t.length >= 3 && t.length <= 40 && !/^(option|item|none|here|value)$/i.test(t) ? t : "";
    } catch (_) { return ""; }
  }
  function getLabel(el) {
    if (!el) return "";
    let label = "";
    const type = (el.type || "").toLowerCase();
    // a tick box is named by its own words ("Manual Tester", "UFT"), not by the group it sits in
    if ((el.tagName === "INPUT" && type === "checkbox") ||
        (/^(checkbox|switch)$/i.test((el.getAttribute && el.getAttribute("role")) || "") && !(el.innerText || el.textContent || "").trim())) { const own = ownLabelText(el); if (own) return own; }
    if (el.tagName === "SELECT") {
      // v24: never use the option list as a label (it is every option's text).
      let l = el.labels && el.labels.length ? captionOf(el.labels[0]) : "";
      l = l || el.getAttribute("aria-label") || el.getAttribute("title") || placeholderOption(el) || el.getAttribute("name") || el.id || "";
      return l.replace(/\s+/g, " ").trim().slice(0, 100);
    }
    if (el.labels && el.labels.length) {
      label = el.labels[0].innerText || el.labels[0].textContent;
    } else if (el.closest && el.closest("label") && !(el.tagName === "A" || el.tagName === "BUTTON")) {
      const l = el.closest("label");
      label = l.innerText || l.textContent;
    } else {
      label = el.innerText || el.textContent ||
        (el.tagName === "INPUT" && CLICK_INPUT_TYPES.indexOf(type) !== -1 ? el.value : "") ||
        el.getAttribute("aria-label") || el.getAttribute("title") ||
        el.getAttribute("placeholder") || el.getAttribute("name") || el.id;
      if (!label && el.querySelector) {
        const img = el.querySelector("img[alt]");
        if (img) label = img.getAttribute("alt");
      }
      if (!label && (el.tagName === "INPUT" || el.tagName === "TEXTAREA") && CLICK_INPUT_TYPES.indexOf(type) === -1) label = captionNear(el);
    }
    return (label || "").replace(/\s+/g, " ").trim().slice(0, 100);
  }


  // ---- radio groups: ONE decision, a CHOICE that remembers the option; a tick box is named by ITS OWN words ----
  const RADIOGRP = new WeakMap();   // group container -> {fid, meta}: the second tap in a group updates the choice, it never adds a step
  function cleanText(t) { return String(t || "").replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\s+/g, " ").trim(); }
  // the words that belong to a tick box / radio: its <label>, aria-label, the text that follows it, or the text of a wrapper that holds only it
  function ownLabelText(el) {
    try {
      if (!el || el.nodeType !== 1) return "";
      const lab = (el.labels && el.labels[0]) || (el.closest && el.closest("label"));
      if (lab) { const t = cleanText(lab.innerText || lab.textContent); if (t) return t.slice(0, 80); }
      const al = cleanText(el.getAttribute && el.getAttribute("aria-label")); if (al) return al.slice(0, 80);
      const lb = el.getAttribute && el.getAttribute("aria-labelledby");
      if (lb) { const t = cleanText(lb.split(/\s+/).map(function (id) { const n = document.getElementById(id); return n ? n.textContent : ""; }).join(" ")); if (t) return t.slice(0, 80); }
      // text that comes right after the box (up to the next control / line break): <input type=checkbox> Manual Tester
      let out = "", n = el.nextSibling;
      for (let i = 0; n && i < 6; i++, n = n.nextSibling) {
        if (n.nodeType === 3) out += n.textContent;
        else if (n.nodeType === 1) {
          if (/^(INPUT|BR|SELECT|TEXTAREA|BUTTON|P|DIV|TABLE|UL|OL|LI|FIELDSET)$/.test(n.tagName)) break;
          out += " " + (n.textContent || "");
        }
        if (cleanText(out).length > 80) break;
      }
      out = cleanText(out);
      if (out) return out.slice(0, 80);
      // a wrapper that holds only this one box: custom tick boxes (a div / span drawing the box)
      let w = el.parentElement;
      for (let d = 0; w && d < 3 && w !== document.body; d++, w = w.parentElement) {
        if (w.querySelectorAll("input:not([type=hidden]),select,textarea,[role=checkbox],[role=radio],[role=switch]").length !== 1) break;
        const t = cleanText(w.innerText || w.textContent);
        if (t && t.length <= 120) return t.slice(0, 80);
      }
    } catch (_) {}
    return "";
  }
  // every radio of the group the tapped one belongs to (same name, else the nearest container that holds several radios)
  function radioGroupOf(el) {
    try {
      const isR = function (n) { return n && n.nodeType === 1 && ((n.tagName === "INPUT" && (n.type || "").toLowerCase() === "radio") || (n.getAttribute && n.getAttribute("role") === "radio")); };
      if (!isR(el)) return null;
      const root = (el.getRootNode && el.getRootNode()) || document;
      let members = [];
      const nm = el.tagName === "INPUT" ? el.getAttribute("name") : "";
      if (nm) members = Array.prototype.filter.call((el.form || root).querySelectorAll("input[type=radio]"), function (r) { return r.getAttribute("name") === nm; });
      if (members.length < 2) {
        const rg = el.closest && el.closest("[role=radiogroup],fieldset");
        if (rg) members = Array.prototype.filter.call(rg.querySelectorAll("input[type=radio],[role=radio]"), isR);
      }
      if (members.length < 2) {
        for (let q = el.parentElement, d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
          const m = Array.prototype.filter.call(q.querySelectorAll("input[type=radio],[role=radio]"), isR);
          if (m.length >= 2) { members = m; break; }
        }
      }
      if (members.length < 2 || members.indexOf(el) < 0) return null;
      let container = el.parentElement;
      while (container && container !== document.body && !members.every(function (m) { return container.contains(m); })) container = container.parentElement;
      return { members: members, container: container || el.parentElement };
    } catch (_) { return null; }
  }
  function radioGroupLabel(grp, el) {
    try {
      const c = grp.container;
      const lg = c && c.closest && c.closest("fieldset");
      if (lg) { const l = lg.querySelector("legend"); if (l) { const t = cleanText(l.textContent); if (t) return t.replace(/[\s*:]+$/, "").slice(0, 40); } }
      const rg = c && c.closest && c.closest("[role=radiogroup]");
      if (rg) {
        const al = cleanText(rg.getAttribute("aria-label")); if (al) return al.slice(0, 40);
        const lb = rg.getAttribute("aria-labelledby");
        if (lb) { const t = cleanText(lb.split(/\s+/).map(function (id) { const n = document.getElementById(id); return n ? n.textContent : ""; }).join(" ")); if (t) return t.replace(/[\s*:]+$/, "").slice(0, 40); }
      }
      // the words around the options that are not an option: "Gender:", "Years of Experience:"
      let txt = cleanText(c ? (c.innerText || c.textContent) : "");
      // options written with no space between them ("MaleFemale"): take the labels out instead of matching their words
      if (c && c.querySelector && c.querySelector("label input[type=radio]")) {
        const k = c.cloneNode(true);
        Array.prototype.forEach.call(k.querySelectorAll("label,input"), function (n) { n.remove(); });
        const t = cleanText(k.textContent).replace(/[\s*:]+$/, "");
        if (t && t.length <= 40) return t;
      }
      grp.members.map(function (m) { return ownLabelText(m) || cleanText(m.value); }).filter(Boolean).sort(function (a, b) { return b.length - a.length; }).forEach(function (o) {
        txt = txt.replace(new RegExp("(^|\\s)" + o.replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + "(?=\\s|$)", "g"), " ");
      });
      txt = cleanText(txt).replace(/[\s*:]+$/, "");
      if (txt && txt.length <= 40) return txt;
      // a caption in the element just before the group (a table cell, a <label> that is not tied to any option)
      for (let q = c, d = 0; q && d < 3 && q !== document.body; d++, q = q.parentElement) {
        let pv = q.previousElementSibling;
        if (pv && !pv.querySelector("input,select,textarea")) { const t = cleanText(pv.innerText || pv.textContent).replace(/[\s*:]+$/, ""); if (t && t.length <= 40) return t; }
      }
      const nm = el.getAttribute && (el.getAttribute("name") || "");
      if (nm) { const w = nm.replace(/([a-z])([A-Z])/g, "$1 $2").replace(/[_\-\[\].0-9]+/g, " ").trim(); if (w) return w.charAt(0).toUpperCase() + w.slice(1); }
    } catch (_) {}
    return "Option";
  }

  // A label that is only the element's own id / name ("subjectsInput", "react-select-3-input") reads badly: use the caption
  // next to the field, else the id split into words.
  function niceLabel(el, label) {
    try {
      const raw = String(label || "").trim();
      if (!el || !raw) return raw;
      const ids = [el.id, el.getAttribute && el.getAttribute("name")].filter(Boolean);
      const isIdLike = ids.indexOf(raw) >= 0 || /^react-select-\d+/i.test(raw) || /^:r/.test(raw);
      if (!isIdLike) return raw;
      if (el.tagName === "SELECT" && /^[a-z]{3,}$/i.test(raw)) return raw.charAt(0).toUpperCase() + raw.slice(1);
      const near = localContext(el, true);
      if (near && near.length <= 40 && !/^react-select/i.test(near) && !isHeadingText(el, near)) return near;
      const words = raw.replace(/^react-select-\d+-/i, "").replace(/([a-z])([A-Z])/g, "$1 $2").replace(/[_\-.]+/g, " ").replace(/\b(input|field|txt|text)\b/ig, "").replace(/\s+/g, " ").trim();
      return words ? words.charAt(0).toUpperCase() + words.slice(1) : raw;
    } catch (_) { return label; }
  }

  function isHeadingText(el, t) {
    try {
      for (let q = el.parentElement, d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
        const h = q.querySelectorAll("h1,h2,h3,h4");
        for (let i = 0; i < h.length; i++) if (cleanText(h[i].textContent) === cleanText(t)) return true;
      }
    } catch (_) {}
    return false;
  }
  function localContext(el, tight) {
    if (!el || !el.closest) return "";
    const selectors = [
      "label", "fieldset", "[role='group']", "[role='radiogroup']",
      "[data-field]", "[data-testid*='field' i]", "[class*='form-group' i]",
      "[class*='form-field' i]", "[class*='field-wrapper' i]",
      "[class*='input-group' i]", "[class*='MuiFormControl' i]"
    ];
    for (const selector of selectors) {
      try {
        const group = el.closest(selector);
        if (group) {
          const text = (group.innerText || group.textContent || "").replace(/\s+/g, " ").trim();
          if (text && text.length <= 500) return text;
        }
      } catch (_) {}
    }
    // v26: the label that sits NEXT TO this input inside its own wrapper (floating labels, <div>/<span> captions).
    // Climb only while the wrapper still holds exactly this one field; the text of another field never counts.
    try {
      let wrap = el.parentElement;
      for (let depth = 0; wrap && depth < 3; depth++, wrap = wrap.parentElement) {
        if (wrap.querySelectorAll("input:not([type=hidden]),select,textarea,[role=combobox]").length > 1) break;
        const lines = (wrap.innerText || wrap.textContent || "").split(/\n+/).map(function (x) { return x.replace(/\s+/g, " ").trim(); })
          .filter(function (x) { return x && !/^(enter|please|invalid|required|error|must|should|this field)\b|\b(is required|invalid)\b/i.test(x); });
        const joined = lines.join(" ");
        if (joined && joined.length <= 80) return joined;
      }
    } catch (_) {}
    try {
      let node = el;
      for (let depth = 0; node && depth < 3; depth++, node = node.parentElement) {
        let prev = node.previousElementSibling;
        for (let n = 0; prev && n < 2; n++, prev = prev.previousElementSibling) {
          // v26: a previous sibling that contains a field is ANOTHER field's block: stop looking
          if (prev.querySelector && prev.querySelector("input:not([type=hidden]),select,textarea,[role=combobox]")) break;
          const text = (prev.innerText || prev.textContent || "").replace(/\s+/g, " ").trim();
          // v25: a neighbouring error/hint line ("Enter your first name.") describes ANOTHER field
          if (/^(enter|please|invalid|required|error|must|should|this field)\b|\b(is required|invalid)\b/i.test(text)) continue;
          if (text && text.length <= 120) return text;
        }
      }
    } catch (_) {}
    if (tight) return "";
    try {
      const popup = el.closest("[role='dialog'],[role='listbox'],[role='menu'],[aria-modal='true'],[data-radix-popper-content-wrapper],.MuiPopover-root,.MuiMenu-paper,.ant-select-dropdown,.react-select__menu");
      if (popup) return (popup.innerText || popup.textContent || "").replace(/\s+/g, " ").trim().slice(0, 500);
    } catch (_) {}
    return "";
  }

  // ---- v24: structural date-part detection (month / day / year) ----
  const MONTH_RX = /^(jan(uary)?|feb(ruary)?|mar(ch)?|apr(il)?|may|jun(e)?|jul(y)?|aug(ust)?|sep(t(ember)?)?|oct(ober)?|nov(ember)?|dec(ember)?)\b/i;
  function optionTexts(sel) {
    const out = [];
    for (let i = 0; i < sel.options.length; i++) out.push((sel.options[i].text || "").replace(/\s+/g, " ").trim());
    return out;
  }
  function selectShape(sel) {
    if (!sel || sel.tagName !== "SELECT") return "";
    const o = optionTexts(sel).filter(Boolean);
    if (o.length < 10) return "";
    const names = o.filter(function (t) { return MONTH_RX.test(t); }).length;
    if (names >= 12) return "month";
    const nums = o.filter(function (t) { return /^\d{1,4}$/.test(t); }).map(Number);
    if (nums.length >= 10) {
      const max = Math.max.apply(null, nums);
      const min = Math.min.apply(null, nums);
      if (max >= 1000 && min >= 1000) return "year";
      if (max >= 28 && max <= 31 && min <= 1) return "day";
      if (max === 12 && min <= 1) return "month";
    }
    return "";
  }
  function yearInputLike(el) {
    if (!el || el.tagName !== "INPUT") return false;
    const t = (el.type || "text").toLowerCase();
    if (["text", "number", "tel", ""].indexOf(t) === -1) return false;
    const h = [el.name, el.id, el.getAttribute("placeholder"), el.getAttribute("aria-label")].filter(Boolean).join(" ").toLowerCase();
    return /\b(year|yyyy|yy)\b|year$|^year/.test(h) || el.maxLength === 4 && /\bd?o?b\b|birth|year/.test(h);
  }
  function datePartOf(el) {
    let shape = "";
    if (el.tagName === "SELECT") shape = selectShape(el);
    else if (yearInputLike(el)) shape = "year";
    if (!shape) return "";
    // the neighbours first: in a long form the three boxes share no small wrapper of their own
    if (el.tagName === "SELECT") {
      const near = [shape];
      ["previousElementSibling", "nextElementSibling"].forEach(function (dir) {
        for (let n = el[dir]; n && n.tagName === "SELECT"; n = n[dir]) { const sh = selectShape(n); if (!sh) break; near.push(sh); }
      });
      if (near.indexOf("month") !== -1 && near.filter(function (v, i) { return near.indexOf(v) === i; }).length >= 2) return shape;
    }
    let cur = el.parentElement;
    for (let d = 0; cur && d < 5; d++, cur = cur.parentElement) {
      const sels = cur.querySelectorAll("select,input");
      if (sels.length > 12) break;
      const shapes = [];
      for (let i = 0; i < sels.length; i++) {
        const sh = sels[i].tagName === "SELECT" ? selectShape(sels[i]) : (yearInputLike(sels[i]) ? "year" : "");
        if (sh) shapes.push(sh);
      }
      const uniq = shapes.filter(function (v, i) { return shapes.indexOf(v) === i; });
      if (uniq.length >= 2 && uniq.indexOf("month") !== -1) return shape;
    }
    return "";
  }
  // v31: text that is only a dial code: "+86", "CN +86", "(+972)", "🇮🇱 +972 ▾"
  function dialOnly(t) {
    t = String(t || "").replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/[\u25B2-\u25BF\u2304\u02C5\u2228\u2335]/g, "").replace(/\s+/g, " ").trim();
    return /^(?:[A-Za-z]{2,3}\s?)?\(?\+\s?\d{1,4}\)?$/.test(t);
  }
  // v31: a native <select> whose options are mostly dial codes ("Israel (+972)", "+86")
  function selectIsDial(el) {
    try {
      const o = el.options; if (!o || o.length < 4) return false;
      let n = 0, m = 0; for (let i = 0; i < o.length; i++) {
        if (/\+\s?\d{1,4}\b/.test(o[i].text || o[i].label || "")) n++;
        // "Egypt" = 20 can be a dial code, but "Apple" = 2 or a country list keyed by database ids looks the same
        else if (/^\+?\d{1,4}$/.test(o[i].value || "") && /\p{L}{3,}/u.test(o[i].text || o[i].label || "")) m++;
      }
      const need = Math.max(3, o.length * 0.5);
      if (n >= need) return true;
      // numbers in the values alone: only for a list that sits beside the phone box and does not call itself a country list
      let said = ""; try { said = splitWords([getLabel(el), el.name, el.id, el.getAttribute("aria-label")].join(" ")); } catch (_) {}
      return n + m >= need && !/\b(country|countries|nation)\b(?!\s*(calling\s*)?code)/i.test(said) && besidePhoneBox(el);
    } catch (_) { return false; }
  }
  // v31: a control with a flag / dial-code class sitting beside a phone box (the flag-only trigger of intl-tel-input and friends)
  function looksLikeDialPicker(el) {
    for (let q = el, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
      const cls = String(q.getAttribute && q.getAttribute("class") || "") + " " + (q.id || "");
      if (q.querySelector && q.querySelector("input:not([type='hidden']),textarea")) return false;
      if (/(iti__selected|selected-flag|flag-?dropdown|dial|phone-?code|calling-?code|country-?code|prefix)/i.test(cls) && nearPhoneInput(q)) return q;
    }
    return false;
  }
  function selectIsDialSafe(el) { try { return el.tagName === "SELECT" && selectIsDial(el); } catch (_) { return false; } }
  // The control sits in the SAME compact row as the phone box (flag + number). A phone box somewhere in the same big form does not make
  // every dropdown of that form a country-code picker.
  function besidePhoneBox(el) {
    const PH_RX = /phone|mobile|tel\b|手机|手機|电话|電話|号码|號碼|휴대폰|전화/i;
    let q = el.parentElement;
    for (let d = 0; q && d < 3 && q !== document.body; d++, q = q.parentElement) {
      const r = q.getBoundingClientRect();
      if (r.height > 100) return false;
      const ins = q.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='password'])");
      for (let k = 0; k < ins.length && k < 4; k++) {
        const ii = ins[k];
        if (ii.type === "tel" || PH_RX.test((ii.getAttribute("placeholder") || "") + " " + (ii.getAttribute("aria-label") || "") + " " + (ii.getAttribute("name") || "") + " " + (ii.id || ""))) return true;
      }
    }
    return false;
  }
  function nearPhoneInput(el) {
    let cur = el.parentElement;
    const dialText = dialOnly((el.innerText || el.textContent || "").trim());
    const PH_RX = /phone|mobile|tel\b|手机|手機|电话|電話|号码|號碼|휴대폰|전화/i;
    for (let d = 0; cur && d < (dialText || /\+\s?\d{1,4}\s*\)?\s*$/.test(String(el.textContent || "").trim()) ? 6 : 4); d++, cur = cur.parentElement) {
      try {
        const ins = cur.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='password'])");
        for (let k = 0; k < ins.length && k < 6; k++) {
          const ii = ins[k];
          if (PH_RX.test((ii.getAttribute("placeholder") || "") + " " + (ii.getAttribute("aria-label") || "") + " " + (ii.getAttribute("name") || "") + " " + (ii.id || ""))) return true;
        }
      } catch (_) {}
      // a trigger that shows just "+91" is a code picker whenever ANY ordinary box sits beside it (Binance: the box has no phone attributes)
      if (dialText && cur.querySelector("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='password'])")) return true;
      if (cur.querySelector("input[type='tel'],input[autocomplete^='tel'],input[name*='phone' i],input[name*='mobile' i],input[placeholder*='phone' i],input[placeholder*='mobile' i]")) return true;
    }
    return false;
  }

  // "Email/Mobile (without country code)": the words only tell what NOT to type, they are not the country-code picker
  const NOT_CC = /\(?\b(?:without|excluding|exclude|no|not\s+including|minus)\s+(?:the\s+)?(?:country|area|dial(?:l?ing)?|international)\s*(?:calling\s*)?(?:code|prefix)\)?/gi;
  // the short caption just in front of a box (previous sibling text, up to 3 levels out): "Birth year" over a custom select
  function captionBefore(el) {
    let n = el;
    for (let d = 0; n && d < 3 && n !== document.body; d++, n = n.parentElement) {
      let p = n.previousElementSibling;
      for (let k = 0; p && k < 2; k++, p = p.previousElementSibling) {
        if (p.querySelector && p.querySelector("input,select,textarea")) break;
        const t = String(p.innerText || p.textContent || "").replace(/\s+/g, " ").trim();
        if (t && t.length <= 40) return t.toLowerCase();
      }
    }
    return "";
  }
  // Fields with a data type of their own, told by what the box SAYS (label / placeholder, else name / id). Order matters.
  const EXTRA_TYPES = [
    ["cardNumber", /\b(credit |debit )?card (number|no)\b|\bcc ?num(ber)?\b/], ["cardName", /\bname on (the )?card\b|\bcard ?holder\b/],
    ["cardCvv", /\bcvv2?\b|\bcvc\b|\bcard (security|verification) (code|value)\b/], ["cardExpiry", /\bcard (expiry|expiration)\b|\b(expiry|expiration|exp\.?) date\b.*\bcard\b|\bmm ?\/ ?yy\b/],
    ["bankAccount", /\b(bank )?account (number|no)\b/], ["ifsc", /\bifsc\b|\brouting (number|code)\b|\bsort code\b|\bswift( code)?\b|\bbic\b/], ["iban", /\biban\b/], ["upiId", /\bupi( id)?\b/],
    ["walletAddress", /\bwallet address\b/], ["taxId", /\bpan (card|number|no)\b|\btax (id|number)\b|\bgstin?\b|\bvat (number|id)\b/], ["ssn", /\bssn\b|\bsocial security( number)?\b/],
    ["drivingLicense", /\bdriv(ing|er'?s?) licen[cs]e\b/], ["vehicleNumber", /\bvehicle (registration|number|no)\b|\b(licen[cs]e|number) plate\b/],
    ["securityQuestion", /\bsecurity question\b/], ["securityAnswer", /\bsecurity answer\b|\banswer to .{0,20}question\b/],
    ["employeeId", /\bemployee (id|number|code)\b/], ["studentId", /\b(student|enrol?ment|roll) (id|number|no)\b/],
    ["middleName", /\bmiddle name\b/], ["jobTitle", /\bjob title\b|\bdesignation\b/], ["occupation", /\boccupation\b|\bprofession\b/], ["department", /\bdepartment\b/],
    ["experience", /\b(years of )?experience\b/], ["salary", /\bsalary\b|\b(annual|monthly) income\b/], ["education", /\bqualification\b|\beducation level\b|\bhighest (education|degree)\b/],
    ["school", /\b(school|college|university)( name)?\b/], ["maritalStatus", /\bmarital status\b/], ["gender", /\bgender\b|\bsex\b/], ["bloodGroup", /\bblood (group|type)\b/],
    ["language", /\b(preferred |native )?language\b/], ["religion", /\breligion\b/], ["height", /\bheight\b/], ["weight", /\bweight\b/], ["age", /\bage\b/],
    ["apartment", /\baddress (line )?2\b|\bapartment\b|\bapt\.?\b|\bsuite\b|\bflat (no|number)\b/], ["landmark", /\blandmark\b/], ["county", /\bcounty\b|\bdistrict\b/],
    ["linkedin", /\blinked ?in\b/], ["github", /\bgit ?hub\b/], ["twitter", /\btwitter\b/], ["instagram", /\binstagram\b/], ["facebook", /\bfacebook\b/], ["telegram", /\btelegram\b/], ["discord", /\bdiscord\b/], ["skype", /\bskype\b/],
    ["subject", /\bsubject\b/], ["amount", /\bamount\b/], ["quantity", /\bquantity\b|\bqty\b/], ["time", /^(enter |select )?(preferred |arrival |delivery |appointment |start |end )?time\b/],
  ];
  function extraType(el, tag, type, labN) {
    try {
      if ((tag !== "input" && tag !== "select") || /^(checkbox|radio|submit|button|file|image|reset|hidden|email|tel|range|color|date|datetime-local|month|week)$/.test(type)) return "";
      if (tag === "input" && type === "time") return "time";
      const ac = String(el.getAttribute("autocomplete") || "").toLowerCase();
      if (/\bcc-number\b/.test(ac)) return "cardNumber";
      if (/\bcc-name\b/.test(ac)) return "cardName";
      if (/\bcc-csc\b/.test(ac)) return "cardCvv";
      if (/\bcc-exp/.test(ac)) return "cardExpiry";
      const vis = [labN, el.getAttribute("placeholder"), el.getAttribute("aria-label")].filter(Boolean)[0];
      const said = String(vis || splitWords((el.getAttribute("name") || "") + " " + (el.id || ""))).toLowerCase().replace(/[\s*:]+$/, "").trim();
      // a whole sentence is a question, not the name of a field
      if (!said || said.length > 40 || /\?$|\be-?mail\b|\bpassword\b|\bsearch\b|\bcountry\b/.test(said)) return "";
      for (let i = 0; i < EXTRA_TYPES.length; i++) if (EXTRA_TYPES[i][1].test(said)) return EXTRA_TYPES[i][0];
    } catch (_) {}
    return "";
  }

  function classifyCore(el, own, context, freshContext) {
    own = String(own || "").replace(NOT_CC, " "); context = String(context || "").replace(NOT_CC, " "); freshContext = String(freshContext || "");
    const tag = (el.tagName || "").toLowerCase();
    const type = (el.type || "").toLowerCase();
    const role = (el.getAttribute("role") || "").toLowerCase();
    const ac = (el.getAttribute("autocomplete") || "").toLowerCase();
    const c = (own + " " + context + " " + freshContext).replace(/\s+/g, " ").trim();
    if (tag === "input" && /expir|valid (thru|until|till)/.test(c) && (/^(date|month)$/.test(type) || /mm\s*\/\s*yy/.test(c))) return /\bcard\b|mm\s*\/\s*yy/.test(c) ? "cardExpiry" : "unknown";
    // a box that takes a date AND a time (or a month / week) is a date box: its date comes from the dob data
    if (tag === "input" && /^(datetime-local|month|week)$/.test(String(el.getAttribute("type") || "").toLowerCase())) return "dob";

    const ownText = (el.innerText || el.textContent || el.value || "").replace(/\s+/g, " ").trim();
    if (el.id === "selectedCountry" || /hwid-selectedCountryName/i.test(own) || /selectedcountry/i.test(own)) return "country";
    if (el.getAttribute("data-type") === "fydeos_select" || /\bchoose_value\b/.test(own)) {
      // the page labels this box with a caption in front of it ("Birth year"): it is not in the context text, read it here
      try { const cap = captionBefore(el); if (cap) context = (context + " " + cap).trim(); } catch (_) {}
      if (/\b(year|birth year|date of birth|dob|birthday)\b/.test(context + " " + own)) return "dobYear";
      if (/\b(month)\b/.test(context + " " + own)) return "dobMonth";
      if (/\b(day)\b/.test(context + " " + own)) return "dobDay";
      return "dob";
    }
    const dpart = datePartOf(el);
    if (dpart === "month") return "dobMonth";
    if (dpart === "day") return "dobDay";
    if (dpart === "year") return "dobYear";
    {
      // what the PERSON reads (label / placeholder) beats the page's internal name="fullname" attribute
      let labN = ""; try { labN = getLabel(el) || ""; } catch (_) {}
      const readN = (labN + " " + (el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "")).toLowerCase();
      if ((tag === "input" || tag === "textarea") && /\b(nick\s*name|alias|display\s*name|screen\s*name)\b/.test(readN) && !/\b(e-?mail|password)\b/.test(readN)) return "nickname";
      // "Enter your full name", "Enter first & last name": one box for the whole name, not the last name
      if ((tag === "input" || tag === "textarea") && (type === "text" || type === "") &&
          /\bfull\s*name\b|\bfirst(\s*name)?\s*(&|and|\+|\/)\s*(last|family|sur)\s*name\b/.test(readN) &&
          !/father|mother|spouse|guardian|nominee|card|account|company|business/.test(readN)) return "fullName";
      // v47: another person's name, a code, a document number: fields of their own, not "Full Name 2" / "Text 2" / unassigned
      if ((tag === "input" || tag === "textarea" || tag === "select" || el.getAttribute("role") === "combobox") && type !== "password" && type !== "checkbox" && type !== "radio") {
        const said = (readN + " " + splitWords((el.getAttribute("name") || "") + " " + (el.id || ""))).toLowerCase();
        if (/\bfather(?:['\u2019]?s)?\s*(?:full\s*)?name\b|\bname of (?:the )?father\b/.test(said)) return "fatherName";
        if (/\bmother(?:['\u2019]?s)?\s*(?:maiden\s*|full\s*)?name\b|\bname of (?:the )?mother\b/.test(said)) return "motherName";
        if (/\b(?:referr?al|referrer|invite|invitation)\s*(?:code|id)\b/.test(said)) return "referralCode";
        if (/\b(?:promo|coupon|discount)\s*code\b/.test(said)) return "promoCode";
        if (/\bpassport\s*(?:number|no\b|#)/.test(said)) return "passportNumber";
        if (/\b(?:national\s*id|identity\s*(?:card\s*)?(?:number|no\b)|id\s*(?:card\s*)?(?:number|no\b)|aadhaar)/.test(said)) return "idNumber";
        if (/\bnationality\b|\bcitizenship\b/.test(said)) return "nationality";
      }
      const extra = extraType(el, tag, type, labN);
      if (extra) return extra;
      // a date typed into a box: "dd/mm/yyyy", "Start date", "End date", "Check-in"
      const ph0 = String(el.getAttribute("placeholder") || "").trim();
      if ((tag === "input") && (/^(dd|mm|yyyy|yy|d|m)\s*[\/\-.]\s*(dd|mm|yyyy|yy|d|m)(\s*[\/\-.]\s*(dd|mm|yyyy|yy))?$/i.test(ph0) ||
          /\b((start|end|from|to|check[\s-]?in|check[\s-]?out|arrival|departure|issue|expiry|expiration)\s*date|date\s*(from|to)|dates?)\b/.test(readN)) && !/\b(birth|dob)\b/.test(readN) && type !== "password") return "dob";
    }
    const hasPhoneSibling = !!(el.parentElement && el.parentElement.querySelector("input[type='tel'],input[autocomplete^='tel'],input[name*='phone' i]"));
    const isTextInput = tag === "input" || tag === "textarea";
    // a (read-only) box that only holds a dial code: "+91"
    if (isTextInput && type !== "password" && /^\+\s?\d{1,4}$/.test(String(el.value || "").trim())) {
      // "+7" pre-filled in the real phone box (placeholder "+7 000 000 00 00", type=tel, label "Phone") is the number, not a code picker
      const ph = String(el.getAttribute("placeholder") || "");
      const phoneBox = type === "tel" || /\d[\d\s()\-]{6,}/.test(ph) || /\b(phone|mobile|tel|number)\b/i.test(own + " " + ph);
      if (!phoneBox || el.readOnly) return "countryCode";
    }
    if (!isTextInput && role === "combobox" && dialOnly(ownText) && (/\b(phone|mobile|tel)\b/.test(context + " " + own) || hasPhoneSibling)) return "countryCode";
    if (!isTextInput && dialOnly(ownText) && nearPhoneInput(el)) return "countryCode";
    if (tag === "select" && selectIsDial(el)) return "countryCode";
    if (!isTextInput && tag !== "select" && ownText.length <= 40 && /\(?\+\s?\d{1,4}\)?\s*$/.test(ownText) && nearPhoneInput(el)) return "countryCode";
    if (!isTextInput && ownText.length <= 6 && looksLikeDialPicker(el)) return "countryCode";
    // v36: the whole picker is one element and its text is the +NN list itself ("Afghanistan +93 Albania +355 ...", Badoo)
    if (!isTextInput && tag !== "select" && !(el.querySelector && el.querySelector("input:not([type='hidden']),textarea"))) {
      const full = String(el.textContent || "");
      if (full.length < 6000 && (full.match(/\+\s?\d{1,4}(?!\d)/g) || []).length >= 4 && nearPhoneInput(el)) return "countryCode";
    }

    // "Confirm email" / "Re-enter e-mail" / "Retype email address" repeats the e-mail box above it (checked before autocomplete="email")
    {
      const ownW = (" " + own + " ").replace(/([a-z])([A-Z])/g, "$1 $2").replace(/[_\-.]+/g, " ").toLowerCase();
      if ((type === "email" || /\be\s?mail\b/.test(ownW)) && !/\bpassword\b/.test(ownW) &&
          /\b(confirm(?:ation)?|re\s?type|re\s?enter|repeat|verify|again)\b/.test(ownW)) return "confirmEmail";
    }
    {
      // autocomplete="username" (Binance, Google...) holds an e-mail / phone: the visible label decides, never "full name"
      const lab0 = (() => { try { return getLabel(el) || ""; } catch (_) { return ""; } })();
      const lw = (lab0 + " " + (el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "")).toLowerCase();
      if (isTextInput && /\be-?mail\b/.test(lw) && /\b(phone|mobile|tel|number)\b/.test(lw)) return "emailMobile";
      if (isTextInput && ac.includes("username") && !/\b(first|last|full|given|family|sur)\s*name\b/.test(lw)) {
        if (/\be-?mail\b/.test(lw)) return "email";
        if (/\b(phone|mobile|tel)\b/.test(lw)) return "phone";
        return "username";
      }
    }
    if (ac) {
      if (ac.includes("email")) return "email";
      if (ac.includes("tel")) return "phone";
      if (ac.includes("name")) {
        if (ac.includes("given")) return "firstName";
        if (ac.includes("family")) return "lastName";
        return "fullName";
      }
      if (ac.includes("street")) return "address";
      if (ac.includes("postal")) return "zip";
      if (ac.includes("country")) return "country";
      if (ac.includes("bday")) return "dob";
    }
    if (type === "email") return "email";
    if (type === "tel") return "phone";
    if (type === "password") {
      // a masked box is not always a password: "Card Number", "Last 4 Digits SSN", "CVV"... have no data type of their own.
      // Leave those UNASSIGNED so the person names them, instead of calling them password / password 2.
      if (!/\b(password|passcode|passwd|pwd|pass\s*word)\b/.test(own) && ac.indexOf("password") === -1 &&
          /\b(card|account|acct|ssn|social\s*security|security\s*code|cvv|cvc|cid|pin|iban|routing|passport|licen[cs]e|tax\s*id|national\s*id|id\s*number|member(?:ship)?|policy|digits|answer)\b/.test(own)) return "unknown";
      // "Confirm password" / "Re-enter password" / "Repeat password": the box that repeats the one above it
      if (/\b(confirm|re-?\s?enter|re-?\s?type|repeat|verify|again)\b/.test(own + " " + context)) return "confirmPassword";
      return "password";
    }
    if (type === "date") return "dob";
    // v33: an e-mail box is an e-mail box, whatever its class / name / id say ("name" in "email-name" made it a full name)
    if (isTextInput && (type === "email" || ac === "email" || /^\s*e-?mail(\s+address)?\s*\*?\s*$/i.test(el.getAttribute("placeholder") || "") || /^\s*e-?mail(\s+address)?\s*\*?\s*$/i.test(el.getAttribute("aria-label") || ""))) return "email";
    {
      // the visible label / placeholder decides before class names and name="" attributes do
      let lab = ""; try { lab = (getLabel(el) || ""); } catch (_) {}
      const labelish = (lab + " " + (el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "")).toLowerCase();
      if (isTextInput && /\be-?mail\b/.test(labelish) && /\b(phone|mobile|tel|number)\b/.test(labelish)) return "emailMobile";
      if (isTextInput && /\be-?mail\b/.test(labelish) && !/\bname\b/.test(labelish)) return "email";
      const shown = (lab || el.getAttribute("placeholder") || el.getAttribute("aria-label") || "").toLowerCase();
      if (isTextInput && type !== "password" && shown.length <= 40 && /\b(phone|mobile|telephone|tel|whatsapp)\b|手机|手機|휴대폰/.test(shown) &&
          !/\b(e-?mail|user|code|otp|name|model|brand|operator|carrier|type|extension|device|app|password|search)\b/.test(shown)) return "phone";
    }
    if (isTextInput && /\be-?mail\s*(?:\/|\||or|and)\s*(?:mobile|phone|tel)|(?:mobile|phone|tel)\s*(?:\/|\||or)\s*e-?mail/i.test(own + " " + context)) return "emailMobile";
    if (/\b(user\s*name|username|user\s*id|userid|login\s*name|screen\s*name)\b/.test(own) && !/\b(e-?mail|password|phone|mobile|tel)\b/.test(own)) return "username";
    // v38: "Area Code" / 区号 beside a phone box is the dial-code picker (the NOT_CC words above are already removed)
    if ((/\barea\s*code\b|区号|區號|국가번호|국가\s*코드/i.test(own + " " + context)) && (tag !== "input" || el.readOnly || !el.value || /^\+?\d{0,4}$/.test(String(el.value || "").trim())) && nearPhoneInput(el)) return "countryCode";
    if (freshContext === "countryCode" ||
        /\b(country\s*(calling\s*)?code|calling\s*code|dial(?:ling)?\s*code|phone\s*code|international\s*prefix)\b/.test(c) ||
        /\b(iti__selected-flag|countrycode|country-code|dialcode|dial-code)\b/.test(own)) return "countryCode";
    if (/\b(currency|select currency|preferred currency|billing currency|payment currency)\b/.test(c) ||
        /\b(currency|curr|iso-4217)\b/.test(own)) return "currency";

    // v21: a control whose OWN text says country/nation is a country selector.
    // This MUST run before the generic "state|province|region" rule: the label
    // "Country/Region" contains the word "region" and used to be classified as "state".
    if (/\b(country|countries|nation)\b/.test(own) && !/\b(code|prefix)\b/.test(own) &&
        !/\b(date\s*of\s*birth|birth\s*date|birthday|dob)\b/.test(own)) return "country";

    const optionText = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
    const inheritedDob = /\b(dob|date of birth|birth date|birthday)\b/.test(freshContext);
    if (inheritedDob && /^\d{4}$/.test(optionText)) return "dobYear";
    if (inheritedDob && /\b(year|search year)\b/.test(own)) return "dobYear";
    if (/\b(date\s*of\s*birth|birth\s*date|birthday|date\s*picker|calendar|bday|dob)\b/.test(c) ||
        (/\b(year|month|day)\b/.test(c) && /\b(birth|dob|birthday)\b/.test(c))) {
      if (/\b(year|birth year)\b/.test(own) || /^\d{4}$/.test(optionText)) return "dobYear";
      if (/\b(month|birth month)\b/.test(own)) return "dobMonth";
      if (/\b(day|birth day)\b/.test(own)) return "dobDay";
      return "dob";
    }
    if (type === "checkbox" || type === "radio" || role === "checkbox" || role === "radio" || role === "switch") {
      if (/\b(gender|sex|male|female)\b/.test(c)) return "gender";
      // v29: a radio card / segmented tab ("For myself", "Email", "Phone number") is a tap, not a terms box
      if (type === "radio" || role === "radio" || role === "tab") return "clickonly";
      // only a box about terms / consent / newsletters is a "terms" box; "Sports", "Reading", "Music" are plain boxes named by their label
      if (/\b(terms?|conditions?|agree|agreement|accept|privacy|polic(?:y|ies)|consent|i have read|i understand|i confirm|newsletters?|subscribe|subscription|marketing|promotions?|communications?|offers|updates|remember me|keep me|not a robot|i am human|human)\b/.test(c)) return "termscheckbox";
      return "checkbox";
    }
    if (/\b(e-?mail)\b|邮箱|邮件|電郵|電子郵件|이메일/.test(c)) return "email";
    if (/\b(phone|mobile|tel|contact\s*number)\b|手机|手機|电话|電話|号码|號碼|휴대폰|전화/.test(c)) return "phone";
    if (/\b(password|pass)\b|密码|密碼|비밀번호/.test(c)) return "password";
    if (type === "url" || /\b(web\s*site|website|homepage|home\s*page|site\s*url|url|web\s*address)\b/.test(c)) return "website";
    if (/\b(company|organi[sz]ation|business|employer|firm)\b/.test(c)) return "company";
    if (/\b(first|given)\s*name\b|\bfname\b/.test(c)) return "firstName";
    if (/\b(last|family|sur)\s*name\b|\blname\b/.test(c)) return "lastName";
    if (/\b(full\s*name|your\s*name|name)\b/.test(own)) return "fullName";
    // a box for a street address is an Address box, even when it is a big text area (it used to fall to "message")
    if (/\b(street|address|addr)\b|地址|주소/.test(own) && !/\b(e-?mail|ip|web|url)\b/.test(own)) return "address";
    if (/\b(city)\b/.test(c)) return "city";
    if (/\b(state|province|region)\b/.test(c)) return "state";
    if (/\b(zip|postal)\b/.test(c)) return "zip";
    if (/\b(country|nation)\b/.test(c)) return "country";
    if (tag === "textarea" || /\b(message|comment|description)\b/.test(own)) return "message";
    if (tag === "input" && type === "number") return "number";
    if (tag === "input" && type === "search") return "search";
    return "text";
  }

  // ---- v27: pickers whose trigger shows only the current value ("India", "INR") ----
  const COUNTRY_NAMES = DD.COUNTRY_NAMES;
  const CURRENCY_CODES = new Set("AED,AFN,ALL,AMD,ARS,AUD,AZN,BAM,BDT,BGN,BHD,BRL,BWP,BYN,CAD,CHF,CLP,CNY,COP,CRC,CZK,DKK,DZD,EGP,ETB,EUR,GBP,GEL,GHS,HKD,HRK,HUF,IDR,ILS,INR,IQD,IRR,ISK,JMD,JOD,JPY,KES,KGS,KHR,KRW,KWD,KZT,LAK,LBP,LKR,MAD,MDL,MKD,MMK,MNT,MUR,MXN,MYR,NGN,NOK,NPR,NZD,OMR,PEN,PHP,PKR,PLN,PYG,QAR,RON,RSD,RUB,SAR,SEK,SGD,THB,TND,TRY,TWD,TZS,UAH,UGX,USD,UYU,UZS,VES,VND,XAF,XOF,ZAR,ZMW,BTC,ETH,USDT".split(","));
  function knownPickerType(el) {
    try {
      const raw = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
      if (!raw || raw.length > 40) return "";
      const r = el.getBoundingClientRect();
      if (r.width > 520 || r.height > 140) return "";
      let letters = raw.replace(/\([^)]*\)/g, " ").replace(/\+\s*\d+/g, " ").replace(/[^\p{L}\s.'-]/gu, " ").replace(/\s+/g, " ").trim();
      // a stray one-letter token is a chevron / icon glyph ("India v", "INR ^")
      letters = letters.split(" ").filter(function (t, i, a) { return !(t.length === 1 && a.length > 1); }).join(" ");
      const low = letters.toLowerCase().replace(/\.$/, "");
      if (low && COUNTRY_NAMES.has(low)) return "country";
      const toks = letters.split(" ").filter(Boolean);
      if (toks.length === 1 && /^[A-Za-z]{3}$/.test(toks[0]) && CURRENCY_CODES.has(toks[0].toUpperCase()) && toks[0] === toks[0].toUpperCase()) return "currency";
    } catch (_) {}
    return "";
  }
  // something clickable among the ancestors that has a JS click handler but no tag/role/cursor that says so
  function hasClickHandler(el) {
    try {
      if (window.__ddgClicky && window.__ddgClicky.has(el)) {
        const r = el.getBoundingClientRect();
        if (r.width * r.height < (window.innerWidth * window.innerHeight) * 0.4) return true;
      }
      if (typeof el.onclick === "function") return true;
      const ks = Object.keys(el);
      for (let i = 0; i < ks.length; i++) {
        const k = ks[i];
        if (/^__reactProps\$|^__reactEventHandlers\$/.test(k) && el[k] && typeof el[k].onClick === "function") return true;
      }
      if (el._vei && (el._vei.onClick || el._vei.onclick)) return true;
      if (window.jQuery && window.jQuery._data) { const ev = window.jQuery._data(el, "events"); if (ev && ev.click) return true; }
    } catch (_) {}
    return false;
  }

  function splitWords(v) {
    return String(v || "").replace(/([a-z0-9])([A-Z])/g, "$1 $2").replace(/[_\-.:\/]+/g, " ");
  }
  // v36: the search box of a list of years / months / days ("Birth year" on FydeOS): the box IS the date-of-birth part, whatever its
  // placeholder ("Search") says. Decided from the list around it, so no year has to be tapped to record it.
  function searchListDateType(el) {
    try {
      if ((el.tagName || "").toLowerCase() !== "input") return "";
      const hay = ((el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "") + " " + (el.name || "") + " " + (el.type || "")).toLowerCase();
      const looksSearch = /search|filter|find/.test(hay) || el.getAttribute("role") === "combobox";
      if (!looksSearch) return "";
      const page = ((document.body && document.body.innerText) || "").slice(0, 6000).toLowerCase();
      const birthCtx = /\b(birth|born|dob|date of birth|age)\b/.test(page);
      for (let q = el.parentElement, d = 0; q && d < 8 && q !== document.body; d++, q = q.parentElement) {
        const near = (q.innerText || "").slice(0, 400).toLowerCase();
        const m = /\b(birth\s*year|year of birth)\b/.exec(near);
        if (m) return "dobYear";
        if (/\bbirth\s*month\b/.test(near)) return "dobMonth";
        if (/\bbirth\s*day\b/.test(near)) return "dobDay";
        const lv = dateLeaves(q);
        if (lv.length >= 3 && stacked(lv)) {
          const sh = columnShape(lv);
          if (sh && birthCtx) return sh === "year" ? "dobYear" : sh === "month" ? "dobMonth" : "dobDay";
          return "";
        }
      }
    } catch (_) {}
    return "";
  }
  // a verification code drawn as 4-8 same-size boxes in one row (maxlength=1 ...), or one input that says it is a one-time code
  // the words around a row of boxes say a code goes there ("OTP Verification", "Check text messages")
  function codeHeading(box) {
    for (let q = box, d = 0; q && q !== document.body && d < 4; d++, q = q.parentElement) {
      const t = String(q.innerText || "").slice(0, 600);
      if (/\botp\b|verification|one[\s-]?time|code (was )?sent|sent .{0,30}code|check (your )?(text|sms|e-?mail)|enter (the )?code|验证码|驗證碼|인증/i.test(t)) return true;
    }
    return false;
  }
  function otpBoxes(el) {
    try {
      if (!el || el.tagName !== "INPUT") return null;
      const okType = function (x) { return /^(text|tel|number|password|)$/.test(String(x.type || "text").toLowerCase()); };
      if (!okType(el)) return null;
      for (let q = el.parentElement, d = 0; q && q !== document.body && d < 4; d++, q = q.parentElement) {
        const ins = Array.prototype.filter.call(q.querySelectorAll("input"), function (x) { return okType(x) && DD.visible(x); });
        if (ins.length > 8) break;
        if (ins.length < 4 || ins.indexOf(el) < 0) continue;
        const r0 = el.getBoundingClientRect();
        const same = ins.every(function (x) { const r = x.getBoundingClientRect(); return Math.abs(r.width - r0.width) < 6 && Math.abs(r.height - r0.height) < 6 && Math.abs(r.top - r0.top) < 8; });
        if (!same) continue;
        const hint = ins.every(function (x) { return x.maxLength === 1; }) || ins.every(function (x) { return /numeric|decimal|tel/.test(String(x.inputMode || "")) || /one-time-code/.test(String(x.autocomplete || "")); }) ||
          (r0.width <= 80 && ins.every(function (x) { return String(x.placeholder || "").length <= 1 && !(x.labels && x.labels.length); }) && codeHeading(q));
        if (hint) return { boxes: ins, container: q };
      }
    } catch (_) {}
    return null;
  }
  // v48: ONE box for a code that is sent to the person ("SMS code", "Email verification code", "请输入验证码"). Checked before e-mail /
  // phone / confirm rules: "Email verification code" was "Confirm Email". The box's own words decide; the caption beside it only when it has none.
  const CODE_WORDS = /\b(?:verification|verify|confirmation|authentication|activation|security|sms|e-?mail|text message)\s*code\b|\bcode\s+(?:from|sent (?:to|by|via))\b|\bone[\s-]?time\s*(?:code|pass(?:word|code)?|pin)\b|\botp\b|验证码|驗證碼|校验码|校驗碼|動態碼|动态码|인증\s*(?:번호|코드)|認証コード|確認コード|код (?:подтверждения|из смс)|c[oó]digo de (?:verificaci[oó]n|verifica[cç][aã]o|confirmaci[oó]n)|code de (?:v[eé]rification|confirmation)|best[aä]tigungscode|do[gğ]rulama kodu|رمز التحقق/i;
  function codeBox(el) {
    try {
      if (!el || (el.tagName !== "INPUT" && el.tagName !== "TEXTAREA") || !/^(text|tel|number|password|textarea|)$/.test(String(el.type || "").toLowerCase())) return false;
      let lab = ""; try { lab = getLabel(el) || ""; } catch (_) {}
      const said = [lab, el.getAttribute("placeholder"), el.getAttribute("aria-label"), splitWords((el.getAttribute("name") || "") + " " + (el.id || ""))].filter(Boolean).join(" ").trim();
      const bare = [el.getAttribute("placeholder"), el.getAttribute("aria-label"), el.labels && el.labels.length ? lab : ""].filter(Boolean).join("").trim();
      const all = bare ? said : said + " " + localContext(el, true);
      return CODE_WORDS.test(all) && !/\b(card|cvv|cvc|country|area|zip|postal|promo|coupon|referr?al|invit)/i.test(all);
    } catch (_) { return false; }
  }
  function classify(el) {
    try { if (otpBoxes(el) || (el.tagName === "INPUT" && /one-time-code/.test(String(el.autocomplete || el.getAttribute("autocomplete") || "")))) return "otp"; } catch (_) {}
    if (codeBox(el)) return "otp";
    { const sl = searchListDateType(el); if (sl) return sl; }
    const tag = (el.tagName || "").toLowerCase();
    // v36: a link that leaves the page (a search result "Age Calculator - Birthday...") is a click, whatever words its text holds
    if (tag === "a") {
      const hrefA = String(el.getAttribute("href") || "").trim();
      const roleA = (el.getAttribute("role") || "").toLowerCase();
      if (hrefA && !/^(#|javascript:)/i.test(hrefA) && !/^(combobox|listbox|option|menuitem|tab)$/.test(roleA) && !el.hasAttribute("aria-haspopup")) return "";
    }
    const type = (el.type || "").toLowerCase();
    const role = (el.getAttribute("role") || "").toLowerCase();
    const strongParts = [
      getLabel(el), el.name, el.id, el.getAttribute("aria-label"),
      el.getAttribute("placeholder"), el.getAttribute("data-testid"),
      el.getAttribute("data-field"), el.getAttribute("data-value"),
      el.getAttribute("data-type"), el.getAttribute("title")
    ].filter(Boolean).join(" ");
    const classPart = el.getAttribute("class") || "";
    // raw text plus a camelCase/snake_case split ("countrySelect" -> "country select") so \b rules can see the words
    const strong = (strongParts + " " + splitWords(strongParts)).toLowerCase();
    const ownAll = (strongParts + " " + classPart + " " + splitWords(strongParts + " " + classPart)).toLowerCase();
    const buttonLike = tag === "button" || tag === "a" || role === "button" ||
      (tag === "input" && CLICK_INPUT_TYPES.indexOf(type) !== -1);
    const pickerish = role === "combobox" || role === "listbox" || el.hasAttribute("aria-haspopup") ||
      el.hasAttribute("aria-expanded") && /\b(country|code|select|dial)\b/.test(ownAll);
    // popups that really are option lists. A plain dialog/modal is NOT one: every control in a login modal used to
    // inherit the last picker's type from it.
    const listPopup = el.closest && el.closest("[role='listbox'],[role='menu'],[data-radix-popper-content-wrapper],.MuiPopover-root,.MuiMenu-paper,.ant-select-dropdown,.react-select__menu");
    const optionLike = role === "option" || role === "menuitem" || tag === "li" || !!(listPopup && el !== listPopup);
    const canInherit = optionLike && tag !== "input" && tag !== "textarea" && tag !== "select" && tag !== "button";
    const fresh = canInherit && Date.now() - lastFieldContextAt < 15000 ? lastFieldContext : "";

    // v27: a trigger that only shows its current value ("India", "INR") is the country / currency picker
    if (!optionLike && !listPopup && tag !== "input" && tag !== "textarea" && tag !== "select") {
      const kp = knownPickerType(el);
      if (kp) return kp;
    }
    // class names and the surrounding text only describe real FIELDS; a close icon or a button must not
    // inherit "country" from the title of the popup it sits in
    const fieldLike = tag === "input" || tag === "textarea" || tag === "select" || el.isContentEditable ||
      ["textbox", "combobox", "listbox", "searchbox", "spinbutton", "checkbox", "radio", "switch"].indexOf(role) !== -1 ||
      pickerish;
    // 1) the element's own label / name / placeholder, 2) plus its class names, 3) plus its tight surrounding label.
    let r = classifyCore(el, strong + " " + fresh, "", fresh);
    if (r !== "text" || buttonLike && !pickerish) {
      // a plain button never becomes a data field because the form around it talks about dates or phones
      if (buttonLike && !pickerish && ["countryCode", "country", "currency", "dob", "dobYear", "dobMonth", "dobDay", "state"].indexOf(r) !== -1 &&
          !(r === "countryCode" && (/^\+\d{1,4}$/.test((el.innerText || el.textContent || "").replace(/\s+/g, "")) ||
            (String(el.textContent || "").match(/\+\s?\d{1,4}(?!\d)/g) || []).length >= 4 ||
            (/\+\s?\d{1,4}\)?\s*$/.test(String(el.innerText || el.textContent || "").replace(/\s+/g, " ").trim()) && String(el.textContent || "").length <= 60)))) return "text";
      return r;
    }
    if (!fieldLike) return "text";
    r = classifyCore(el, ownAll + " " + fresh, "", fresh);
    if (r !== "text") return r;
    const tight = localContext(el, true).toLowerCase();
    if (!tight) return "text";
    return classifyCore(el, ownAll + " " + tight + " " + fresh, tight, fresh);
  }

  function isTextField(el) {
    if (!el) return false;
    const tag = el.tagName;
    if (tag === "TEXTAREA") return true;
    if (tag === "INPUT") return CLICK_INPUT_TYPES.indexOf((el.type || "").toLowerCase()) === -1 && !isBoxy(el);
    return false;
  }

  // ---- on-screen feedback: the badge sits on the tapped element ----
  let toastEl = null, toastTimer = null;
  function clearToast() {
    try { clearTimeout(toastTimer); if (toastEl && toastEl.parentNode) toastEl.parentNode.removeChild(toastEl); toastEl = null; } catch (_) {}
  }
  // v55: inside the app the messages belong to the recording panel (HUD), not to the page, where a panel at the bottom hid them.
  // The flag is set by the app in front of this script; without it the message is drawn in the page as before.
  function hudNote(msg, color) {
    const note = { t: String(msg).slice(0, 140), c: String(color) };
    if (IS_TOP) { S.note = note; return; }
    try { window.top.postMessage({ __ddgRec: "note", t: note.t, c: note.c }, "*"); } catch (_) {}
  }

  function inApp() {   // a same-origin frame filled from here has no flag of its own: the top page's counts
    if (g.__automationHudNotes) return true;
    try { return !!window.top.__automationHudNotes; } catch (_) { return false; }
  }

  function toast(msg, color, target) {
    if (!CFG.TOASTS) return;
    if (inApp()) { if (!/ ready$/.test(msg)) hudNote(msg, color); return; }   // the panel shows "ready" itself
    try {
      let host = document.body || document.documentElement;
      try { const dlg = document.querySelector("dialog[open], [popover]:popover-open"); if (dlg) host = dlg; } catch (_) {}
      if (!host) return;
      if (toastEl && toastEl.parentNode) toastEl.parentNode.removeChild(toastEl);
      clearTimeout(toastTimer);
      const el = document.createElement("div");
      el.setAttribute("data-automation-hud", "1");
      el.textContent = msg;
      el.style.cssText =
        "position:fixed;z-index:2147483647;top:0;left:0;visibility:hidden;max-width:80vw;" +
        "background:" + color + ";color:#fff;font:700 12px -apple-system,BlinkMacSystemFont,sans-serif;" +
        "padding:5px 10px;border-radius:8px;box-shadow:0 4px 12px rgba(0,0,0,.35);pointer-events:none;" +
        "white-space:nowrap;overflow:hidden;text-overflow:ellipsis;";
      host.appendChild(el);
      const w = el.offsetWidth, hgt = el.offsetHeight;
      let r = null;
      try { r = target && target.getBoundingClientRect ? target.getBoundingClientRect() : null; } catch (_) {}
      let top, left;
      if (r && (r.width || r.height)) {
        top = r.top - hgt + 4;
        if (top < 6) top = r.top + 4;
        left = Math.max(6, Math.min(r.left + 6, window.innerWidth - w - 6));
      } else {
        top = window.innerHeight - 110;
        left = Math.max(6, (window.innerWidth - w) / 2);
      }
      el.style.top = top + "px";
      el.style.left = left + "px";
      el.style.visibility = "visible";
      toastEl = el;
      toastTimer = setTimeout(function () { try { if (el.parentNode) el.parentNode.removeChild(el); } catch (_) {} }, 1600);
    } catch (_) {}
  }

  // ---- keyboard: inputmode=none BEFORE focus so no keyboard flashes up while recording ----
  const kbSaved = new Map();
  function suppressKeyboard(e, doBlur) {
    try {
      if (!S.active || S.isPaused) return;
      const path = pathOf(e);
      const n = Math.min(path.length, 4);
      for (let i = 0; i < n; i++) {
        const el = path[i];
        if (isTextField(el) || el.isContentEditable) {
          if (!kbSaved.has(el)) kbSaved.set(el, el.getAttribute("inputmode"));
          el.setAttribute("inputmode", "none");
          if (doBlur) { try { el.blur(); } catch (_) {} }
          return;
        }
      }
    } catch (_) {}
  }
  // Is this a box for typed text that can be nobody's drop-down (a name, an e-mail, a phone number)? The recorder's own inputmode="none"
  // made every such box look like one, so each tap started a watch over the whole page: slow on big pages, and the next tap was misread.
  function plainTyping(el, type) {
    if (!/^(confirm)?(first ?name|last ?name|middle ?name|full ?name|user ?name|email|emailmobile|password|phone|otp)\d*$/i.test(String(type || ""))) return false;
    try {
      if (el.tagName !== "INPUT" || el.readOnly) return false;
      if (el.getAttribute("role") === "combobox" || el.hasAttribute("aria-haspopup") || el.hasAttribute("aria-autocomplete") || el.hasAttribute("list")) return false;
      return kbSaved.get(el) !== "none";   // the page's OWN inputmode=none is a real sign of a picker
    } catch (_) { return false; }
  }
  function restoreKeyboard() {
    kbSaved.forEach(function (orig, el) {
      try { if (orig === null) el.removeAttribute("inputmode"); else el.setAttribute("inputmode", orig); } catch (_) {}
    });
    kbSaved.clear();
  }

  // ---- delivery: immediate first, outbox only as fallback ----
  function deliver(item) {
    const b = window.AutomationBridge;
    if (!b || !b.onElementRecorded) return false;
    try { b.onElementRecorded(JSON.stringify(item)); return true; }
    catch (e) { S.lastBridgeError = String(e && e.message); warn("bridge call failed:", S.lastBridgeError); toast("\u26A0 bridge call failed", "#DC2626"); return false; }
  }

  function pump() {
    while (S.outbox.length && deliver(S.outbox[0])) S.outbox.shift();
    if (!S.outbox.length && S.pumpTimer) { clearInterval(S.pumpTimer); S.pumpTimer = null; }
  }

  // no ack within ~2.5 s: tell the person, and send the SAME payload (same fid) once more. The engine drops a fid it already stored, so this can never add a second step.
  function watchAck(item, targetEl, resend) {
    if (!item || item.seq == null) return;
    setTimeout(function () {
      try {
        if (!S.pending.has(item.seq) || item.__retried) return;
        item.__retried = true;
        log("NO ACK for seq " + item.seq + " (" + (item.kind || "") + " " + (item.displayLabel || "") + "): sending it again");
        toast("\u26A0 Not saved yet \u2014 retrying", "#DC2626", targetEl);
        resend();
      } catch (_) {}
    }, 2500);
  }
  function sendToBridge(item, targetEl) {
    if (!IS_TOP) {
      // child frame: hand the tap to the top page, which owns the queue Kotlin drains
      try { window.top.postMessage({ __ddgRec: "cap", payload: item }, "*"); }
      catch (e) { toast("\u26A0 cannot reach top page", "#DC2626", targetEl); return; }
      log("sent to top page from frame " + frameKey());
      toast("Captured \u2014 saving\u2026", "#D97706", targetEl);
      watchAck(item, targetEl, function () { try { window.top.postMessage({ __ddgRec: "cap", payload: item }, "*"); } catch (_) {} });
      return;
    }
    if (S.outbox.length >= CFG.OUTBOX_MAX) {
      warn("outbox full, dropping oldest event");
      S.outbox.shift();
    }
    S.outbox.push(item);
    log("queued for native recorder (outbox=" + S.outbox.length + " kind=" + item.kind + ")");
    if (item.kind === "Session") return;   // the dropdown session's own bookkeeping: silent
    toast("Captured \u2014 saving\u2026", "#D97706", targetEl);
    watchAck(item, targetEl, function () { S.outbox.push(item); });
  }

  // ---- target resolution (walks the composed path, so open shadow DOM works) ----
  function describe(el) {
    try {
      let s = el.tagName.toLowerCase();
      if (el.id) s += "#" + el.id;
      return s.slice(0, 60);
    } catch (_) { return "?"; }
  }

  function pathOf(e) {
    const out = [];
    try {
      const p = e.composedPath && e.composedPath();
      if (p && p.length) for (const n of p) if (n && n.nodeType === 1) out.push(n);
    } catch (_) {}
    if (!out.length) {
      let t = e.target;
      if (t && t.nodeType !== 1) t = t.parentElement;
      while (t && t.nodeType === 1) { out.push(t); t = t.parentElement; }
    }
    return out;
  }

  function isPopupShell(el) {
    if (!el || el.nodeType !== 1) return false;
    const role = (el.getAttribute("role") || "").toLowerCase();
    return role === "listbox" || role === "menu" || role === "dialog" ||
      el.hasAttribute("aria-modal") || el.hasAttribute("data-radix-popper-content-wrapper") ||
      el.matches(".MuiPopover-root,.MuiMenu-paper,.ant-select-dropdown,.react-select__menu");
  }

  function isCustomSelectLike(el) {
    if (!el || el.nodeType !== 1) return false;
    return el.matches("[role='combobox'],[aria-haspopup='listbox'],[data-type='fydeos_select'],.choose_value,#selectedCountry,.hwid-selectedCountryName,[id*='selectedCountry'],.MuiSelect-select,.ant-select-selector,.react-select__control");
  }

  function hasWidgetSemantics(el) {
    if (!el || el.nodeType !== 1) return false;
    try {
      const role = (el.getAttribute("role") || "").toLowerCase();
      const cls = (typeof el.className === "string" ? el.className : "").toLowerCase();
      return /^(option|menuitem|menuitemradio|menuitemcheckbox|tab|treeitem|radio|checkbox|switch|combobox|listbox|button|link)$/.test(role) ||
        el.hasAttribute("onclick") || el.hasAttribute("tabindex") ||
        el.hasAttribute("aria-haspopup") || el.hasAttribute("aria-expanded") ||
        el.hasAttribute("aria-controls") || el.hasAttribute("data-value") || el.hasAttribute("data-type") ||
        isCustomSelectLike(el) ||
        /\b(country|region|dropdown|select|option|menu|picker|date|year|month|day|calendar|calling.?code|dial.?code)\b/.test(cls);
    } catch (_) { return false; }
  }


  // ---- v28: a big wrapper (login modal, card) is never "the button" ----
  const NATIVE_CTRL = "input,textarea,select,button,a,summary,label,[role='button'],[role='link']";
  function containerish(el) {
    try {
      if (el.matches("input,textarea,select,button,a,summary,label,[role='button'],[role='link'],[role='checkbox'],[role='radio'],[role='switch'],[role='combobox'],[role='textbox'],[role='option'],[role='tab'],[role='menuitem']")) return false;
      const t = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
      if (t.length > 160) return true;
      const n = el.querySelectorAll(NATIVE_CTRL).length;
      if (n >= 3) return true;
      const r = el.getBoundingClientRect();
      return r.width >= (window.innerWidth || 1) * 0.9 && r.height >= (window.innerHeight || 1) * 0.5;
    } catch (_) { return false; }
  }
  // text that is short enough to be a button caption: the tapped leaf's own text beats a wrapper's whole text
  function shortCaption(label, leaf) {
    label = (label || "").replace(/\s+/g, " ").trim();
    if (label.length <= 50) return label;
    try {
      const t = ((leaf && (leaf.innerText || leaf.textContent)) || "").replace(/\s+/g, " ").trim();
      if (t && t.length <= 50) return t;
    } catch (_) {}
    return label.slice(0, 47) + "…";
  }

  // ---- v28: wheel pickers (day / month / year columns, the centred value is the chosen one) ----
  function dateToken(t) {
    t = (t || "").replace(/\s+/g, " ").trim();
    return t.length > 0 && t.length <= 12 && (/^\d{1,4}$/.test(t) || (MONTH_RX.test(t) && /^[A-Za-z]+\.?$/.test(t)));
  }
  function dateLeaves(root) {
    const out = [];
    let all;
    try { all = root.querySelectorAll("*"); } catch (_) { return out; }
    if (all.length > 2500) return out;
    for (let i = 0; i < all.length; i++) {
      const n = all[i];
      let kidText = false;
      for (let k = 0; k < n.children.length; k++) { if ((n.children[k].textContent || "").trim()) { kidText = true; break; } }
      if (kidText) continue;
      const t = (n.textContent || "").trim();
      if (!dateToken(t)) continue;
      const r = n.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      out.push({ el: n, t: t, cx: r.left + r.width / 2, cy: r.top + r.height / 2 });
    }
    return out;
  }
  function stacked(leaves) {
    if (leaves.length < 3) return false;
    const xs = leaves.map(function (l) { return l.cx; }), ys = leaves.map(function (l) { return Math.round(l.cy); });
    return Math.max.apply(null, xs) - Math.min.apply(null, xs) < 60 && new Set(ys).size >= 3;
  }
  function columnShape(leaves) {
    const ts = leaves.map(function (l) { return l.t; });
    if (ts.some(function (t) { return MONTH_RX.test(t) && /^[A-Za-z]/.test(t); })) return "month";
    const nums = ts.map(Number).filter(function (n) { return !isNaN(n); });
    if (!nums.length) return "";
    const mx = Math.max.apply(null, nums), n = nums.length;
    if (mx >= 1000) return "year";
    if (mx >= 32) return "year";                 // two-digit years (00..99)
    if (mx >= 13) return n >= 13 ? "day" : "";   // 1..31 (or 1..28/30)
    return "";   // 1..12: month or day, decided by the neighbouring columns
  }
  // v29: every element under the finger, so a mask / overlay laid over the wheel does not hide the items under it
  function stackAt(e) {
    const out = [];
    try {
      const pt = (e && e.changedTouches && e.changedTouches[0]) || e;
      if (pt && typeof pt.clientX === "number") {
        const els = document.elementsFromPoint(pt.clientX, pt.clientY) || [];
        for (let i = 0; i < els.length && out.length < 10; i++) out.push(els[i]);
      }
    } catch (_) {}
    return out;
  }
  function wheelDetect(path, e) {
    const cands = path.slice(0, 3).concat(stackAt(e));
    let item = null, col = null, leaves = null;
    for (let ci = 0; ci < cands.length && !col; ci++) {
      const el = cands[ci];
      if (!el || el.nodeType !== 1 || el === document.body || el === document.documentElement) continue;
      if (el.hasAttribute && el.hasAttribute("data-automation-hud")) continue;
      const t = (el.textContent || "").replace(/\s+/g, " ").trim();
      if (t && dateToken(t)) {
        // a single number / month name: climb to the column that holds many of them
        let cur = el.parentElement;
        for (let d = 0; cur && d < 6 && cur !== document.body; d++, cur = cur.parentElement) {
          const lv = dateLeaves(cur);
          if (lv.length >= 3 && stacked(lv)) { col = cur; leaves = lv; item = el; break; }
          if (lv.length >= 3) break;
        }
      } else if (t) {
        // the tap was retargeted to the column itself ("2005 2004 2003 ...") or to a list inside it
        const toks = (el.innerText || t).replace(/\s+/g, " ").trim().split(" ");
        if (toks.length >= 3 && toks.length <= 400 && toks.every(dateToken)) {
          const lv = dateLeaves(el);
          if (lv.length >= 3 && stacked(lv)) { col = el; leaves = lv; item = el; }
        }
      }
    }
    if (!col) return null;
    // the picker must be about a date of birth: text around the column (digits of the column itself do not count)
    let ctx = "", n = col;
    for (let d = 0; n && d < 8 && n !== document.body; d++, n = n.parentElement) {
      const t = (n.innerText || "").replace(/\s+/g, " ");
      if (t.length > 6000) break;
      ctx = t;
    }
    // columns next to this one: leaf groups of the nearest ancestor that holds 2+ columns
    let grp = col.parentElement, groupLeaves = null;
    for (let d = 0; grp && d < 5 && grp !== document.body; d++, grp = grp.parentElement) {
      const lv = dateLeaves(grp);
      if (!lv.length) continue;
      const xs = []; lv.forEach(function (l) { if (!xs.some(function (x) { return Math.abs(x - l.cx) < 40; })) xs.push(l.cx); });
      if (xs.length >= 2) { groupLeaves = lv; break; }
    }
    const cols = [];   // [{cx, leaves, shape}]
    (groupLeaves || leaves).forEach(function (l) {
      let c = cols.filter(function (c) { return Math.abs(c.cx - l.cx) < 40; })[0];
      if (!c) { c = { cx: l.cx, leaves: [], shape: "" }; cols.push(c); }
      c.leaves.push(l);
    });
    cols.sort(function (a, b) { return a.cx - b.cx; });
    cols.forEach(function (c) { c.shape = columnShape(c.leaves); });
    const mine = cols.filter(function (c) { return c.leaves.some(function (l) { return l.el === item || l.el.contains(item) || item.contains(l.el) || col.contains(l.el); }); })[0] || cols[0];
    const hasBirth = /\b(birth|dob|born|date of birth|birthday)\b/i.test(ctx) || (lastFieldContextAt && Date.now() - lastFieldContextAt < 60000 && /dob|birth/.test(lastFieldContext));
    const hasYearCol = cols.some(function (c) { return c.shape === "year"; });
    if (!hasBirth && !(hasYearCol && cols.length >= 2)) return null;
    // ambiguous 1..12 columns: month when day is already taken, otherwise left-to-right day, month, year
    const taken = cols.map(function (c) { return c.shape; }).filter(Boolean);
    const order = ["day", "month", "year"];
    cols.forEach(function (c) {
      if (c.shape) return;
      const free = order.filter(function (o) { return taken.indexOf(o) === -1; });
      c.shape = free.length ? free[0] : "month";
      taken.push(c.shape);
    });
    const shape = mine.shape;
    return { col: col, type: shape === "year" ? "dobYear" : shape === "month" ? "dobMonth" : "dobDay" };
  }

  // the outermost small control whose whole text is a dial code ("+91"), standing next to a phone box
  function dialTriggerOf(start) {
    let best = null, q = start;
    for (let d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
      const t = (q.innerText || q.textContent || "").replace(/\s+/g, " ").trim();
      if (dialOnly(t)) {
        const r = q.getBoundingClientRect();
        if (r.width <= 260 && r.height <= 120 && !q.querySelector("input,textarea") && nearPhoneInput(q)) best = q;
      } else if (t.length > 0) break;
    }
    return best || looksLikeDialPicker(start) || null;
  }
  function resolveTarget(path) {
    let actual = null;
    for (let i = 0; i < path.length; i++) {
      const el = path[i];
      if (el === document.documentElement || el === document.body) break;
      try {
        if (isPopupShell(el)) continue;
        if (el.tagName === "LABEL" && el.control) { actual = el.control; break; }
        if ((el.matches(INTERACTIVE) || hasWidgetSemantics(el)) && !containerish(el)) {
          actual = el;
          if (el.id === "selectedCountry" || /hwid-selectedCountryName/i.test(String(el.className || ""))) {
            let owner = el.parentElement;
            for (let d = 0; owner && d < 3; d++, owner = owner.parentElement) {
              const st = getComputedStyle(owner);
              if (st.cursor === "pointer" || owner.hasAttribute("onclick") || owner.getAttribute("role") === "button") { actual = owner; break; }
            }
          }
          break;
        }
      } catch (_) {}
    }

    if (!actual) {
      const n = Math.min(path.length, CFG.POINTER_SCAN_DEPTH + 3);
      for (let i = 0; i < n; i++) {
        const el = path[i];
        if (!el || el === document.documentElement || el === document.body) break;
        try {
          if (isPopupShell(el)) continue;
          const st = getComputedStyle(el);
          if ((st.cursor === "pointer" || hasWidgetSemantics(el)) && !containerish(el)) { actual = el; break; }
        } catch (_) {}
      }
    }

    // v27: icons (svg/span) inside a control whose handler is plain JS: walk up further, look for a click handler,
    // a pointer cursor, or a button-ish class; never pick something that fills the whole page
    if (!actual) {
      const vw = window.innerWidth || 1, vh = window.innerHeight || 1;
      for (let i = 0; i < Math.min(path.length, 12); i++) {
        const el = path[i];
        if (!el || el === document.documentElement || el === document.body) break;
        try {
          if (isPopupShell(el)) continue;
          const r = el.getBoundingClientRect();
          if (r.width >= vw * 0.95 && r.height >= vh * 0.6) break;
          const cls = (typeof el.className === "string" ? el.className : (el.getAttribute && el.getAttribute("class")) || "").toLowerCase();
          const st = getComputedStyle(el);
          if (hasClickHandler(el) || st.cursor === "pointer" ||
              /(^|[\s_-])(btn|button|icon-?btn|clickable|trigger|toggle)([\s_-]|$)/.test(cls) ||
              /(button|btn|icon)/i.test(el.getAttribute("data-testid") || "") || el.hasAttribute("aria-label") && st.cursor !== "default" && r.width < 120) {
            actual = el; break;
          }
        } catch (_) {}
      }
    }

    if (!actual) {
      for (let i = 0; i < Math.min(path.length, 5); i++) {
        const el = path[i];
        if (!el || el === document.documentElement || el === document.body) break;
        const tag = (el.tagName || "").toLowerCase();
        const text = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
        if ((tag === "li" || tag === "span" || tag === "div") && text.length > 0 && text.length <= 100) {
          const parent = el.parentElement;
          const parentRole = parent && (parent.getAttribute("role") || "").toLowerCase();
          const parentClass = parent && (typeof parent.className === "string" ? parent.className : "").toLowerCase();
          if (tag === "li" || /listbox|menu|country|region|select|option|dropdown|picker/.test(parentRole + " " + parentClass)) {
            actual = tag === "span" && el.parentElement ? el.parentElement : el;
            break;
          }
        }
      }
    }
    // v28: nothing looked clickable but the person tapped it on purpose: a small text or icon leaf is a step, not a skip
    if (!actual) {
      for (let i = 0; i < Math.min(path.length, 3); i++) {
        const el = path[i];
        if (!el || el === document.documentElement || el === document.body || isPopupShell(el)) break;
        try {
          const r = el.getBoundingClientRect();
          if (r.width > (window.innerWidth || 1) * 0.8 || r.height > 160 || r.width < 6 || r.height < 6) continue;
          const tg = (el.tagName || "").toLowerCase();
          const t = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
          const iconish = /^(svg|path|img|i|use|g)$/.test(tg);
          if (iconish) {
            const host = el.closest("svg") ? (el.closest("svg").parentElement || el.closest("svg")) : el;
            const hr = host.getBoundingClientRect();
            actual = hr.width <= 120 && hr.height <= 120 ? host : el;
            break;
          }
          if (t && t.length <= 40 && !containerish(el)) { actual = el; break; }
        } catch (_) {}
      }
    }
    if (!actual) { const wc0 = wrapperControl(path[0]); return wc0 || null; }
    if (!/^(INPUT|TEXTAREA|SELECT|BUTTON|A|LABEL)$/.test(actual.tagName)) { const wc1 = wrapperControl(actual); if (wc1) return wc1; }

    // v30: the flag / "+91" / chevron of a dial-code picker is one control (never the phone box next to it)
    try {
      if (!/^(INPUT|TEXTAREA|SELECT)$/.test(actual.tagName)) {
        const dt = dialTriggerOf(actual);
        if (dt) return dt;
      }
    } catch (_) {}

    // v29: a caption / overlay / wrapper over a text box (floating labels): the step belongs to the one input inside
    try {
      if (!/^(INPUT|TEXTAREA|SELECT|BUTTON|A|LABEL)$/.test(actual.tagName) && !actual.isContentEditable) {
        let w = actual;
        for (let d = 0; w && d < 3 && w !== document.body; d++, w = w.parentElement) {
          const ins = w.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='submit']):not([type='button']),textarea");
          const vis = Array.prototype.filter.call(ins, function (x) { const r = x.getBoundingClientRect(); return r.width > 0 && r.height > 0 && inputOnScreen(x); });
          if (vis.length === 1 && w.querySelectorAll("button,a,select,[role='button']").length === 0) { actual = vis[0]; break; }
          if (vis.length > 1) break;
        }
      }
    } catch (_) {}

    if (actual.tagName !== "A" && actual.tagName !== "BUTTON") {
      const lab = actual.tagName === "LABEL" ? actual : (actual.closest ? actual.closest("label") : null);
      if (lab) {
        const ctl = lab.control || lab.querySelector("input, select, textarea, [role='radio'], [role='checkbox']");
        if (ctl) actual = ctl;
      }
    }
    return actual;
  }

  // A custom tick box / radio is drawn by a wrapper, label or span around a (often hidden) <input type=checkbox|radio>: a tap anywhere on that
  // wrapper is a tap on the box. Only when the wrapper holds exactly ONE such input and no other control.
  function wrapperControl(start) {
    try {
      for (let q = start, d = 0; q && d < 3 && q !== document.body; d++, q = q.parentElement) {
        const r = q.getBoundingClientRect();
        if (r.width > 520 || r.height > 140) return null;
        const boxes = q.querySelectorAll("input[type=checkbox],input[type=radio]");
        if (boxes.length === 1 && !q.querySelector("button,a[href],select,textarea,input:not([type=checkbox]):not([type=radio]):not([type=hidden])")) return boxes[0];
        if (boxes.length > 1) return null;
      }
    } catch (_) {}
    return null;
  }

  // v21: every drop is now visible on screen (grey toast with the reason)
  function ignore(msg, target) {
    S.ignored++;
    log(msg);
    toast(msg.replace(/^IGNORED \(/, "Skipped ("), "#6B7280", target);
  }

  const lastTap = { t: 0, x: -1, y: -1 };
  // ONE physical tap arrives as pointerup, touchend and click. The first of them decides; the others are the same tap. On a busy page the
  // click can arrive AFTER the list closed and land on the control underneath (the State box now showing "Haryana"): it must never become a step.
  const handled = { t: 0, x: -1e9, y: -1e9 };
  function tapPoint(e) {
    try {
      const ct = e.changedTouches && e.changedTouches[0];
      if (ct) return { x: ct.clientX, y: ct.clientY };
      if (typeof e.clientX === "number") return { x: e.clientX, y: e.clientY };
    } catch (_) {}
    return null;
  }
  // v40: a tap that is not a control but may OPEN one ("Referral Code (Optional) v": a collapsed section). If the next box that gets recorded
  // was not on screen when it was tapped, the tap is a step of its own (a click), recorded just before that box: the replay must open
  // the section before it can fill what is inside.
  let plainTap = null;
  function rememberPlainTap(path, pt) {
    try {
      let el = null;
      for (let q = path[0], d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
        const t = (q.innerText || q.textContent || "").replace(/\s+/g, " ").trim();
        if (t.length > 70) break;
        if (q.hasAttribute("aria-expanded") || /^(summary|button)$/i.test(q.tagName) || q.getAttribute("role") === "button" || (t && getComputedStyle(q).cursor === "pointer")) { el = q; if (q.hasAttribute("aria-expanded")) break; }
      }
      if (!el) {   // v45: no pointer cursor / aria on the page's toggle: the nearest short text around the tap
        for (let q = path[0], d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
          const t = (q.innerText || q.textContent || "").replace(/\s+/g, " ").trim();
          if (t && t.length <= 70 && !q.querySelector("input,textarea,select")) el = q; else if (t.length > 70) break;
        }
      }
      if (!el) return;
      const text = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
      if (!text) return;
      // v45: "on screen" means a finger could hit it: a box clipped away by a collapsed section (max-height 0) is laid out but not visible
      const vis = new WeakSet(), all = document.querySelectorAll("input,textarea,select");
      for (let i = 0; i < all.length && i < 400; i++) { if (inputOnScreen(all[i])) vis.add(all[i]); }
      plainTap = { el: el, t: Date.now(), text: text, vis: vis };
    } catch (_) {}
  }
  function openerStepFor(field) {
    try {
      const tp = plainTap; plainTap = null;
      if (!tp || Date.now() - tp.t > 30000 || !tp.el.isConnected || !isTextField(field)) return;
      // v45: the tapped text IS the box's own caption ("Referral Code (Optional)"): it opened it, whatever the box looked like before
      const cap = function (s) { return String(s || "").toLowerCase().replace(/\(.*?\)/g, " ").replace(/[^a-z0-9]+/g, " ").trim(); };
      const sameName = cap(tp.text) && [field.placeholder, field.getAttribute("aria-label"), field.name].some(function (x) { return cap(x) && (cap(x) === cap(tp.text) || cap(x).indexOf(cap(tp.text)) === 0 || cap(tp.text).indexOf(cap(x)) === 0); });
      if (tp.vis.has(field) && !sameName) return;
      const a = tp.el.getBoundingClientRect(), b = field.getBoundingClientRect();
      if (Math.abs(b.top - a.bottom) > 600 && Math.abs(a.top - b.bottom) > 600) return;
      const label = shortCaption(getLabel(tp.el) || tp.text, tp.el) || "Section";
      const pl = {
        fid: newFid(), kind: "ClickNext", tag: tp.el.tagName.toLowerCase(), domType: "", name: "", domId: tp.el.id || "", placeholder: "",
        ariaLabel: tp.el.getAttribute("aria-label") || "", role: (tp.el.getAttribute("role") || "").toLowerCase(), autocomplete: "", contextLabel: tp.text.slice(0, 120),
        cssSelector: getCssSelector(tp.el), xpath: getXPath(tp.el), looksLike: "", frameHost: IS_TOP ? "" : frameKey(), frameDepth: IS_TOP ? 0 : frameDepth(),
        frameUrl: IS_TOP ? "" : String(location.href).slice(0, 200), displayLabel: label, wheel: false, chosen: "", buttonLabel: label, verified: true,
      };
      pl.seq = ++S.seq;
      S.pending.set(pl.seq, { el: tp.el, label: label });
      S.captured++;
      log("CAPTURED (opener of a hidden box):", pl.tag, label);
      sendToBridge(pl, tp.el);
    } catch (_) {}
  }
  // v48: a popup that is closed by tapping the dark area around it. The tap is on no control, so it was dropped and the replay ended with
  // the popup still open. It is a step only when that tap PROVABLY closed it: the full-screen layer tapped is gone a moment later.
  function backdropTap(el, pt) {
    try {
      if (!el || !el.getBoundingClientRect || el === document.body || el === document.documentElement) return false;
      const r = el.getBoundingClientRect(), vw = window.innerWidth || 1, vh = window.innerHeight || 1;
      let layer = false;
      if (el.tagName === "DIALOG") layer = !!el.open && !!pt && (pt.x < r.left || pt.x > r.right || pt.y < r.top || pt.y > r.bottom);   // ::backdrop
      else { const st = getComputedStyle(el); layer = (st.position === "fixed" || st.position === "absolute") && r.width >= vw * 0.9 && r.height >= vh * 0.8; }
      if (!layer) return false;
      const css = getCssSelector(el), xpath = getXPath(el);
      const gone = function () {
        if (!el.isConnected) return true;
        if (el.tagName === "DIALOG") return !el.open;
        const s2 = getComputedStyle(el);
        return !DD.visible(el) || s2.opacity === "0" || s2.pointerEvents === "none";
      };
      let tries = 0;
      const check = function () {
        if (!S.active) return;
        if (!gone()) { if (++tries < 3) setTimeout(check, 400); else ignore("IGNORED (tap): the layer stayed: not a popup that closes on an outside tap", null); return; }
        const label = "Close popup";
        const pl = {
          fid: newFid(), kind: "ClickNext", tag: el.tagName.toLowerCase(), domType: "", name: "", domId: el.id || "", placeholder: "",
          ariaLabel: el.getAttribute("aria-label") || "", role: (el.getAttribute("role") || "").toLowerCase(), autocomplete: "", contextLabel: label,
          cssSelector: css, xpath: xpath, looksLike: "", frameHost: IS_TOP ? "" : frameKey(), frameDepth: IS_TOP ? 0 : frameDepth(),
          frameUrl: IS_TOP ? "" : String(location.href).slice(0, 200), displayLabel: label, wheel: false, chosen: "", buttonLabel: label, verified: true,
        };
        pl.seq = ++S.seq;
        S.pending.set(pl.seq, { el: el, label: label });
        S.captured++;
        log("CAPTURED (tap outside a popup that closed it):", pl.tag);
        sendToBridge(pl, el);
      };
      setTimeout(check, 350);
      return true;
    } catch (_) { return false; }
  }
  // the boxes on screen when the last tap landed, and whether that tap was on a button or a link
  let tapSnap = null;
  function snapInputs(target) {
    try {
      const vis = new WeakSet(), all = document.querySelectorAll("input,textarea");
      for (let i = 0; i < all.length && i < 400; i++) { if (inputOnScreen(all[i])) vis.add(all[i]); }
      const el = target && target.nodeType === 1 ? target : target && target.parentElement;
      tapSnap = { t: Date.now(), vis: vis, button: !!(el && el.closest && el.closest("button,a,[role=button],input[type=submit],input[type=button]")) };
    } catch (_) {}
  }
  function inputOnScreen(inp) {
    try {
      const r = inp.getBoundingClientRect();
      if (r.width < 2 || r.height < 2) return false;
      const cs = getComputedStyle(inp);
      if (cs.visibility === "hidden" || cs.display === "none") return false;
      const x = r.left + r.width / 2, y = r.top + r.height / 2;
      if (x < 0 || y < 0 || x > innerWidth || y > innerHeight) return true;   // off screen but laid out: a real box
      const top = document.elementFromPoint(x, y);
      return !top || top === inp || inp.contains(top) || floatingCaption(inp, top, x, y);
    } catch (_) { return true; }
  }
  // A floating label drawn ON the box ("Enter your phone number *" over an empty input) does not hide the box: it is in the box's own small
  // wrapper and holds no control. A box clipped away by a collapsed section is not one of these.
  function floatingCaption(inp, top, x, y) {
    try {
      const wrap = inp.parentElement;
      if (!wrap || !wrap.contains(top) || wrap.getBoundingClientRect().height > inp.getBoundingClientRect().height + 40) return false;
      if (top.closest("button,a,input,select,textarea,summary,[role=button],[aria-expanded]") || top.querySelector("button,a,input,select,textarea")) return false;
      for (let q = wrap, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
        if (/(hidden|clip)/.test(getComputedStyle(q).overflow + getComputedStyle(q).overflowY)) {
          const c = q.getBoundingClientRect();
          if (x < c.left || x > c.right || y < c.top || y > c.bottom) return false;
        }
      }
      return true;
    } catch (_) { return false; }
  }
  function processEvent(e, src) {
    try {
      if (!S.active) return;
      if (S.isPaused) { ignore("IGNORED (" + src + "): recorder paused"); return; }
      if (src !== "focusin") {
        const pt = tapPoint(e), nowG = Date.now();
        if (pt) {
          if (nowG - handled.t < 900 && Math.abs(pt.x - handled.x) <= 16 && Math.abs(pt.y - handled.y) <= 16) { S.ignored++; log("IGNORED (" + src + "): the same tap, already handled"); return; }
          handled.t = nowG; handled.x = pt.x; handled.y = pt.y;
        }
      }

      const path = pathOf(e);
      if (!path.length) { ignore("IGNORED (" + src + "): no target"); return; }
      for (let i = 0; i < path.length; i++) {
        if (path[i].hasAttribute && path[i].hasAttribute("data-automation-hud")) { S.ignored++; log("IGNORED (" + src + "): HUD tap"); return; }
      }

      if (src !== "focusin") snapInputs(path[0]);
      // v30: a focus that the page moved by itself (tapping the "+91" picker focuses the phone box) is not a tap on that box
      if (src === "focusin") {
        const ft = e.target;
        let inside = false;
        if (ft && ft.getBoundingClientRect && Date.now() - lastTap.t < 600) {
          const r = ft.getBoundingClientRect();
          inside = lastTap.x >= r.left - 8 && lastTap.x <= r.right + 8 && lastTap.y >= r.top - 8 && lastTap.y <= r.bottom + 8;
        }
        // v47: ONLY a tap on the box itself records it. A box the page focuses on its own (the email box of a popup that just opened, the
        // next page of a sign-up, a section that just unfolded) is not a step yet: it becomes one when the person taps it.
        // A box that was not on screen when a BUTTON was tapped was not tapped either, even when it appears under the finger.
        if (inside && tapSnap && tapSnap.button && Date.now() - tapSnap.t < 3000 && !tapSnap.vis.has(ft)) inside = false;
        if (!inside) { S.ignored++; log("IGNORED (focusin): focus not caused by a tap on it"); return; }
      }

      // v29: the tap on the frame element itself (the real tap is recorded inside the frame)
      if (path[0] && /^(IFRAME|FRAME)$/.test(path[0].tagName || "")) { S.ignored++; log("IGNORED (" + src + "): frame element"); return; }

      // an open dropdown session owns every tap inside its popup (row, search box, index letter, close) and the control itself.
      // A tap outside ends the session and is an ordinary tap: nothing outside an open list is ever swallowed.
      // a tap that only closes a dropdown list is not a step. A session that is still waiting to see a list is not one: the tap may be
      // closing a dialog that the same button opened (its backdrop)
      const hadSession = !!SESSION && SESSION.state === "open";
      if (SESSION) {
        const who = SESSION.owner(path);
        if (who === "popup") {
          const r = SESSION.tap(path);
          ignore("IGNORED (" + src + "): " + (r.row ? "a value of the dropdown list" : "inside the dropdown list"), path[0]); return;
        }
        if (who === "host") { S.ignored++; log("IGNORED (" + src + "): the dropdown control again (same step)"); return; }
        if (SESSION) SESSION.end("tap outside the popup");   // owner() may have just ended it (the list had closed)
      }
      if (!SESSION && RECENT && Date.now() - RECENT.t < 90000 && RECENT.meta && RECENT.el && RECENT.el.isConnected) {
        // the list opened after the control's session gave up (slow page): its rows are still values, not new steps
        const inf = DD.listAround(path[0], RECENT.host, { startHref: RECENT.href, type: RECENT.meta.type });
        if (inf) {
          log("a tap on a row of a list that opened late: back to the control's session");
          const rc = RECENT; RECENT = null;
          startSession(rc.el, rc.meta, { info: inf });
          const who2 = SESSION && SESSION.owner(path);
          if (who2 === "popup") { const r2 = SESSION.tap(path); ignore("IGNORED (" + src + "): " + (r2.row ? "a value of the dropdown list" : "inside the dropdown list"), path[0]); return; }
        }
      }

      // v41: a picker was tapped a moment ago in this document and this tap is on a "<country> +<code>" row: a value of its list, not a step
      if (!SESSION && src !== "focusin" && pickerTappedRecently() && tapIsDialRow(path)) { ignore("IGNORED (" + src + "): a row of the country / code list opened by the picker just tapped", path[0]); return; }

      // a value of a long list of countries / codes / currencies whose session is gone: not a step
      if (!SESSION && path[0] && DD.dataListRow) {
        const afterPicker = pickerTappedRecently();
        if (DD.dataListRow(path[0], afterPicker)) { if (afterPicker) clearPickerTap(); ignore("IGNORED (" + src + "): a value of a long list of countries / codes / currencies", path[0]); return; }
        if (afterPicker) clearPickerTap();   // the next tap was not a row of that list: the picker is done
      }

      let wheel = null;
      try { wheel = wheelDetect(path, e); } catch (_) {}
      let actual = wheel ? wheel.col : resolveTarget(path);
      let dialTrigger = false;
      // v30: the flag, the "+91" text or the chevron of a dial-code picker: the picker is the whole "+91 v" control
      if (actual && !wheel) {
        try {
          const atag0 = (actual.tagName || "").toLowerCase();
          if (atag0 !== "input" && atag0 !== "textarea") {
            let best = null, q = actual;
            for (let d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
              const t = (q.innerText || q.textContent || "").replace(/\s+/g, " ").trim();
              if (dialOnly(t)) {
                const r = q.getBoundingClientRect();
                if (r.width <= 260 && r.height <= 120 && !q.querySelector("input,textarea") && nearPhoneInput(q)) best = q;
              } else if (t.length > 0) break;
            }
            if (!best) best = looksLikeDialPicker(actual);
            if (best) { actual = best; dialTrigger = true; }
          }
        } catch (_) {}
      }

      // v29: a floating label / wrapper tapped instead of its input (Vinted "Email", "Username"): use the one input inside
      if (actual && !wheel && !dialTrigger) {
        try {
          const atag = (actual.tagName || "").toLowerCase();
          const arole = (actual.getAttribute("role") || "").toLowerCase();
          if (!/^(input|textarea|select|button|a|summary|label)$/.test(atag) && !/^(button|link|tab|radio|checkbox|switch|combobox|option|menuitem)$/.test(arole) &&
              !actual.isContentEditable && !actual.hasAttribute("aria-haspopup")) {
            const at = (actual.innerText || actual.textContent || "").replace(/\s+/g, " ").trim();
            let w = actual;
            if (/\+\s?\d{1,4}/.test(at) || selectIsDialSafe(actual)) w = null;   // a dial code is never a label of the phone box
            for (let d = 0; w && d < 4 && w !== document.body; d++, w = w.parentElement) {
              const ins = w.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='submit']):not([type='button']),textarea");
              if (ins.length === 1) {
                // v42: the one input inside is NOT on screen (a collapsed section: "Referral Code (Optional) v"): this tap OPENS it, it is
                // not a tap on the box. Leave the tap as it is (a click on the header); the box is recorded when it takes focus.
                if (!inputOnScreen(ins[0])) break;
                const wr = w.getBoundingClientRect();
                if (wr.height <= 160 && at.length <= 40 && (ins[0].contains(actual) || w.contains(actual))) {
                  const nb = w.querySelectorAll("button,a,[role='button'],select").length;
                  if (nb <= 1) actual = ins[0];
                }
                break;
              }
              if (ins.length > 1) break;
            }
          }
        } catch (_) {}
      }
      // v46: a tap on the CAPTION of a box that is not on screen ("Referral Code (Optional) v": the caption is a label of the collapsed box) opens the
      // box, it is not a tap on the box: the click on the caption is the step, the box becomes the next one when it is tapped
      if (src !== "focusin" && actual && isTextField(actual) && !path.slice(0, 8).some(function (n) { return n === actual; }) && !inputOnScreen(actual)) {
        rememberPlainTap(path);
        ignore("IGNORED (" + src + "): a tap on the caption of a box that is not on screen: it opens the box (" + describe(path[0]) + ")", path[0]);
        return;
      }
      if (actual && isSearchBox(actual) && (pickerOpen(SESSION && SESSION.info, SESSION && SESSION_EL) || pickerTappedRecently() || (RECENT && Date.now() - RECENT.t < 90000 && !(RECENT.boxesBefore && RECENT.boxesBefore.has(actual)) && pickerOpen(null, RECENT.meta && RECENT.meta.el)))) { ignore("IGNORED (" + src + "): the search box of the list a picker just opened", actual); return; }
      if (!actual && src !== "focusin" && !hadSession && backdropTap(path[0], tapPoint(e))) return;
      if (!actual) { if (src !== "focusin") rememberPlainTap(path); ignore("IGNORED (" + src + "): no interactive target, tapped " + describe(path[0]), path[0]); return; }
      // Hidden / not-visible / grayed fields ARE recorded: the replay gives them a value and enables them. Only a plain
      // <input type=hidden> (no field a person could fill) and elements that are gone are skipped.
      if (!actual.isConnected || (actual.tagName === "INPUT" && (actual.type || "").toLowerCase() === "hidden")) { ignore("IGNORED (" + src + "): hidden input " + describe(actual), actual); return; }

      const now = Date.now();
      if (actual === lastTarget && now - lastTime < (isTextField(actual) ? 1200 : 500)) { return; }
      lastTarget = actual;
      lastTime = now;

      const tag = actual.tagName.toLowerCase();
      const type = (actual.type || "").toLowerCase();
      const role = (actual.getAttribute("role") || "").toLowerCase();
      const semanticField = FIELD_ROLES.indexOf(role) !== -1 ||
        actual.matches("[aria-haspopup='listbox'],[aria-autocomplete],[data-datepicker],[data-date-picker],[data-type='fydeos_select'],.choose_value,#selectedCountry,.hwid-selectedCountryName,[id*='selectedCountry'],[class*='date-picker'],[class*='datepicker'],[class*='MuiSelect'],[class*='ant-select'],[class*='react-select']") || isCustomSelectLike(actual);
      // A long list of years with a SEARCH box on top (FydeOS "Birth year"): the box already recorded is the field; the row tapped is its
      // answer, not a "date wheel". Turn that box into the Birth Year field and record no second step.
      if (wheel && lastTextCap && now - lastTextCap.t < 90000 && lastTextCap.el && lastTextCap.el.isConnected) {
        try {
          const sb = lastTextCap.el;
          const hay = ((sb.getAttribute("placeholder") || "") + " " + (sb.getAttribute("aria-label") || "") + " " + (sb.name || "") + " " + (sb.type || "")).toLowerCase();
          let samePopup = false;
          for (let q = sb.parentElement, d = 0; q && d < 8 && q !== document.body; d++, q = q.parentElement) if (q.contains(actual)) { samePopup = true; break; }
          if ((/search|filter|find/.test(hay) || sb.getAttribute("role") === "combobox") && samePopup) {
            const t = wheel.type === "dobYear" || wheel.type === "dobMonth" || wheel.type === "dobDay" ? wheel.type : "dobYear";
            const upd = { kind: "Update", op: "retype", fid: lastTextCap.fid, fieldType: t, cssSelector: lastTextCap.css, xpath: lastTextCap.xpath, frameHost: lastTextCap.frameHost, frameDepth: lastTextCap.frameDepth, seq: ++S.seq };
            S.pending.set(upd.seq, { el: sb, label: "retype " + t });
            sendToBridge(upd, sb);
            lastTextCap = null;
            ignore("IGNORED (" + src + "): a row of the list that belongs to the search box above it", actual);
            return;
          }
        } catch (_) {}
      }
      // v43: the box that was just recorded as "Birth year" opened a list of years: the year tapped in it is the answer, not a second step
      if (wheel && lastDateOpen && now - lastDateOpen.t < 90000 && lastDateOpen.type === wheel.type && lastDateOpen.el.isConnected && !lastDateOpen.el.contains(actual)) {
        ignore("IGNORED (" + src + "): a row of the list opened by the " + lastDateOpen.type + " box just recorded", actual);
        return;
      }
      if (wheel) {
        if (!FORGOTTEN.has(wheelFid.get(actual)) && ((lastWheelCol === actual && now - lastWheelAt < 30000) || (wheelSeen.get(actual) && now - wheelSeen.get(actual) < 120000))) { ignore("IGNORED (" + src + "): same wheel tapped again", actual); return; }
        lastWheelCol = actual; lastWheelAt = now; wheelSeen.set(actual, now);
      }
      let inferredType = wheel ? wheel.type : classify(actual);
      // the opener shows "+NN" beside a phone box: it is the country code, whatever its label says ("Area Code")
      if (!wheel && inferredType !== "countryCode" && !isTextField(actual) && actual.tagName !== "SELECT") {
        try {
          // the flag, the +NN text and the chevron are one control: judge the whole wrapper, not the piece that was touched
          const hh0 = DD.controlOf(actual), hostT = hh0 && hh0 !== actual ? hh0 : actual;
          const ot0 = ((hostT.innerText || hostT.textContent || "") || DD.valueOf(hostT)).replace(/\s+/g, " ").trim();
          if (ot0.length <= 14 && /^(?:[^\d+\s]{0,6}\s?)?\+\s?\d{1,4}\)?(?:\s?[^\d\s]{0,2})?$/.test(ot0) && (nearPhoneInput(hostT) || nearPhoneInput(actual))) { log("classify: +NN opener beside a phone box -> countryCode (was " + inferredType + ")"); inferredType = "countryCode"; }
        } catch (_) {}
      }
      // v32: a button / box that opens a calendar ("Pick a date") is a date of birth, never a choice
      if (!wheel && tag !== "select" && !isTextField(actual) && (inferredType === "text" || inferredType === "unknown" || inferredType === "")) {
        let dateTrig = false;
        const realLink = tag === "a" && /^(https?:|\/)/i.test(String(actual.getAttribute("href") || "").trim()) && !actual.hasAttribute("aria-haspopup");
        if (!realLink) try {
          const lbl = ((actual.innerText || actual.textContent || "") + " " + (actual.getAttribute("aria-label") || "") + " " + (actual.getAttribute("placeholder") || "") + " " + (actual.getAttribute("class") || "") + " " + (actual.id || "")).toLowerCase();
          if (/\b(date|dob|birth|birthday|calendar|datepicker|date-picker)\b/.test(lbl) || /(date|calendar)/.test(lbl)) dateTrig = true;
          else if (actual.querySelector && actual.querySelector("[class*='calendar' i],[class*='date' i],[data-icon*='calendar' i],[aria-label*='calendar' i]")) dateTrig = true;
          else if (actual.matches("[data-datepicker],[data-date-picker],[class*='datepicker' i],[class*='date-picker' i]")) dateTrig = true;
        } catch (_) {}
        if (dateTrig) inferredType = "dob";
      }
      // a radio of a GROUP (Gender, Years of Experience): the group is ONE choice step that remembers the option; tapping another option
      // replaces it (an update, never a new step). A lone radio / radio card stays an ordinary tap.
      let radioGrp = null, radioOption = "";
      if (!wheel && (type === "radio" || role === "radio")) {
        radioGrp = radioGroupOf(actual);
        if (radioGrp) {
          radioOption = ownLabelText(actual) || cleanText(actual.value || "") ||
            (actual.getAttribute("role") === "radio" ? cleanText(actual.textContent).slice(0, 80) : "");   // a button that is a radio
          const prevG = RADIOGRP.get(radioGrp.container);
          if (prevG && !FORGOTTEN.has(prevG.fid) && radioOption) {
            prevG.meta.chosen = radioOption;
            sendUpdate(prevG.meta, "choice", { makeChoice: true, chosen: radioOption });
            S.ignored++; log("radio group: option \"" + radioOption + "\" replaces the pick of step fid " + prevG.fid);
            return;
          }
          inferredType = "choice";
        }
      }
      // a native <select> of no known type ("monthly volume") with a short list is a choice; a long one is an ordinary field
      let isChoice = (!wheel && tag === "select" && inferredType === "text" && DD.nativeInfo(actual).short) || (!!radioGrp && !!radioOption);
      // the dropdown this tap belongs to was already recorded (a popup proved it): opening it again, by any part of it, never adds a step
      if (!wheel) {
        const hostNow = DD.controlOf(actual), known0 = hostNow && DDHOSTS.get(hostNow), known = known0 && !FORGOTTEN.has(known0.fid) ? known0 : null;
        if (known0 && !known) DDHOSTS.delete(hostNow);
        if (known) {
          if (SESSION) SESSION.end("reopened");
          startSession(actual, known);
          S.ignored++; log("IGNORED (" + src + "): same dropdown opened again (fid " + known.fid + ")"); return;
        }
      }
      if (isChoice) inferredType = "choice";
      // nothing we know ("Subjects", "Card number"): leave it unassigned so the person can name it (custom field) right in the HUD
      if (!wheel && inferredType === "text" && (tag === "input" || tag === "textarea")) inferredType = "unknown";
      if (["dob", "dobYear", "dobMonth", "dobDay", "country", "countryCode", "currency"].indexOf(inferredType) !== -1) {
        lastFieldContext = inferredType.indexOf("dob") === 0 ? "date of birth dob" : inferredType;
        lastFieldContextAt = Date.now();
      }
      const isDatePart = ["dob", "dobYear", "dobMonth", "dobDay"].indexOf(inferredType) !== -1;
      // v21: "state" added so custom state/province dropdowns are Fields, not ClickNext
      const isSemanticPicker = ["country", "countryCode", "currency", "state"].indexOf(inferredType) !== -1;
      const clickOnly = inferredType === "clickonly";
      const isFieldLike = !clickOnly && (
        tag === "textarea" || tag === "select" ||
        (tag === "input" && CLICK_INPUT_TYPES.indexOf(type) === -1) ||
        actual.isContentEditable || semanticField || isDatePart || isSemanticPicker || isChoice);
      const kind = isFieldLike ? "Field" : "ClickNext";

      try {
        if (highlightedElement && highlightedElement !== actual) {
          highlightedElement.style.outline = highlightedPreviousOutline;
        }
        if (highlightedElement === actual) actual.style.outline = highlightedPreviousOutline;
        highlightedElement = actual;
        highlightedPreviousOutline = actual.style.outline || "";
        const thisHighlight = ++highlightGeneration;
        actual.style.outline = "3px solid #06b6d4";
        setTimeout(function () {
          try {
            if (highlightedElement === actual && highlightGeneration === thisHighlight) {
              actual.style.outline = highlightedPreviousOutline;
              highlightedElement = null;
              highlightedPreviousOutline = "";
            }
          } catch (_) {}
        }, 650);
      } catch (_) {}

      // a file box can only be filled by the person (no script may choose a file): a step for it could only fail at replay
      if (!wheel && actual.tagName === "INPUT" && actual.type === "file") { ignore("IGNORED (" + src + "): a file box cannot be replayed", actual); return; }

      let label = wheel ? "date wheel" : getLabel(actual);
      // v29: a step labelled with the page title is a tap on the page / a frame, not on a control
      try {
        const pt = (document.title || "").replace(/\s+/g, " ").trim();
        let topTitle = pt; try { topTitle = (window.top.document.title || pt).replace(/\s+/g, " ").trim(); } catch (_) {}
        if (!wheel && kind === "ClickNext" && label && (label === pt || label === topTitle || /^(html|body|iframe|frame)$/.test(tag))) {
          ignore("IGNORED (" + src + "): tap on the page itself", actual); return;
        }
      } catch (_) {}
      if (clickOnly) {
        // the card's own text ("For myself"), not the generic "Element"
        let cardText = "";
        for (let q = actual, d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
          const t = (q.innerText || q.textContent || "").replace(/\s+/g, " ").trim();
          if (t && t.length <= 50) { cardText = t; break; }
          if (t && t.length > 50) break;
        }
        label = cardText || label || "Option";
      }
      const chosenNow = function (sel) {
        try {
          if (sel.tagName !== "SELECT") return (sel.innerText || sel.textContent || sel.value || "").replace(/\s+/g, " ").trim().slice(0, 90);
          const o = sel.options[sel.selectedIndex]; return o ? (o.text || o.label || o.value || "").replace(/\s+/g, " ").trim().slice(0, 90) : "";
        } catch (_) { return ""; }
      };
      // a box / tick that already is a step of this recording: tapping it again (to dismiss a suggestion, to move the caret) adds nothing
      if (!wheel && kind === "Field" && (tag === "input" || tag === "textarea" || tag === "select") && FIELDREC.has(actual) && !FORGOTTEN.has(FIELDREC.get(actual))) {
        S.ignored++; log("IGNORED (" + src + "): this field is already a step (fid " + FIELDREC.get(actual) + ")"); return;
      }
      const otpG = wheel ? null : otpBoxes(actual);
      const fidNow = (otpG && OTPFID.get(otpG.container)) || newFid();
      if (otpG) OTPFID.set(otpG.container, fidNow);
      const payload = {
        fid: fidNow,
        kind: kind, tag: tag, domType: type,
        name: actual.getAttribute("name") || "",
        domId: actual.id || "",
        placeholder: actual.getAttribute("placeholder") || "",
        ariaLabel: actual.getAttribute("aria-label") || "",
        role: role,
        autocomplete: actual.getAttribute("autocomplete") || "",
        contextLabel: (function () {
          let p = actual, out = [];
          for (let i = 0; p && i < 4; i++, p = p.parentElement) {
            const t = (p.innerText || p.textContent || "").replace(/\s+/g, " ").trim();
            if (t) out.push(t.slice(0, 120));
            if (p.tagName === "FORM") break;
          }
          return out.join(" | ").slice(0, 300);
        })(),
        cssSelector: getCssSelector(actual),
        xpath: getXPath(actual),
        looksLike: isFieldLike ? inferredType : "",
        frameHost: IS_TOP ? "" : frameKey(),
        frameDepth: IS_TOP ? 0 : frameDepth(),
        frameUrl: IS_TOP ? "" : String(location.href).slice(0, 200),
        displayLabel: radioGrp ? radioGroupLabel(radioGrp, actual) : (dialOnly(label) && kind === "Field" ? "Country code" : niceLabel(actual, label) || "Element"),   // "+91" is a value, not a name
        wheel: !!wheel,
        chosen: radioGrp && radioOption ? radioOption : (isChoice ? chosenNow(actual) : ""),
        buttonLabel: kind === "ClickNext" ? (shortCaption(label, path[0]) || "Button") : "",
        verified: true,
      };
      // v39: the state the box is left in. A box that was already ticked and got UNticked while recording must be unticked when it
      // replays (the step used to tick it whatever the recording did).
      try {
        const bx = actual && (actual.tagName === "INPUT" ? actual : (actual.querySelector && actual.querySelector("input[type=checkbox]")));
        if (bx && bx.type === "checkbox") payload.ticked = (src === "click") ? !!bx.checked : !bx.checked;
        else if (actual && /^(checkbox|switch)$/i.test(actual.getAttribute && actual.getAttribute("role") || "")) {
          const on = actual.getAttribute("aria-checked") === "true"; payload.ticked = (src === "click") ? on : !on;
        }
      } catch (_) {}
      // v38: is this a SECOND, different control next to a dropdown recorded earlier (two "Select Country" boxes)? The engine drops a tap
      // that "looks like the same dropdown" by label / type / time; for a control that is another element on the page it must not.
      try {
        if (!wheel && kind === "Field" && DD.isCandidate(actual, inferredType)) {
          const hostNow2 = DD.controlOf(actual) || actual;
          DDRECORDED.forEach(function (h, i) { if (!h.isConnected) DDRECORDED.splice(i, 1); });
          if (DDRECORDED.indexOf(hostNow2) < 0) {
            payload.distinctControl = DDRECORDED.some(function (h) { return h !== hostNow2 && !h.contains(hostNow2) && !hostNow2.contains(h); });
            DDRECORDED.push(hostNow2);
            if (DDRECORDED.length > 60) DDRECORDED.shift();
          }
        }
      } catch (_) {}
      // v30: tap + the focus it causes (or a second event for the same tap) are one step
      if (!wheel && S.lastCap && S.lastCap.el === actual && Date.now() - S.lastCap.t < 1500 && !FORGOTTEN.has(S.lastCap.fid)) { S.ignored++; log("IGNORED (" + src + "): same control just recorded"); return; }
      S.lastCap = { el: actual, t: Date.now(), fid: fidNow };
      if (wheel) wheelFid.set(actual, fidNow);
      S.captured++;
      if (!wheel && /^(country|countrycode|currency|state|city)$/i.test(String(inferredType || ""))) markPickerTap();
      log("CAPTURED (" + src + "):", tag, payload.displayLabel, "| type=" + inferredType, "kind=" + kind, "| session=" + (SESSION ? SESSION.state : "none"), "recent=" + (RECENT ? Math.round((Date.now() - RECENT.t) / 1000) + "s" : "none"), "pick=" + (pickerTappedRecently() ? "yes" : "no"), "| target=" + describe(path[0]), "| took=" + Math.max(0, Math.round(performance.now() - e.timeStamp)) + "ms");
      if (!wheel && kind === "Field" && plainTap) openerStepFor(actual);
      payload.seq = ++S.seq;
      S.pending.set(payload.seq, { el: actual, label: payload.displayLabel || tag });
      if (S.pending.size > 30) S.pending.delete(S.pending.keys().next().value);
      sendToBridge(payload, actual);
      if (!wheel && kind === "Field") FIELDREC.set(actual, payload.fid);
      if (radioGrp && radioOption) RADIOGRP.set(radioGrp.container, { fid: payload.fid, meta: { fid: payload.fid, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, displayLabel: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder, el: actual } });
      if (!wheel && /^dob(Year|Month|Day)$/.test(String(payload.looksLike || ""))) lastDateOpen = { el: actual, t: Date.now(), type: payload.looksLike };
      if (isTextField(actual)) lastTextCap = { el: actual, t: Date.now(), fid: payload.fid, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth };

      // a tap on a control that may be a dropdown starts the session that decides, by what appears next, whether it is one
      let sessionStarted = false;
      // "Next", "Continue", "Submit"... move the form on. What appears afterwards is the next screen, not a list this button
      // opened (Huawei: the two buttons of the next screen were recorded as the choices of "Next").
      const movesOn = kind === "ClickNext" && !actual.hasAttribute("aria-haspopup") && !actual.hasAttribute("aria-expanded") &&
        /^(next( step)?|continue|submit|proceed|sign ?(in|up)|log ?in|register|create( an| my)? account|send( code)?|verify|finish|get started)$/i
          .test(String((actual.innerText || actual.value || "")).replace(/[^a-z ]/gi, " ").replace(/\s+/g, " ").trim());
      if (!wheel && !isDatePart && !movesOn && !plainTyping(actual, inferredType) && DD.isCandidate(actual, inferredType)) {
        sessionStarted = true;
        startSession(actual, { fid: payload.fid, type: inferredType === "choice" ? "" : inferredType, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth,
          displayLabel: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder });
      }

      // a colour, slider or time box holds a value picked from the system's own picker: it is stored on the step, like a list choice
      if (kind === "Field" && actual.tagName === "INPUT" && /^(color|range|time)$/.test(actual.type)) keepPicked(actual, payload);

      // (a text box is only blurred to keep the keyboard away; the input of a dropdown must keep focus or the page closes its own list)
      if (isTextField(actual) && !sessionStarted) { try { actual.blur(); } catch (_) {} }
    } catch (err) {
      warn("processEvent failed:", err && err.message);
    }
  }

  const PICKED = new WeakMap();   // input -> the step that stores its value
  function keepPicked(box, step) {
    const had = PICKED.has(box);
    PICKED.set(box, step);
    if (had) return;
    const send = function () {
      const st = PICKED.get(box);
      if (!S.active || !box.value) return;
      const upd = { kind: "Update", op: "choice", fid: st.fid, chosen: String(box.value), cssSelector: st.cssSelector, xpath: st.xpath, frameHost: st.frameHost, frameDepth: st.frameDepth, seq: ++S.seq };
      S.pending.set(upd.seq, { el: box, label: "picked " + box.value });
      sendToBridge(upd, box);
    };
    box.addEventListener("change", send);
  }

  // ---- listeners (window + capture) ----
  const processed = new WeakSet();
  const HANDLERS = {};

  const ROOT_EVENTS = /^(touchstart|touchend|touchmove|pointerdown|pointerup|click|focusin)$/;
  function on(type, fn, opts) {
    window.addEventListener(type, fn, opts);
    S.listeners.push([type, fn, opts]);
    try { if (ROOT_EVENTS.test(type) && g.__ddgShadow) g.__ddgShadow.roots.forEach(function (r) { r.addEventListener(type, fn, opts); }); } catch (_) {}
  }
  // a closed shadow root made after the listeners were set: give it the same listeners (its inner taps are invisible from the window)
  try {
    if (g.__ddgShadow) g.__ddgShadow.onRoot = function (root) {
      try { S.listeners.forEach(function (l) { if (ROOT_EVENTS.test(l[0])) root.addEventListener(l[0], l[1], l[2]); }); } catch (_) {}
    };
  } catch (_) {}
  // the window-level listener sees only the host of a closed root: leave that tap to the listener inside the root, which sees the real target
  function inClosedRoot(e) {
    try {
      const C = g.__ddgShadow && g.__ddgShadow.closed; if (!C) return false;
      const p = e.composedPath && e.composedPath();
      if (!p || e.currentTarget !== window) return false;
      for (let i = 0; i < p.length; i++) if (C.has(p[i])) return true;
    } catch (_) {}
    return false;
  }

  function track(type, fn) {
    const h = function (e) {
      if (inClosedRoot(e)) return;
      if (type === "click" || type === "pointerup" || type === "touchend") S.seen = (S.seen || 0) + 1;
      if (processed.has(e)) return;
      processed.add(e);
      fn(e);
    };
    HANDLERS[type] = h;
    return h;
  }

  // ---- iframe plumbing ----
  function onFrameMessage(ev) {
    const d = ev.data;
    if (!d || typeof d !== "object" || d.__ddgRec === undefined) return;
    try {
      if (d.__ddgRec === "note" && IS_TOP) {
        if (ev.source !== window && typeof d.t === "string") S.note = { t: d.t.slice(0, 140), c: String(d.c || "") };
        return;
      }
      if (d.__ddgRec === "cap" && IS_TOP) {
        // a child frame captured a tap
        const src = ev.source;
        const pl = d.payload;
        if (!pl || typeof pl !== "object" || src === window) return;
        const localId = pl.seq;
        const reply = function (ok, msg) {
          try { src.postMessage({ __ddgRec: "ack", localId: localId, ok: ok, msg: msg }, "*"); } catch (_) {}
        };
        if (!S.active) { reply(false, "recorder not active"); return; }
        if (S.isPaused) { reply(false, "recording is paused"); return; }
        // v41: a child frame (Zomato's login frame) reported a ROW of the country / code list it just opened as a new step: drop it
        try {
          const lk = String(pl.looksLike || "").toLowerCase(), isPick = /^(countrycode|country|currency|state|city)$/.test(lk);
          const segs = String(pl.contextLabel || "").split(" | ");
          const rowLike = segs.slice(0, 4).some(function (s) { return DIAL_ROW_RX.test(s.replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\s+/g, " ").trim()); });
          if ((pl.kind === "Field" || pl.kind === "ClickNext") && !pl.wheel && FRAMEPICK && FRAMEPICK.fh === (pl.frameHost || "") && Date.now() - FRAMEPICK.t < 60000 && rowLike) { reply(false, "same dropdown: a value of its list"); return; }
          if (pl.kind === "Field" && !pl.wheel && isPick) FRAMEPICK = { fh: pl.frameHost || "", t: Date.now() };
        } catch (_) {}
        pl.seq = ++S.seq;
        S.pending.set(pl.seq, { src: src, localId: localId, label: pl.displayLabel || pl.tag || "" });
        if (S.pending.size > 30) S.pending.delete(S.pending.keys().next().value);
        if (S.outbox.length >= CFG.OUTBOX_MAX) S.outbox.shift();
        S.outbox.push(pl);
        S.captured++; S.frameCaptured++;
        log("CAPTURED in frame " + (pl.frameHost || "?") + ": " + (pl.displayLabel || pl.tag));
        return;
      }
      if (d.__ddgRec === "hello" && IS_TOP) {
        const s2 = ev.source;
        if (s2 && s2 !== window) s2.postMessage({ __ddgRec: "ctl", cmd: S.active ? (S.isPaused ? "pause" : "resume") : "stop" }, "*");
        return;
      }
      if (!IS_TOP && (ev.source === window.parent || ev.source === window.top)) {
        if (d.__ddgRec === "ack") {
          const p = S.pending.get(d.localId);
          S.pending.delete(d.localId);
          const label = p ? p.label : "";
          if (d.ok) { if (!/^pending/.test(String(d.msg || ""))) toast("\u2713 Recorded " + (d.msg || "") + (label ? ": " + label : ""), "#10B981", p && p.el); }
          else if (!/^same dropdown/.test(String(d.msg || ""))) toast("\u2717 Not recorded: " + d.msg, "#DC2626", p && p.el);
        } else if (d.__ddgRec === "forget") {
          if (d.fid) { FORGOTTEN.add(String(d.fid)); if (lastTarget) lastTarget = null; forgetSession(String(d.fid)); relayForget(d.fid); }
        } else if (d.__ddgRec === "ctl") {
          if (d.cmd === "pause") { S.isPaused = true; restoreKeyboard(); }
          else if (d.cmd === "resume") S.isPaused = false;
          else if (d.cmd === "stop") { relayCtl("stop"); stop(); return; }
          relayCtl(d.cmd);
        }
      }
    } catch (_) {}
  }

  let tX = 0, tY = 0, tT = 0, tMoved = false;
  // v31: only the FINGER decides whether a touch was a swipe. Scrolling of the page or of any element never cancels a tap
  // by itself (auto carousels, marquees, scroll-linked pages). The one scroll check left: the finger drifted a little AND
  // the page itself scrolled under it (a slow swipe whose touchmove events were never delivered).
  const G = { y: 0, x: 0, max: 0, reported: false };
  function gestureBegin() {
    G.max = 0; G.reported = false;
    try { G.y = window.pageYOffset || 0; G.x = window.pageXOffset || 0; } catch (_) { G.y = 0; G.x = 0; }
  }
  function fingerAt(x, y) {
    const d = Math.max(Math.abs(x - tX), Math.abs(y - tY));
    if (d > G.max) G.max = d;
    return d;
  }
  function isSwipe() {
    if (tMoved || G.max > CFG.MOVE_PX) return true;
    if (G.max < CFG.SCROLL_DRIFT_PX) return false;
    try {
      return Math.abs((window.pageYOffset || 0) - G.y) >= CFG.SCROLL_MIN_PX || Math.abs((window.pageXOffset || 0) - G.x) >= CFG.SCROLL_MIN_PX;
    } catch (_) { return false; }
  }
  function skipSwipe(e, src) {
    if (G.reported) return;
    G.reported = true;
    const msg = "IGNORED (" + src + "): scroll/swipe, finger moved " + Math.round(G.max) + "px";
    if (G.max <= CFG.MOVE_PX * 2.5) ignore(msg, e && e.target);   // a near-miss tap: tell the person why nothing was recorded
    else log(msg);                                                 // a clear swipe: stay quiet
  }
  let canaryHit = false;

  function bindListeners() {
    const passiveCap = { capture: true, passive: true };
    const cap = { capture: true };

    on("touchstart", track("touchstart", function (e) {
      if (e.touches && e.touches.length === 1) {
        tX = e.touches[0].clientX; tY = e.touches[0].clientY; tT = Date.now(); tMoved = false; gestureBegin();
      }
      suppressKeyboard(e, false);
    }), passiveCap);

    on("pointerdown", track("pointerdown", function (e) {
      lastTap.t = Date.now(); lastTap.x = e.clientX; lastTap.y = e.clientY;
      if (e.pointerType === "touch") { tX = e.clientX; tY = e.clientY; tT = Date.now(); tMoved = false; gestureBegin(); }
      suppressKeyboard(e, false);
    }), cap);

    on("touchmove", track("touchmove", function (e) {
      if (e.touches && e.touches.length === 1) {
        if (fingerAt(e.touches[0].clientX, e.touches[0].clientY) > CFG.MOVE_PX) tMoved = true;
      }
    }), passiveCap);

    on("pointermove", function (e) {
      if (e.pointerType === "touch" && e.isPrimary) { if (fingerAt(e.clientX, e.clientY) > CFG.MOVE_PX) tMoved = true; }
    }, passiveCap);

    on("pointercancel", function (e) { if (e.pointerType === "touch") { tMoved = true; G.max = Math.max(G.max, CFG.MOVE_PX * 3); } }, cap);   // the browser took over the pan: a real scroll
    on("touchcancel", function () { tT = 0; tMoved = false; }, passiveCap);

    on("touchend", track("touchend", function (e) {
      const moved = tMoved, elapsed = tT ? Date.now() - tT : 0;
      tT = 0;
      const ct0 = e.changedTouches && e.changedTouches[0];
      if (ct0) fingerAt(ct0.clientX, ct0.clientY);   // the finger ended far from where it started
      const swipe = moved || isSwipe();
      if (e.changedTouches && e.changedTouches.length === 1 && !swipe && elapsed < CFG.TAP_MAX_MS) processEvent(e, "touchend");
      else if (swipe) skipSwipe(e, "touchend");
    }), passiveCap);

    on("pointerup", track("pointerup", function (e) {
      if (e.pointerType !== "touch") return;
      fingerAt(e.clientX, e.clientY);   // lifted far from where it went down: a swipe
      if (tMoved || isSwipe()) { skipSwipe(e, "pointerup"); return; }
      processEvent(e, "pointerup");
    }), cap);

    on("click", track("click", function (e) { processEvent(e, "click"); }), cap);

    on("focusin", track("focusin", function (e) {
      // blurring is for plain text boxes only: the input of a dropdown must keep focus or the page closes its own list
      const real = (pathOf(e)[0]) || e.target;   // inside a shadow root the event target is the host, the real box is first in the path
      suppressKeyboard(e, !DD.isCandidate(real, ""));
      const t = e.target;
      if (t && (t.tagName === "INPUT" || t.tagName === "TEXTAREA")) processEvent(e, "focusin");
    }), cap);

    on("message", onFrameMessage, cap);
    on("pagehide", function () { pump(); }, cap);
    on("pageshow", function (e) { if (e.persisted) verifyListeners("pageshow/bfcache"); }, cap);

    on("__ddg_canary", function () { canaryHit = true; }, cap);
  }

  function unbindListeners() {
    S.listeners.forEach(function (l) { try { window.removeEventListener(l[0], l[1], l[2]); } catch (_) {} });
    S.listeners.length = 0;
  }

  function verifyListeners(reason) {
    if (!S.active) return;
    canaryHit = false;
    try { window.dispatchEvent(new Event("__ddg_canary")); } catch (_) {}
    if (!canaryHit) {
      warn("listeners were erased (" + reason + "), re-binding");
      unbindListeners();
      bindListeners();
      S.rebinds++;
    }
    ensureStyle();
  }

  // ---- pages that call stopPropagation() on a tap must not hide it from us ----
  const evProto = Event.prototype;
  const origStop = evProto.stopPropagation;
  const origStopImm = evProto.stopImmediatePropagation;
  function hook(orig) {
    function wrapped() {
      try {
        if (S.active && this.isTrusted) {
          const h = HANDLERS[this.type];
          if (h) h(this);
        }
      } catch (_) {}
      return orig.apply(this, arguments);
    }
    wrapped.__ddgOrig = orig;
    return wrapped;
  }
  const wrappedStop = hook(origStop);
  const wrappedStopImm = hook(origStopImm);

  // ---- lifecycle ----
  function stop() {
    try { if (SESSION) SESSION.end("recording stopped"); } catch (_) {}
    if (IS_TOP && S.active) relayCtl("stop");
    S.active = false;
    restoreKeyboard();
    unbindListeners();
    if (S.pumpTimer) { clearInterval(S.pumpTimer); S.pumpTimer = null; }
    if (S.watchdog) { clearInterval(S.watchdog); S.watchdog = null; }
    if (S.onReady) { try { document.removeEventListener("DOMContentLoaded", S.onReady); } catch (_) {} S.onReady = null; }
    try { if (S.styleEl && S.styleEl.parentNode) S.styleEl.parentNode.removeChild(S.styleEl); } catch (_) {}
    S.styleEl = null;
    try { if (HTMLElement.prototype.focus === wrappedFocus) HTMLElement.prototype.focus = originalFocus; } catch (_) {}
    try {
      if (evProto.stopPropagation === wrappedStop) evProto.stopPropagation = origStop;
      if (evProto.stopImmediatePropagation === wrappedStopImm) evProto.stopImmediatePropagation = origStopImm;
    } catch (_) {}
    g.__automationRecorderInstalled = false;
    log("Recorder stopped");
  }
  S.stop = stop;

  try {
    if (!ensureStyle()) {
      S.onReady = function () { ensureStyle(); };
      document.addEventListener("DOMContentLoaded", S.onReady, { once: true });
    }
    bindListeners();
    evProto.stopPropagation = wrappedStop;
    evProto.stopImmediatePropagation = wrappedStopImm;
    S.active = true;
    g.__ddgRecorderState = S;
    log("recording started on " + String(location.href).slice(0, 80));
    S.watchdog = setInterval(function () { verifyListeners("watchdog"); }, 2000);
    resumePageSession();

    g.__automationRecorderPause = function () { S.isPaused = true; restoreKeyboard(); relayCtl("pause"); log("Recorder paused"); };
    g.__automationRecorderResume = function () { S.isPaused = false; relayCtl("resume"); log("Recorder resumed"); };
    g.__automationRecorderStop = stop;
    g.__automationRecorderForget = function (fid) { try { FORGOTTEN.add(String(fid)); lastTarget = null; forgetSession(String(fid)); relayForget(fid); log("step deleted: its field can be recorded again (fid " + fid + ")"); } catch (_) {} };
    g.__automationRecorderDrain = function () {
      if (!S.outbox.length) return "";
      return JSON.stringify(S.outbox.splice(0, S.outbox.length));
    };
    g.__automationRecorderAck = function (seq, ok, msg) {
      const p = S.pending.get(seq);
      S.pending.delete(seq);
      const label = p ? p.label : "";
      if (p && p.src) {   // the tap came from a child frame: the toast must appear inside that frame
        try { p.src.postMessage({ __ddgRec: "ack", localId: p.localId, ok: !!ok, msg: msg }, "*"); } catch (_) {}
        return;
      }
      if (ok) { if (!/^pending/.test(String(msg || ""))) toast("\u2713 Recorded " + (msg || "") + (label ? ": " + label : ""), "#10B981", p && p.el); }
      else if (!/^same dropdown/.test(String(msg || ""))) toast("\u2717 Not recorded: " + msg, "#DC2626", p && p.el);
    };
    // what the recording panel asks for several times a second: can a tap be recorded right now, and is there a new message
    g.__automationRecorderStatus = function () {
      const note = S.note; S.note = null;
      const ready = !!g.__automationRecorderInstalled && S.active && S.doc === document && !(g.__ddgFramesPending > 0);
      return JSON.stringify({ ready: ready, note: note || null });
    };
    g.__automationRecorderHealth = function () {
      return JSON.stringify({
        version: S.version, installed: !!g.__automationRecorderInstalled, active: S.active, paused: S.isPaused,
        listeners: S.listeners.length, outbox: S.outbox.length,
        bridge: !!(window.AutomationBridge && window.AutomationBridge.onElementRecorded),
        boundToThisDoc: S.doc === document, readyState: document.readyState, url: location.href,
        seen: S.seen || 0, captured: S.captured, fromFrames: S.frameCaptured, frames: (function () { try { return window.frames.length; } catch (_) { return -1; } })(), ignored: S.ignored, rebinds: S.rebinds, lastBridgeError: S.lastBridgeError || "", pendingAcks: S.pending.size,
      });
    };

    g.__automationRecorderInstalled = true;
    // v43: frames the document-start script does not reach (about:srcdoc / about:blank, written by script) get the recorder from here.
    // Only same-origin frames can be entered; a cross-origin one throws and is left to the document-start script.
    // v44: iframes that live inside a shadow root (open, or closed and seen by the document-start script) are found too
    function frameEls() {
      const out = [];
      const walk = function (root, depth) {
        try {
          Array.prototype.forEach.call(root.querySelectorAll("iframe,frame"), function (f) { out.push(f); });
          if (depth > 4) return;
          const all = root.querySelectorAll("*");
          for (let i = 0; i < all.length && i < 4000; i++) {
            const sr = all[i].shadowRoot || (g.__ddgShadow && g.__ddgShadow.map && g.__ddgShadow.map.get(all[i]));
            if (sr) walk(sr, depth + 1);
          }
        } catch (_) {}
      };
      walk(document, 0);
      return out;
    }
    function adoptFrames() {
      try {
        const fs = frameEls();
        for (let i = 0; i < fs.length; i++) {
          let w = null, d = null;
          try { w = fs[i].contentWindow; d = fs[i].contentDocument; } catch (_) { continue; }
          if (!w || !d || !d.documentElement || w.__automationRecorderInstalled || w.__ddgAdoptTry === d) continue;
          if (d.readyState === "loading") continue;
          w.__ddgAdoptTry = d;
          try {
            if (!w.__ddgDD && window.__ddgDDSrc) w.eval(window.__ddgDDSrc);
            if (window.__ddgRecSrc) { w.eval(window.__ddgRecSrc); log("recorder placed in a frame the page script could not reach: " + (fs[i].src || "srcdoc/blank")); }
          } catch (e) { log("could not place the recorder in a frame: " + (e && e.message)); }
        }
      } catch (_) {}
    }
    setInterval(adoptFrames, 700);
    setTimeout(function () { toast("Recorder " + VERSION + (IS_TOP ? "" : " (frame " + frameKey() + ")") + " ready", "#2563EB", null); }, 400);
    if (!IS_TOP) { try { window.top.postMessage({ __ddgRec: "hello" }, "*"); } catch (_) {} }
    log("Recorder " + VERSION + " installed readyState=" + document.readyState + " url=" + location.href);
  } catch (err) {
    warn("INSTALL FAILED, will retry on next injection:", err && err.message);
    try { stop(); } catch (_) {}
  }
})();