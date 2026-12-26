/*
 * Automation Recorder v31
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
  // v37: never run inside anti-bot / captcha frames: injected code there makes Cloudflare Turnstile, hCaptcha, reCAPTCHA, Arkose,
  // DataDome, PerimeterX and eBay's bot check fail ("Verification failed", "Pardon our interruption")
  try {
    const h0 = String(location.hostname || "").toLowerCase(), p0 = String(location.pathname || "").toLowerCase();
    if (/(^|\.)(challenges\.cloudflare\.com|hcaptcha\.com|arkoselabs\.com|funcaptcha\.com|captcha-delivery\.com|geo\.captcha-delivery\.com|px-cdn\.net|px-cloud\.net|perimeterx\.net|px-client\.net|geetest\.com|recaptcha\.net|turnstile\.com|kasada\.io)$/.test(h0) ||
        (/(^|\.)google\.[a-z.]+$/.test(h0) && /^\/recaptcha\//.test(p0)) ||
        /\/cdn-cgi\/(challenge-platform|cf-challenge)|\/splashui\/challenge|\/captcha\/(arkose|challenge)/.test(p0)) return;
  } catch (_) {}
  const g = globalThis;
  const VERSION = "v31";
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
  function frameKey() { try { return location.hostname || location.protocol; } catch (_) { return ""; } }
  function frameDepth() {
    let d = 0, w = window;
    try { while (w !== w.top && d < 10) { d++; w = w.parent; } } catch (_) {}
    return d;
  }
  function relayCtl(cmd) {
    try {
      for (let i = 0; i < window.frames.length; i++) {
        try { window.frames[i].postMessage({ __ddgRec: "ctl", cmd: cmd }, "*"); } catch (_) {}
      }
    } catch (_) {}
  }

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

  // v39: ONE rule for "small list": 2..CHOICE_MAX options and nothing to scroll / search -> the field becomes a CHOICE.
  // More options, a scrolling list or a search box -> it stays a normal input and the taps inside the list are skipped.
  const CHOICE_MIN = 2, CHOICE_MAX = 10;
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
  let lastPickerEl = null, lastPickerAt = 0, lastPickerType = "", lastPickedText = "";
  // v37: the last tapped picker (drop-down / country / code box): its list rows are answers, not steps
  let lastOpener = null, lastOpenerMem = null, fidCounter = 0;
  const FID_BASE = "f" + Date.now().toString(36) + Math.floor(Math.random() * 1e6).toString(36);
  const NAV_RX = /\b(menu|navigation|nav|toggle|hamburger|burger|drawer|sidebar|offcanvas|more|account|profile|language|lang)\b/i;
  // a control that really is a drop-down: a native select, a combobox / listbox, a known list type, or a custom select box.
  // A hamburger / nav menu button or a link is never one.
  function pickerish(el, type) {
    try {
      if (!el) return false;
      const tg = (el.tagName || "").toLowerCase();
      if (tg === "select") return true;
      if (el.closest && el.closest("a[href]") && !/^(#|javascript:)/i.test(el.closest("a[href]").getAttribute("href") || "#")) return false;
      const sig = (el.getAttribute("aria-label") || "") + " " + (el.getAttribute("class") || "") + " " + (el.id || "") + " " + (el.getAttribute("aria-controls") || "");
      if (NAV_RX.test(sig) && !/combobox|listbox/i.test((el.getAttribute("role") || "") + (el.getAttribute("aria-haspopup") || ""))) return false;
      if (/^(countryCode|country|state|city|currency|choice)$/.test(String(type || ""))) return true;
      const role = (el.getAttribute("role") || "").toLowerCase(), hp = (el.getAttribute("aria-haspopup") || "").toLowerCase();
      if (role === "combobox" || role === "listbox" || hp === "listbox") return true;
      if (hp === "true" && !/\b(menu)\b/i.test(role)) return true;
      return !!selectHostOf(el) || (typeof isCustomSelectLike === "function" && isCustomSelectLike(el));
    } catch (_) { return false; }
  }
  function selectHostOf(el) {
    try {
      if (!el || !/^(INPUT|TEXTAREA)$/.test(el.tagName)) return null;
      if (el.type === "password" || el.type === "email" || el.type === "tel" || el.type === "number") return null;
      const par = el.parentElement;
      let h = par && par.closest ? par.closest("[class*='control' i],[class*='select' i],[class*='combobox' i],[role=combobox]") : null;
      if (h && h !== el && (el.readOnly || el.getAttribute("role") === "combobox" || /select|control|combobox/i.test(String(h.className || "")))) return h;
      // unknown class names: a combobox input is the small part of a wider box two levels up
      if (el.getAttribute("role") === "combobox" && par && par.parentElement) return par.parentElement;
    } catch (_) {}
    return null;
  }

  // ======== v38: ONE pending-dropdown state ========
  // When a control that could be a drop-down is tapped we watch what appears next (MutationObserver). A popup that is a LIST of values
  // (3+ repeated short rows, no form fields) owns every tap inside it: the row, its search box, an index letter. Those taps are never steps.
  // The rows are counted as the largest group of repeated visible siblings (no class names). The control keeps ONE field id (FIDMAP):
  // opening it again re-uses that id, so the engine never makes a second step.
  const FIDMAP = new WeakMap();
  // v41: what is needed to re-arm a dropdown's pick watcher when the SAME dropdown is opened again (its text now shows the chosen value, so it no longer looks like "State")
  const PDREG = new WeakMap();
  // v41: custom multi-select (a box of chips + a list: select2, react-select multi, "x Alaska x Arizona"...). The chips ARE the choice: every time they change the
  // whole set is sent, so the step remembers all of them (a multi-choice field, whatever the length of the list).
  const CHIP_CLS = /(chip|token|pill|multi-?value|selection__choice|search-choice|ms-tag|tag-item|(^|[\s_-])tag([\s_-]|$))/i;
  const MULTIW = new Map();
  // v41: a radio group is ONE field. 2-10 radios -> a choice (group name + the picked option, replaced when another one is tapped); a second tap in
  // the same group is never a second step.
  const RADIOREG = new WeakMap();
  function radioLabel(r) {
    try {
      let t = "";
      if (r.id) { const l = (r.ownerDocument || document).querySelector('label[for="' + (window.CSS && CSS.escape ? CSS.escape(r.id) : r.id) + '"]'); if (l) t = l.textContent; }
      if (!t) { const l = r.closest && r.closest("label"); if (l) t = l.textContent; }
      if (!t) { let n = r.nextSibling; while (n && !t) { if (n.nodeType === 3) t = n.textContent; else if (n.nodeType === 1 && n.tagName !== "INPUT" && n.tagName !== "BR") t = n.textContent; else if (n.nodeType === 1) break; n = n.nextSibling; } }
      t = String(t || "").replace(/\s+/g, " ").trim();
      return (t || r.value || r.getAttribute("aria-label") || "").slice(0, 60);
    } catch (_) { return ""; }
  }
  function radioGroupInfo(r) {
    try {
      const name = r.getAttribute("name") || "";
      if (!name) return null;
      const scope = r.form || (r.getRootNode && r.getRootNode().querySelectorAll ? r.getRootNode() : document);
      const list = Array.prototype.filter.call(scope.querySelectorAll('input[type="radio"]'), function (x) { return x.getAttribute("name") === name; });
      if (list.length < 2) return null;
      const first = list[0];
      let root = first.parentElement;
      for (let d = 0; root && d < 6; d++, root = root.parentElement) { if (list.every(function (x) { return root.contains(x); })) break; }
      let label = "";
      try {
        const lg = first.closest && first.closest("fieldset");
        if (lg && lg.querySelector("legend")) label = lg.querySelector("legend").textContent;
        if (!label && root) { const rg = document.createRange(); rg.setStart(root, 0); rg.setEndBefore(first.closest("label") && root.contains(first.closest("label")) ? first.closest("label") : first); label = rg.toString(); }
      } catch (_) {}
      label = String(label || "").replace(/\s+/g, " ").trim().replace(/[:\uff1a]\s*$/, "").slice(0, 60);
      if (!label) label = name.replace(/[_-]+/g, " ").slice(0, 60);
      return { first: first, list: list, opts: list.map(radioLabel), picked: radioLabel(r), label: label };
    } catch (_) { return null; }
  }
  function chipText(n) {
    const t = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
    return t.replace(/^[\u00d7\u2715\u2716xX]\s+(?=\S)/, "").replace(/^[\u00d7\u2715\u2716]\s*/, "").replace(/\s*[\u00d7\u2715\u2716]$/, "").trim();
  }
  function collectChips(zone) {
    const out = [];
    try {
      const all = zone.querySelectorAll("*");
      for (let i = 0; i < all.length && i < 600; i++) {
        const n = all[i];
        if (n.tagName === "INPUT" || n.tagName === "OPTION" || n.tagName === "SCRIPT" || n.tagName === "STYLE") continue;
        const t = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
        if (!t || t.length > 50 || n.children.length > 3) continue;
        const cls = String(n.getAttribute("class") || "");
        const glyph = /^[\u00d7\u2715\u2716]\s*\S/.test(t) || /\S\s*[\u00d7\u2715\u2716]$/.test(t);
        if (!glyph && !CHIP_CLS.test(cls)) continue;
        if (!pdVisible(n)) continue;
        // innermost match only: a chip's own parts (its label, its x) are not more chips
        let inner = false;
        for (let c = 0; c < n.children.length; c++) { const ch = n.children[c], ct = (ch.textContent || "").trim(); if (ct && (CHIP_CLS.test(String(ch.getAttribute("class") || "")) || /^[\u00d7\u2715\u2716]\s*\S/.test(ct)) && ct.length > 1) { inner = true; break; } }
        if (inner) continue;
        const name = chipText(n);
        if (name && name.length > 0 && out.indexOf(name) === -1) out.push(name);
      }
    } catch (_) {}
    return out;
  }
  function multiZone(actual, ctlEl) {
    let z = ctlEl && ctlEl.nodeType === 1 ? ctlEl : actual;
    for (let d = 0, q = z; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
      if (/select|multi|tag|chosen|combobox|dropdown|token|choices/i.test(String(q.getAttribute("class") || "") + " " + String(q.getAttribute("role") || ""))) z = q;
    }
    return z;
  }
  function multiWatch(actual, reg) {
    try {
      const zone = multiZone(actual, reg.ctlEl);
      if (!zone || zone === document.body) return;
      if (MULTIW.has(reg.fid)) { try { MULTIW.get(reg.fid).stop(); } catch (_) {} }
      let last = "", timer = null;
      const check = function () {
        try {
          const chips = collectChips(zone);
          if (!chips.length) return;
          const js = JSON.stringify(chips);
          if (js === last) return;
          last = js;
          const upd = { kind: "Update", op: "choice", makeChoice: true, fid: reg.fid, displayLabel: reg.displayLabel, label: reg.displayLabel, ariaLabel: reg.ariaLabel, placeholder: reg.placeholder,
            cssSelector: reg.css, xpath: reg.xpath, frameHost: reg.frameHost, frameDepth: reg.frameDepth, chosen: js, seq: ++S.seq };
          S.pending.set(upd.seq, { el: zone, label: "choice " + chips.join(", ") });
          sendToBridge(upd, zone);
        } catch (_) {}
      };
      const mo = new MutationObserver(function () { clearTimeout(timer); timer = setTimeout(check, 300); });
      mo.observe(zone, { childList: true, subtree: true, characterData: true });
      const stop = function () { try { mo.disconnect(); } catch (_) {} clearTimeout(timer); MULTIW.delete(reg.fid); };
      MULTIW.set(reg.fid, { stop: stop });
      setTimeout(stop, 120000);
    } catch (_) {}
  }
  let PD = null, PDX = null;
  const PD_KEY = "__ddgPendingDropdown";
  function pdVisible(n) {
    try {
      if (!n || n.nodeType !== 1 || !n.isConnected) return false;
      const r = n.getBoundingClientRect();
      if (r.width < 8 || r.height < 8) return false;
      const cs = getComputedStyle(n);
      return cs.display !== "none" && cs.visibility !== "hidden" && cs.opacity !== "0";
    } catch (_) { return false; }
  }
  function dropdownKey(el) {
    try {
      const h = selectHostOf(el); if (h) return h;
      const c = el.closest && el.closest("[class*='select__control' i],[class*='-control' i]");
      if (c) return c;
    } catch (_) {}
    return el;
  }
  // the largest group of repeated, visible, short-text siblings inside root
  function rowGroup(root) {
    let best = [];
    try {
      const all = root.querySelectorAll("*"); let seen = 0;
      const parents = [root];
      for (let i = 0; i < all.length && i < 4000; i++) if (all[i].children.length >= 2) parents.push(all[i]);
      for (let i = 0; i < parents.length && seen < 800; i++) {
        const par = parents[i], groups = {};
        for (let k = 0; k < par.children.length && k < 600; k++) {
          const c = par.children[k]; seen++;
          const tx = (c.innerText || c.textContent || "").replace(/\s+/g, " ").trim();
          if (!tx || tx.length > 90) continue;
          if (/^(INPUT|TEXTAREA|SCRIPT|STYLE|HR|BR|SVG|IMG)$/i.test(c.tagName)) continue;
          const key = c.tagName + "." + String(c.getAttribute("role") || "") + "." + String((typeof c.className === "string" ? c.className : "").split(/\s+/)[0] || "");
          (groups[key] = groups[key] || []).push(c);
        }
        for (const key in groups) if (groups[key].length > best.length) best = groups[key];
      }
      best = best.filter(pdVisible);
    } catch (_) {}
    return best;
  }
  // v40: the letter strip of a long list (A B C D ... #) and its search box usually sit OUTSIDE the rows' own container, and virtual lists only
  // render the ~10 rows on screen: neither the row count nor the container can show that the list is long, these two can.
  function listIsLongByChrome(skipEl) {
    try {
      let letters = 0;
      const sp = document.querySelectorAll("li,span,a,div,button,p");
      for (let i = 0; i < sp.length && i < 2500; i++) {
        const n = sp[i];
        if (n.children.length) continue;
        const t = (n.textContent || "").trim();
        if (t.length !== 1 || !/[A-Za-z#]/.test(t)) continue;
        const r = n.getBoundingClientRect();
        if (r.width < 4 || r.height < 6 || r.top < 0 || r.top > (window.innerHeight || 800)) continue;
        letters++; if (letters >= 8) return true;
      }
    } catch (_) {}
    return false;
  }
  // v42: a list that renders only the rows near the screen (virtual scrolling) has a scroller far taller than its rows. A short list that merely
  // scrolls (6 rows in a 5-row box, select2) has a scroller about as tall as its rows: that one is still a SHORT list, so a choice.
  function listIsVirtual(rows) {
    try {
      if (!rows || !rows.length) return false;
      let sc = null;
      for (let q = rows[0].parentElement, d = 0; q && d < 8 && q !== document.body; d++, q = q.parentElement) {
        const cs = getComputedStyle(q);
        if (/(auto|scroll)/.test(cs.overflowY) && q.scrollHeight > q.clientHeight + 2) { sc = q; break; }
      }
      if (!sc) return false;
      let total = 0; for (let i = 0; i < rows.length; i++) total += rows[i].getBoundingClientRect().height;
      return sc.scrollHeight > total * 2 + 200;
    } catch (_) { return false; }
  }
  function pdScrolls(root, rows) {
    try {
      let q = rows.length ? rows[0].parentElement : root;
      for (let d = 0; q && d < 6; d++, q = q.parentElement) {
        const oy = getComputedStyle(q).overflowY;
        if (/(auto|scroll)/.test(oy) && q.scrollHeight > q.clientHeight + 6) return true;
        if (q === root) break;
      }
    } catch (_) {}
    return false;
  }
  function pdSearchIn(root, host) {
    try {
      const ins = root.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='password'])");
      for (let i = 0; i < ins.length; i++) { const x = ins[i]; if (host && (host === x || host.contains(x))) continue; if (pdVisible(x)) return true; }
    } catch (_) {}
    return false;
  }
  function pdLinky(rows) {
    let n = 0; for (let i = 0; i < rows.length; i++) { const a = rows[i].closest && rows[i].closest("a[href]") || rows[i].querySelector("a[href]"); if (a && !/^(#|javascript:)/i.test(a.getAttribute("href") || "#")) n++; }
    return rows.length > 0 && n / rows.length >= 0.5;
  }
  // a popup qualifies when it is a list of short values and not a form
  function pdPopupInfo(root) {
    try {
      if (!pdVisible(root) || (PD && (root === PD.host || root.contains(PD.host)))) return null;
      if (root.querySelector("input[type='password'],input[type='email'],input[type='tel'],textarea,form")) return null;
      const rows = rowGroup(root);
      if (rows.length < CHOICE_MIN) return null;
      // two plain buttons are a confirm dialog (Cancel / OK), not a list of values
      if (rows.length < 3 && rows.every(function (r) { return /^(BUTTON|A)$/i.test(r.tagName) || /^button$/i.test(r.getAttribute("role") || ""); })) return null;
      let tl = 0; rows.forEach(function (r) { tl += (r.innerText || r.textContent || "").trim().length; });
      if (tl / rows.length > 45) return null;
      if (pdLinky(rows)) return null;
      // v39: rows that run past the bottom of the screen also mean "this list scrolls" (page-level scrolling has no overflow container)
      const vh = window.innerHeight || 800;
      const cut = rows.some(function (r) { try { return r.getBoundingClientRect().bottom > vh + 2; } catch (_) { return false; } });
      return { root: root, rows: rows, scroll: (cut && rows.length >= 7) || listIsVirtual(rows), search: listIsLongByChrome(PD && PD.host) };
    } catch (_) { return null; }
  }
  function pdFind(el) {
    if (!PD || !el) return null;
    if (Date.now() - PD.at > 45000) { pdStop(); return null; }
    for (const root of PD.popups) {
      if (root.contains(el) || root === el) { const inf = pdPopupInfo(root); if (inf) return inf; }
    }
    return null;
  }
  function pdStop() { try { if (PD && PD.obs) PD.obs.disconnect(); } catch (_) {} PD = null; try { sessionStorage.removeItem(PD_KEY); } catch (_) {} }
  function pdStart(control, host, fid, type, openerText, css) {
    pdStop();
    PD = { el: control, host: host, fid: fid, type: type, at: Date.now(), popups: new Set(), obs: null, openerText: openerText || "" };
    try {
      PD.obs = new MutationObserver(function (muts) {
        for (let i = 0; i < muts.length && i < 200; i++) {
          const m = muts[i];
          if (m.type === "childList") m.addedNodes.forEach(function (n) { if (n.nodeType === 1 && n !== host && !n.contains(host)) PD && PD.popups.add(n); });
          else if (m.target && m.target.nodeType === 1 && m.target !== host && !m.target.contains(host) && !host.contains(m.target)) PD && PD.popups.add(m.target);
        }
      });
      PD.obs.observe(document.body || document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ["style", "class", "hidden", "aria-hidden", "aria-expanded"] });
    } catch (_) {}
    try { sessionStorage.setItem(PD_KEY, JSON.stringify({ fid: fid, type: type, at: Date.now(), css: css || "", url: location.href })); } catch (_) {}
  }
  // v41: that memory is for a list that opened a NEW page. It is only valid when this document was loaded after the tap (a recording that is
  // started again on a page that is already open must not inherit it: a real tap on a form field was swallowed as "the list of the previous page").
  function loadedAfter(tapAt) { try { return !(performance && performance.timeOrigin) || tapAt <= performance.timeOrigin + 1500; } catch (_) { return true; } }
  try { const j0 = JSON.parse(sessionStorage.getItem(PD_KEY) || "null"); if (j0 && Date.now() - j0.at < 45000 && loadedAfter(j0.at)) PDX = j0; else if (j0) sessionStorage.removeItem(PD_KEY); } catch (_) {}
  let lastTextCap = null;   // v35: the last text box recorded (a year list's search box)
  // ===== v39: "the list I just opened" guard =====
  // Tapping a country / country-code / currency / state / city / choice control opens a list, and the NEXT tap is the pick that closes it
  // (or the search box / index / close button of that list). That tap is never a step of its own - not even when the list is a new page
  // (the arm is remembered across navigation in sessionStorage). Short list: PD / v37 turn the pick into the field's choice. Long list: skipped.
  const ARM_KEY = "__ddg_arm_v39";
  let ARM = null;
  function armPick(el, type) {
    ARM = { el: el, type: type, at: Date.now(), sig: armSig(el), skipAt: 0 };
    try { sessionStorage.setItem(ARM_KEY, JSON.stringify({ at: ARM.at, type: type })); } catch (_) {}
  }
  function armClear() { ARM = null; try { sessionStorage.removeItem(ARM_KEY); } catch (_) {} }
  try { const ja = JSON.parse(sessionStorage.getItem(ARM_KEY) || "null"); if (ja && Date.now() - ja.at < 60000 && loadedAfter(ja.at)) ARM = { el: null, type: ja.type, at: ja.at }; else if (ja) sessionStorage.removeItem(ARM_KEY); } catch (_) {}
  const ARM_POP = "[role=dialog],[role=listbox],[role=menu],[aria-modal=true],[class*=modal i],[class*=popup i],[class*=sheet i],[class*=drawer i],[class*=picker i],[class*=dropdown i],[class*=overlay i],[class*=listbox i],[class*=select i],[class*=country i],[class*=option i]";
  function armRow(path, opener) {
    for (let i = 0; i < path.length && i < 9; i++) {
      const n = path[i];
      if (!n || n.nodeType !== 1) continue;
      if (n === document.body || n === document.documentElement) break;
      if (opener && n.contains(opener)) break;
      const tg = (n.tagName || "").toLowerCase(), rl = (n.getAttribute("role") || "").toLowerCase();
      if (/^(input|textarea|select)$/.test(tg)) return null;
      const txt = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
      if (!txt || txt.length > 80) continue;
      if (tg === "li" || /^(option|menuitem|menuitemradio|listitem|treeitem|row)$/.test(rl) || n.hasAttribute("data-value") || n.hasAttribute("data-code") || n.hasAttribute("data-country") || n.hasAttribute("data-key")) return txt;
      const par = n.parentElement;
      if (!par) continue;
      let same = 0; const kids = par.children;
      for (let k = 0; k < kids.length && k < 600; k++) if (kids[k].tagName === n.tagName) same++;
      const interactive = /^(button|a)$/.test(tg);
      const inPopup = !!(n.closest && n.closest(ARM_POP));
      if (same >= 5 || (!interactive && same >= 3 && inPopup)) return txt;
    }
    return null;
  }
  // v42: an option the page shows as disabled (greyed): tapping it picks nothing, but the dropdown is still a short list of choices
  function isDisabledRow(r) {
    try {
      for (let q = r, d = 0; q && d < 3 && q !== document.body; d++, q = q.parentElement) {
        if (q.disabled === true || q.getAttribute("aria-disabled") === "true" || q.hasAttribute("disabled") || /(^|[\s_-])disabled([\s_-]|$)/i.test(String(q.getAttribute("class") || ""))) return true;
      }
    } catch (_) {}
    return false;
  }
  function armIsIndexLetter(path) {
    const n = path[0];
    if (!n || n.nodeType !== 1) return false;
    const t = (n.textContent || "").trim();
    if (t.length !== 1 || !/[A-Za-z#]/.test(t)) return false;
    const par = n.parentElement; if (!par) return false;
    let same = 0; for (let k = 0; k < par.children.length && k < 60; k++) if (par.children[k].tagName === n.tagName) same++;
    return same >= 5;
  }
  function armIsCloseLike(tgt) {
    const lab = ((tgt.getAttribute && tgt.getAttribute("aria-label")) || "") + " " + (tgt.innerText || tgt.textContent || "");
    return /^\s*(\u00d7|\u2715|\u2716|x|close|back|cancel|\u2190|\u5173\u95ed|\u95dc\u9589|\u8fd4\u56de|\u53d6\u6d88|\u0437\u0430\u043a\u0440\u044b\u0442\u044c|\u043d\u0430\u0437\u0430\u0434|cerrar|volver|fermer|retour|schlie\u00dfen|zur\u00fcck)\s*$/i.test(lab);
  }
  // a tap that is clearly part of a list: a row, its search box, its letter strip, its close / back control, or the opener is hidden
  function armLoose(path, actual) {
    try {
      if (armRow(path, PD && PD.el)) return true;
      if (armIsIndexLetter(path)) return true;
      if (armIsCloseLike(path[0] || actual)) return true;
      if (isTextField(actual)) { const t = (actual.getAttribute("type") || "text").toLowerCase(); if (!/^(tel|email|password|number|date)$/.test(t)) return true; }
      if (ARM && armListState() === "open") return true;
    } catch (_) {}
    return false;
  }
  // returns why the tap belongs to the list that was just opened, or null when it is a real new tap
  function armCheck(path, actual) {
    if (!ARM) return null;
    if (Date.now() - ARM.at > 60000) { armClear(); return null; }
    if (ARM.el && (actual === ARM.el || ARM.el.contains(actual) || actual.contains(ARM.el))) return null;
    const tgt = path[0] || actual;
    if (isTextField(actual)) {
      const t = (actual.getAttribute("type") || "text").toLowerCase();
      if (/^(tel|email|password|number|date)$/.test(t)) { armClear(); return null; }
      const hay = [actual.getAttribute("placeholder"), actual.getAttribute("aria-label"), actual.getAttribute("name"), actual.id, actual.getAttribute("role"), actual.getAttribute("inputmode"), actual.getAttribute("enterkeyhint"), t].join(" ").toLowerCase();
      if (t === "search" || /search|filter|find|country|region|nation|code|搜索|搜尋|查找|国家|國家|地区|地區|区号|поиск|страна|buscar|país|pais|pays|suche|検索|검색/.test(hay)) return "the search box of the list";
      armClear(); return null;
    }
    const row = armRow(path, ARM.el);
    if (row) { lastPickedText = row.slice(0, 60); if (row.length > 2) armClear(); return "an option of the list"; }
    const lab = ((tgt.getAttribute && tgt.getAttribute("aria-label")) || "") + " " + (tgt.innerText || tgt.textContent || "");
    if (/^\s*(\u00d7|\u2715|\u2716|x|close|back|cancel|done|\u5173\u95ed|\u95dc\u9589|\u8fd4\u56de|\u53d6\u6d88|\u5b8c\u6210|\u0437\u0430\u043a\u0440\u044b\u0442\u044c|\u043d\u0430\u0437\u0430\u0434|cerrar|volver|fermer|retour|schlie\u00dfen|zur\u00fcck)\s*$/i.test(lab)) return "the close button of the list";
    armClear(); return null;
  }
  // v40: some lists are a whole new VIEW (Huawei Country/Region, NerdWallet): the form with the opener is hidden or removed while the list is
  // on screen. As long as the opener cannot be seen, EVERY tap is inside that list (index letter, search box, scrolling, a row, back) and is
  // never a step - this does not depend on counting rows, so virtual / lazy lists cannot fool it. Overlays and dropdowns keep their opener on
  // screen, so they never match and still go through the row rules (small list -> choice, long list -> skipped).
  function armSig(el) {
    try {
      const cls = String(el.getAttribute("class") || "").split(/\s+/).filter(function (c) { return /^[A-Za-z_][\w-]*$/.test(c); }).slice(0, 3);
      if (!cls.length) return "";
      return el.tagName.toLowerCase() + "." + cls.map(function (c) { return (window.CSS && CSS.escape) ? CSS.escape(c) : c; }).join(".");
    } catch (_) { return ""; }
  }
  function armHudLike(n) { try { return !!(n && n.closest && n.closest("[data-automation-hud]")); } catch (_) { return false; } }
  // "open" = the opener cannot be seen (list view on top of / instead of the form); "closed" = it can; null = cannot tell
  function armListState() {
    try {
      const o = ARM && ARM.el;
      if (!o) return null;
      if (o.isConnected) {
        if (pdVisible(o)) return "closed";
        const r = o.getBoundingClientRect(), cs = getComputedStyle(o);
        return (r.width < 2 && r.height < 2) || cs.display === "none" || cs.visibility === "hidden" ? "open" : "closed";
      }
      // the page re-created its form: look for the same kind of element
      if (ARM.sig) {
        const c = document.querySelectorAll(ARM.sig);
        for (let i = 0; i < c.length && i < 40; i++) if (pdVisible(c[i]) && !armHudLike(c[i])) return "closed";
        return "open";
      }
    } catch (_) {}
    return null;
  }
  let lastChoiceEl = null, lastChoiceAt = 0;   // v31: custom drop-down recorded as a "choice" step
  let lastWheelCol = null, lastWheelAt = 0;
  const wheelSeen = new WeakMap();   // column -> time it was recorded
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
  function wrappedFocus() {
    if (S.active && !S.isPaused) return;
    return originalFocus.apply(this, arguments);
  }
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

  function countMatches(sel, scope) {
    try { return (scope || document).querySelectorAll(sel).length; } catch (_) { return 0; }
  }

  // ---- selectors ----
  // v41: an element inside an open shadow root is written as "<host selector> >>> <selector inside the root>": document.querySelector can not see into the root,
  // so the plain structural selector ("input:nth-of-type(2)") used to match nothing at replay ("field not found") or the wrong box.
  function getCssSelector(el) {
    if (!el || el.nodeType !== 1) return "";
    try {
      const rt = el.getRootNode && el.getRootNode();
      if (rt && rt.host && rt !== document) return getCssSelector(rt.host) + " >>> " + cssIn(el, rt);
    } catch (_) {}
    return cssIn(el, document);
  }
  function cssIn(el, scope) {
    const tag = el.nodeName.toLowerCase();

    if (stableId(el.id)) {
      const s = "#" + CSS.escape(el.id);
      if (countMatches(s, scope) === 1) return s;
    }

    const attrs = ["data-testid", "data-test", "data-cy", "name", "aria-label", "title", "placeholder"];
    for (const a of attrs) {
      const v = el.getAttribute(a);
      if (v && v.length > 1 && v.length < 60 && !/\d{4,}/.test(v)) {
        const s = tag + "[" + a + '="' + CSS.escape(v) + '"]';
        if (countMatches(s, scope) === 1) return s;
      }
    }

    // inside a box with a fixed id ("#state"): "#state input" is shorter and survives layout changes
    try {
      let anc = el.parentElement, hops = 0;
      while (anc && anc !== document.body && hops < 8) {
        if (stableId(anc.id) && countMatches("#" + CSS.escape(anc.id), scope) === 1) {
          const s1 = "#" + CSS.escape(anc.id) + " " + tag;
          if (countMatches(s1, scope) === 1) return s1;
          const ty = el.getAttribute("type");
          if (ty) { const s2 = s1 + '[type="' + CSS.escape(ty) + '"]'; if (countMatches(s2, scope) === 1) return s2; }
          break;
        }
        anc = anc.parentElement; hops++;
      }
    } catch (_) {}

    const path = [];
    let cur = el;
    while (cur && cur.nodeType === 1 && cur !== document.documentElement) {
      let name = cur.nodeName.toLowerCase();
      if (stableId(cur.id) && countMatches("#" + CSS.escape(cur.id), scope) === 1) {
        path.unshift("#" + CSS.escape(cur.id));
        break;
      }
      const parent = cur.parentElement || ((scope !== document && cur.parentNode === scope) ? scope : null);
      if (!parent) break;
      const sibs = Array.from(parent.children).filter(function (c) { return c.nodeName === cur.nodeName; });
      if (sibs.length > 1) name += ":nth-of-type(" + (sibs.indexOf(cur) + 1) + ")";
      path.unshift(name);
      if (parent === scope && scope !== document) break;
      cur = parent;
    }
    return path.join(" > ");
  }

  function getXPath(el) {
    if (!el || el.nodeType !== 1) return "";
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

  function getLabel(el) {
    if (!el) return "";
    let label = "";
    const type = (el.type || "").toLowerCase();
    if (el.tagName === "SELECT") {
      // v24: never use the option list as a label (it is every option's text).
      let l = el.labels && el.labels.length ? (el.labels[0].innerText || el.labels[0].textContent) : "";
      l = l || el.getAttribute("aria-label") || el.getAttribute("title") || el.getAttribute("name") || el.id || "";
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
    }
    return (label || "").replace(/\s+/g, " ").trim().slice(0, 100);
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
      const near = localContext(el, true);
      if (near && near.length <= 40 && !/^react-select/i.test(near)) return near;
      const words = raw.replace(/^react-select-\d+-/i, "").replace(/([a-z])([A-Z])/g, "$1 $2").replace(/[_\-.]+/g, " ").replace(/\b(input|field|txt|text)\b/ig, "").replace(/\s+/g, " ").trim();
      return words ? words.charAt(0).toUpperCase() + words.slice(1) : raw;
    } catch (_) { return label; }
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
      let n = 0; for (let i = 0; i < o.length; i++) if (/\+\s?\d{1,4}\b/.test(o[i].text || o[i].label || "") || /^\+?\d{1,4}$/.test(o[i].value || "")) n++;
      return n >= Math.max(3, o.length * 0.5);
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
  // v33: rows of a list that just opened next to / under [opener]: "country" (names), "countryCode" (+NN) or "" (anything else)
  function sniffListType(opener) {
    const rect = opener.getBoundingClientRect();
    const texts = [];
    const nodes = document.querySelectorAll("[role=option],[role=menuitem],li,[class*='option' i],[class*='item' i],[class*='country' i]");
    for (let i = 0; i < nodes.length && i < 1500 && texts.length < 60; i++) {
      const n = nodes[i];
      if (opener.contains(n) || n.querySelector("li,[role=option]")) continue;
      const r = n.getBoundingClientRect();
      if (r.width < 40 || r.height < 14 || r.bottom < 0 || r.top > window.innerHeight) continue;
      if (r.top < rect.top - 4 && !insidePopup(n)) continue;
      const t = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
      if (t && t.length <= 60) texts.push(t);
    }
    if (texts.length < 4) return "";
    let dial = 0, names = 0;
    for (const t of texts) {
      if (/\+\s?\d{1,4}\b/.test(t)) dial++;
      const low = t.replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\([^)]*\)/g, " ").replace(/\+\s*\d+/g, " ").replace(/[^\p{L}\s.'-]/gu, " ").replace(/\s+/g, " ").trim().toLowerCase();
      if (COUNTRY_NAMES.has(low)) names++;
    }
    if (dial >= Math.max(4, texts.length * 0.5)) return "countryCode";
    if (names >= Math.max(4, texts.length * 0.4)) return "country";
    return "";
  }
  // v36: the visible rows of the list that just opened under / next to [opener]
  let lastRowsScroll = false, lastRowsSearch = false;
  function openRowTexts(opener) {
    const rect = opener.getBoundingClientRect(), out = [];
    lastRowsScroll = false; lastRowsSearch = false;
    const nodes = document.querySelectorAll("[role=option],[role=menuitem],li,[class*='option' i],[class*='item' i]");
    for (let i = 0; i < nodes.length && i < 1500 && out.length < 60; i++) {
      const n = nodes[i];
      if (opener.contains(n) || n.querySelector("li,[role=option]")) continue;
      const r = n.getBoundingClientRect();
      if (r.width < 40 || r.height < 14 || r.bottom < 0 || r.top > window.innerHeight) continue;
      if (r.top < rect.top - 4 && !insidePopup(n)) continue;
      const t = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
      if (t && t.length <= 60 && out.indexOf(t) < 0) {
        out.push(t);
        if (out.length === 1) {
          // a list with its own search box is a searchable input, not a small choice
          try { for (let q = n.parentElement, d = 0; q && q !== document.body && d < 6; d++, q = q.parentElement) {
            const si = q.querySelector("input:not([type='hidden']):not([type='checkbox']):not([type='radio'])");
            if (si && si !== opener && !opener.contains(si) && si.offsetParent !== null) { lastRowsSearch = true; break; }
          } } catch (_) {}
          // a list that scrolls is a long list: not a small choice
          try { for (let q = n.parentElement, d = 0; q && q !== document.body && d < 6; d++, q = q.parentElement) {
            const oy = getComputedStyle(q).overflowY;
            if (/(auto|scroll)/.test(oy) && q.scrollHeight > q.clientHeight + 6) { lastRowsScroll = true; break; }
          } } catch (_) {}
        }
      }
    }
    if (!lastRowsSearch && out.length >= 2 && listIsLongByChrome(opener)) lastRowsSearch = true;
    // v39: only the rows on screen are counted above, so a LONG list that scrolls the whole page (Huawei Country/Region, VK, NerdWallet)
    // looked like 6-9 rows with nothing to scroll. Rows that run to the bottom edge of the screen mean the list goes on: it scrolls.
    try {
      if (out.length >= 3 && !lastRowsScroll) {
        const vh = window.innerHeight || 800;
        let maxBottom = 0;
        for (let i = 0; i < nodes.length && i < 1500; i++) {
          const n = nodes[i];
          if (opener.contains(n) || n.querySelector("li,[role=option]")) continue;
          const r = n.getBoundingClientRect();
          if (r.width < 40 || r.height < 14 || r.bottom < 0 || r.top > vh) continue;
          if (r.top < rect.top - 4 && !insidePopup(n)) continue;
          const t = (n.innerText || n.textContent || "").replace(/\s+/g, " ").trim();
          if (t && t.length <= 60) maxBottom = Math.max(maxBottom, r.bottom);
        }
        if (maxBottom > vh - 48) lastRowsScroll = true;
        // a page / sheet that is taller than the screen and holds a full-screen list
        const se = document.scrollingElement;
        if (!lastRowsScroll && se && se.scrollHeight > vh * 1.5 && out.length >= 6) lastRowsScroll = true;
      }
      // a search box anywhere above the first row (Huawei: it sits outside the 6 parent levels checked above)
      if (!lastRowsSearch && out.length >= 3) {
        const firstTop = (function () { for (let i = 0; i < nodes.length && i < 1500; i++) { const r = nodes[i].getBoundingClientRect(); if (r.width >= 40 && r.height >= 14 && r.top >= 0 && r.top <= (window.innerHeight || 800) && !opener.contains(nodes[i])) return r.top; } return 1e9; })();
        const ins = document.querySelectorAll("input[type='search'],input[type='text'],input:not([type])");
        for (let i = 0; i < ins.length && i < 40; i++) {
          const x = ins[i]; if (x === opener || opener.contains(x) || x.contains(opener) || !pdVisible(x)) continue;
          const hay = ((x.getAttribute("placeholder") || "") + " " + (x.getAttribute("aria-label") || "") + " " + (x.type || "")).toLowerCase();
          const xr = x.getBoundingClientRect();
          if (xr.top <= firstTop + 4 && (/search|filter|find|搜索|查找|поиск|buscar|suche/.test(hay) || (x.closest && x.closest("[role=dialog],[class*='modal' i],[class*='popup' i],[class*='sheet' i],[class*='drawer' i],[class*='picker' i],[class*='overlay' i]")))) { lastRowsSearch = true; break; }
        }
      }
    } catch (_) {}
    try {
      if (out.length >= CHOICE_MIN && out.length <= CHOICE_MAX) {
        const rowEls = [];
        for (let i = 0; i < nodes.length && i < 1500; i++) { const nn = nodes[i]; if (opener.contains(nn)) continue; const t0 = (nn.innerText || nn.textContent || "").replace(/\s+/g, " ").trim(); if (t0 && out.indexOf(t0.slice(0, 60)) !== -1 && pdVisible(nn)) rowEls.push(nn); }
        if (!listIsLongByChrome(opener) && !listIsVirtual(rowEls)) { lastRowsScroll = false; lastRowsSearch = false; }
      }
    } catch (_) {}
    return out;
  }
  const MONTH_ROW_RX = /^(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?$/i;
  function dateRow(t) { return /^(19|20)\d\d$/.test(t) || MONTH_ROW_RX.test(t) || /^([1-9]|[12]\d|3[01])$/.test(t); }
  // v34: is [el] a row of the list that [opener] opened? (inside an option / menu item / list box that is on screen, or inside
  // the rectangle those rows cover). A button elsewhere on the page ("Continue", "Start now") is never part of the list.
  function inOpenList(opener, el) {
    try {
      if (!opener || !el || opener.contains(el)) return false;
      for (let q = el, d = 0; q && d < 5 && q !== document.body; d++, q = q.parentElement) {
        const role = (q.getAttribute("role") || "").toLowerCase();
        if (/^(option|menuitem|menuitemradio|listbox|menu|treeitem)$/.test(role) || q.tagName === "LI") return true;
        if (typeof q.className === "string" && /(^|[\s_-])(option|dropdown-item|menu-item|list-item|country-item|select__option|result-item)([\s_-]|$)/i.test(q.className)) return true;
      }
      const ar = el.getBoundingClientRect();
      const cx = ar.left + ar.width / 2, cy = ar.top + ar.height / 2;
      const rows = document.querySelectorAll("[role=option],[role=menuitem],li");
      let l = 1e9, t = 1e9, r = -1, b = -1, n = 0;
      for (let i = 0; i < rows.length && i < 800; i++) {
        const x = rows[i]; if (opener.contains(x)) continue;
        const rr = x.getBoundingClientRect(); if (rr.width < 30 || rr.height < 12 || rr.bottom < 0 || rr.top > window.innerHeight) continue;
        l = Math.min(l, rr.left); t = Math.min(t, rr.top); r = Math.max(r, rr.right); b = Math.max(b, rr.bottom); n++;
      }
      return n >= 3 && cx >= l - 4 && cx <= r + 4 && cy >= t - 4 && cy <= b + 4;
    } catch (_) { return false; }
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
  function classifyCore(el, own, context, freshContext) {
    own = String(own || "").replace(NOT_CC, " "); context = String(context || "").replace(NOT_CC, " "); freshContext = String(freshContext || "");
    const tag = (el.tagName || "").toLowerCase();
    const type = (el.type || "").toLowerCase();
    const role = (el.getAttribute("role") || "").toLowerCase();
    const ac = (el.getAttribute("autocomplete") || "").toLowerCase();
    const c = (own + " " + context + " " + freshContext).replace(/\s+/g, " ").trim();

    const ownText = (el.innerText || el.textContent || el.value || "").replace(/\s+/g, " ").trim();
    if (el.id === "selectedCountry" || /hwid-selectedCountryName/i.test(own) || /selectedcountry/i.test(own)) return "country";
    if (el.getAttribute("data-type") === "fydeos_select" || /\bchoose_value\b/.test(own)) {
      if (/\b(year|birth year|date of birth|dob|birthday)\b/.test(context + " " + own)) return "dobYear";
      if (/\b(month)\b/.test(context + " " + own)) return "dobMonth";
      if (/\b(day)\b/.test(context + " " + own)) return "dobDay";
      return "dob";
    }
    const dpart = datePartOf(el);
    if (dpart === "month") return "dobMonth";
    if (dpart === "day") return "dobDay";
    if (dpart === "year") return "dobYear";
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
    if (type === "date") return /\b(birth|dob|born|bday|birthday)\b|出生|生日|дата рождения|fecha de nacimiento|date de naissance|geburtsdatum|生年月日|생년월일/i.test(c) ? "dob" : "date";
    // v33: an e-mail box is an e-mail box, whatever its class / name / id say ("name" in "email-name" made it a full name)
    if (isTextInput && (type === "email" || ac === "email" || /^\s*e-?mail(\s+address)?\s*\*?\s*$/i.test(el.getAttribute("placeholder") || "") || /^\s*e-?mail(\s+address)?\s*\*?\s*$/i.test(el.getAttribute("aria-label") || ""))) return "email";
    {
      // the visible label / placeholder decides before class names and name="" attributes do
      let lab = ""; try { lab = (getLabel(el) || ""); } catch (_) {}
      const labelish = (lab + " " + (el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "")).toLowerCase();
      if (isTextInput && /\be-?mail\b/.test(labelish) && /\b(phone|mobile|tel|number)\b/.test(labelish)) return "emailMobile";
      if (isTextInput && /\be-?mail\b/.test(labelish) && !/\bname\b/.test(labelish)) return "email";
    }
    if (isTextInput && /\be-?mail\s*(?:\/|\||or|and)\s*(?:mobile|phone|tel)|(?:mobile|phone|tel)\s*(?:\/|\||or)\s*e-?mail/i.test(own + " " + context)) return "emailMobile";
    if (/\b(user\s*name|username|user\s*id|userid|login\s*name|screen\s*name)\b/.test(own) && !/\b(e-?mail|password|phone)\b/.test(own)) return "username";
    // v38: "Area Code" / 区号 beside a phone box is the dial-code picker (the NOT_CC words above are already removed)
    if ((/\barea\s*code\b|区号|區號|국가번호|국가\s*코드/i.test(own + " " + context)) && (tag !== "input" || el.readOnly || !el.value || /^\+?\d{0,4}$/.test(String(el.value || "").trim())) && nearPhoneInput(el)) return "countryCode";
    if (freshContext === "countryCode" ||
        /\b(country\s*(calling\s*)?code|calling\s*code|dial(?:ling)?\s*code|phone\s*code|international\s*prefix)\b/.test(c) ||
        /\b(iti__selected-flag|countrycode|country-code|dialcode|dial-code)\b/.test(own) ||
        /国际区号|國際區號|国家代码|國家代碼|国家码|код страны|c[oó]digo de pa[ií]s|indicatif|vorwahl|国番号|국가\s*번호/.test(c)) return "countryCode";
    if (/\b(currency|select currency|preferred currency|billing currency|payment currency)\b/.test(c) ||
        /\b(currency|curr|iso-4217)\b/.test(own) || /货币|币种|貨幣|幣種|валют|moneda|devise|moeda|w[aä]hrung|通貨|통화/.test(c)) return "currency";

    // v21: a control whose OWN text says country/nation is a country selector.
    // This MUST run before the generic "state|province|region" rule: the label
    // "Country/Region" contains the word "region" and used to be classified as "state".
    if (/\b(country|nation)\b|国家|國家|国籍|страна|pa[ií]s\b|\bpays\b|国・地域|국가/.test(own) && !/\b(code|prefix)\b|区号|區號|代码|代碼|код|c[oó]digo|indicatif|vorwahl/.test(own) &&
        !/\b(date\s*of\s*birth|birth\s*date|birthday|dob)\b/.test(own)) return "country";

    const optionText = (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim();
    const inheritedDob = /\b(dob|date of birth|birth date|birthday)\b/.test(freshContext);
    if (inheritedDob && /^\d{4}$/.test(optionText)) return "dobYear";
    if (inheritedDob && /\b(year|search year)\b/.test(own)) return "dobYear";
    if (/\b(date\s*of\s*birth|birth\s*date|birthday|bday|dob)\b/.test(c) || /出生|生日|дата рождения|fecha de nacimiento|date de naissance|geburtsdatum|生年月日|생년월일/.test(c) ||
        (/\b(year|month|day)\b/.test(c) && /\b(birth|dob|birthday)\b/.test(c))) {
      if (/\b(year|birth year)\b|出生年|год рождения|a[nñ]o de nacimiento|ann[eé]e de naissance|geburtsjahr/.test(own) || /^\d{4}$/.test(optionText)) return "dobYear";
      if (/\b(month|birth month)\b|出生月|месяц|\bmois\b|monat/.test(own)) return "dobMonth";
      if (/\b(day|birth day)\b/.test(own)) return "dobDay";
      return "dob";
    }
    // v41: dates that are NOT a birth date ("Date", "Start date", "dd/mm/yyyy", a date-time box) get their own types; birth dates stay dob
    {
      const dtxt = (own + " " + (el.getAttribute("placeholder") || "") + " " + (el.getAttribute("aria-label") || "")).toLowerCase();
      const birthRx = /\b(birth|dob|born|bday|birthday)\b|出生|生日|дата рождения|fecha de nacimiento|date de naissance|geburtsdatum|生年月日|생년월일/i;
      if (type === "datetime-local" || /\bdate\s*(\/|&|and|-)?\s*time\b|\bdatetime\b|日期时间|日時/.test(dtxt)) return birthRx.test(dtxt) ? "dob" : "datetime";
      if ((isTextInput || tag === "input") && type !== "checkbox" && type !== "radio" &&
          (/\b(date|calendar|check-?in|check-?out|arrival|departure|expiry|expiration)\b/.test(dtxt) || /(^|\s)(dd|mm|yyyy|yy)\s*[\/.-]\s*(dd|mm|yyyy|yy)/.test(dtxt) || /日期|дата|fecha|\bdatum\b/.test(dtxt)))
        return birthRx.test(dtxt + " " + c) ? "dob" : "date";
    }
    if (type === "checkbox" || type === "radio" || role === "checkbox" || role === "radio" || role === "switch") {
      if (/\b(gender|sex|male|female)\b/.test(c)) return "gender";
      // v29: a radio card / segmented tab ("For myself", "Email", "Phone number") is a tap, not a terms box
      if (type === "radio" || role === "radio" || role === "tab") return "clickonly";
      // only a box about terms / consent / newsletters is a "terms" box; "Sports", "Reading", "Music" are plain boxes named by their label
      if (/\b(terms?|conditions?|agree|agreement|accept|privacy|polic(?:y|ies)|consent|i have read|i understand|i confirm|newsletters?|subscribe|subscription|marketing|promotions?|communications?|offers|updates|remember me|keep me|not a robot|i am human|human)\b/.test(c)) return "termscheckbox";
      return "checkbox";
    }
    if (/\b(e-?mail)\b|邮箱|邮件|電郵|電子郵件|이메일|почта|электронн|correo|courriel|メール/.test(c)) return "email";
    if (/\b(phone|mobile|tel|contact\s*number)\b|手机|手機|电话|電話|号码|號碼|휴대폰|전화|телефон|tel[eé]fono|telefone|t[eé]l[eé]phone|telefon|handy|celular|m[oó]vil|portable|携帯|電話番号/.test(c)) return "phone";
    if (/\b(password|pass)\b|密码|密碼|비밀번호|пароль|contrase[nñ]a|mot de passe|passwort|senha|パスワード/.test(c)) return "password";
    if (type === "url" || /\b(web\s*site|website|homepage|home\s*page|site\s*url|url|web\s*address)\b/.test(c)) return "website";
    if (/\b(company|organi[sz]ation|business|employer|firm)\b|公司|компани|empresa|soci[eé]t[eé]|unternehmen/.test(c)) return "company";
    if (/\b(first|given)\s*name\b|\bfname\b|名字|名前|имя|pr[eé]nom|vorname|nombre(?! completo)|이름/.test(c)) return "firstName";
    if (/\b(last|family|sur)\s*name\b|\blname\b|姓氏|фамили|apellidos?|nachname|nom de famille|苗字/.test(c)) return "lastName";
    if (/\b(full\s*name|your\s*name|name)\b|姓名|全名|nombre completo|nom complet|vollst[aä]ndiger name/.test(own)) return "fullName";
    if (/\b(city|town)\b|城市|город|ciudad|\bville\b|stadt|cidade|citt[aà]|都市|도시/.test(c)) return "city";
    if (/\b(state|province|region)\b|省份|省\/州|штат|област|estado|provincia|bundesland|都道府県/.test(c)) return "state";
    if (/\b(zip|postal)\b|邮编|郵遞區號|邮政编码|郵便番号|우편번호|индекс|c[oó]digo postal|code postal|\bplz\b/.test(c)) return "zip";
    if (/\b(country|nation)\b|国家|國家|国籍|国别|страна|pa[ií]s\b|\bpays\b|国・地域|국가/.test(c)) return "country";
    if (tag === "textarea" || /\b(message|comment|description)\b/.test(own)) return "message";
    return "text";
  }

  // ---- v27: pickers whose trigger shows only the current value ("India", "INR") ----
  const COUNTRY_NAMES = new Set("afghanistan,albania,algeria,andorra,angola,argentina,armenia,australia,austria,azerbaijan,bahamas,bahrain,bangladesh,barbados,belarus,belgium,belize,benin,bhutan,bolivia,bosnia and herzegovina,botswana,brazil,brunei,bulgaria,burkina faso,burundi,cambodia,cameroon,canada,cape verde,chad,chile,china,colombia,comoros,congo,costa rica,croatia,cuba,cyprus,czech republic,czechia,denmark,djibouti,dominican republic,ecuador,egypt,el salvador,estonia,eswatini,ethiopia,fiji,finland,france,gabon,gambia,georgia,germany,ghana,greece,guatemala,guinea,guyana,haiti,honduras,hong kong,hungary,iceland,india,indonesia,iran,iraq,ireland,israel,italy,ivory coast,jamaica,japan,jordan,kazakhstan,kenya,kosovo,kuwait,kyrgyzstan,laos,latvia,lebanon,lesotho,liberia,libya,liechtenstein,lithuania,luxembourg,macau,madagascar,malawi,malaysia,maldives,mali,malta,mauritania,mauritius,mexico,moldova,monaco,mongolia,montenegro,morocco,mozambique,myanmar,namibia,nepal,netherlands,new zealand,nicaragua,niger,nigeria,north macedonia,norway,oman,pakistan,palestine,panama,papua new guinea,paraguay,peru,philippines,poland,portugal,puerto rico,qatar,romania,russia,rwanda,saudi arabia,senegal,serbia,seychelles,sierra leone,singapore,slovakia,slovenia,somalia,south africa,south korea,korea,south sudan,spain,sri lanka,sudan,suriname,sweden,switzerland,syria,taiwan,tajikistan,tanzania,thailand,togo,trinidad and tobago,tunisia,turkey,turkiye,turkmenistan,uganda,ukraine,united arab emirates,uae,united kingdom,uk,united states,usa,us,uruguay,uzbekistan,venezuela,vietnam,viet nam,yemen,zambia,zimbabwe".split(","));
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
  function isCloseLike(el) {
    try {
      const txt = (el.innerText || el.textContent || "").replace(/\s+/g, "").trim();
      if (/^(\u00d7|\u2715|\u2716|\u2573|x|X|close|cancel|done)$/i.test(txt)) return true;
      const attrs = [el.getAttribute("aria-label"), el.getAttribute("title"), el.id, typeof el.className === "string" ? el.className : "", el.getAttribute("data-testid")].filter(Boolean).join(" ");
      if (/(^|[\s_-])(close|dismiss|cancel|clear)([\s_-]|$)/i.test(attrs)) return true;
      // icon-only control in the top-right corner of its popup
      if (!txt && el.querySelector && el.querySelector("svg,img,i")) {
        const pop = el.closest("[role='dialog'],[aria-modal='true'],[class*='modal' i],[class*='popup' i],[class*='sheet' i],[class*='drawer' i],[class*='picker' i]");
        if (pop) {
          const a = el.getBoundingClientRect(), b = pop.getBoundingClientRect();
          return a.top - b.top < b.height * 0.25 && b.right - a.right < b.width * 0.25;
        }
      }
    } catch (_) {}
    return false;
  }
  function insidePopup(el) {
    try {
      if (el.closest("[role='dialog'],[role='listbox'],[role='menu'],[aria-modal='true'],[class*='modal' i],[class*='popup' i],[class*='dropdown' i],[class*='sheet' i],[class*='drawer' i],[class*='picker' i],[class*='overlay' i]")) return true;
      // a floating layer (fixed / absolute) a few levels up
      let n = el.parentElement;
      for (let d = 0; n && d < 6; d++, n = n.parentElement) {
        const pos = getComputedStyle(n).position;
        if (pos === "fixed" || pos === "absolute") return true;
      }
    } catch (_) {}
    return false;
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
  function classify(el) {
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
  function toast(msg, color, target) {
    if (!CFG.TOASTS) return;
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

  function sendToBridge(item, targetEl) {
    if (!IS_TOP) {
      // child frame: hand the tap to the top page, which owns the queue Kotlin drains
      try { window.top.postMessage({ __ddgRec: "cap", payload: item }, "*"); }
      catch (e) { toast("\u26A0 cannot reach top page", "#DC2626", targetEl); return; }
      log("sent to top page from frame " + frameKey());
      toast("Captured \u2014 saving\u2026", "#D97706", targetEl);
      return;
    }
    if (S.outbox.length >= CFG.OUTBOX_MAX) {
      warn("outbox full, dropping oldest event");
      S.outbox.shift();
    }
    S.outbox.push(item);
    log("queued for native recorder (outbox=" + S.outbox.length + ")");
    toast("Captured \u2014 saving\u2026", "#D97706", targetEl);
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
    if (!actual) return null;

    // v30: the flag / "+91" / chevron of a dial-code picker is one control (never the phone box next to it)
    try {
      if (!/^(INPUT|TEXTAREA|SELECT)$/.test(actual.tagName)) {
        const dt = dialTriggerOf(actual);
        if (dt) return dt;
      }
    } catch (_) {}

    // v29: a caption / overlay / wrapper over a text box (floating labels): the step belongs to the one input inside
    try {
      if (!/^(INPUT|TEXTAREA|SELECT|BUTTON|A|LABEL)$/.test(actual.tagName) && !actual.isContentEditable && !pdFind(actual)) {
        let w = actual;
        for (let d = 0; w && d < 3 && w !== document.body; d++, w = w.parentElement) {
          const ins = w.querySelectorAll("input:not([type='hidden']):not([type='checkbox']):not([type='radio']):not([type='submit']):not([type='button']),textarea");
          const vis = Array.prototype.filter.call(ins, function (x) { const r = x.getBoundingClientRect(); return r.width > 0 && r.height > 0; });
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

  // v21: every drop is now visible on screen (grey toast with the reason)
  // v39: "choice: Haryana" + "choice Haryana" used to print twice; say it once
  function ackText(msg, label) {
    msg = String(msg || ""); label = String(label || "");
    if (!label) return msg;
    const bare = label.replace(/^(choice|retype)\s+/i, "").trim();
    if (bare && msg.toLowerCase().indexOf(bare.toLowerCase()) !== -1) return msg;
    return msg + ": " + label;
  }
  // v40: one finger tap reaches processEvent as pointerup AND touchend (and click). When the first one was a tap inside a list that closes
  // the list, the later ones find the list gone and used to be recorded as a step of their own. Same place + a few ms = same tap.
  let listGesture = { t: 0, x: -999, y: -999 };
  function ignore(msg, target) {
    if (/list|dropdown|picker|option/i.test(msg)) listGesture = { t: Date.now(), x: lastTap.x, y: lastTap.y };
    S.ignored++;
    log(msg);
    toast(msg.replace(/^IGNORED \(/, "Skipped ("), "#6B7280", target);
  }

  const lastTap = { t: 0, x: -1, y: -1 };
  function processEvent(e, src) {
    try {
      if (!S.active) return;
      if (S.isPaused) { ignore("IGNORED (" + src + "): recorder paused"); return; }

      const path = pathOf(e);
      if (!path.length) { ignore("IGNORED (" + src + "): no target"); return; }
      for (let i = 0; i < path.length; i++) {
        if (path[i].hasAttribute && path[i].hasAttribute("data-automation-hud")) { S.ignored++; log("IGNORED (" + src + "): HUD tap"); return; }
      }

      // v30: a focus that the page moved by itself (tapping the "+91" picker focuses the phone box) is not a tap on that box
      if (src === "focusin") {
        const ft = e.target;
        let inside = false;
        if (ft && ft.getBoundingClientRect && Date.now() - lastTap.t < 2000) {
          const r = ft.getBoundingClientRect();
          inside = lastTap.x >= r.left - 8 && lastTap.x <= r.right + 8 && lastTap.y >= r.top - 8 && lastTap.y <= r.bottom + 8;
        }
        if (!inside) { S.ignored++; log("IGNORED (focusin): focus not caused by a tap on it"); return; }
      }

      // v29: the tap on the frame element itself (the real tap is recorded inside the frame)
      if (path[0] && /^(IFRAME|FRAME)$/.test(path[0].tagName || "")) { S.ignored++; log("IGNORED (" + src + "): frame element"); return; }

      if (src !== "focusin" && Date.now() - listGesture.t < 450 && Math.hypot(lastTap.x - listGesture.x, lastTap.y - listGesture.y) < 30) {
        S.ignored++; log("IGNORED (" + src + "): same tap as the list pick just skipped"); return;
      }
      // v40: a list VIEW is open (the opener is hidden): nothing tapped now is a step
      if (ARM && ARM.el && src !== "focusin") {
        const st = armListState(), tnow = Date.now();
        if (tnow - ARM.at > 90000) armClear();
        else if (st === "open") {
          ARM.skipAt = tnow;
          try { const rt = armRow(path, ARM.el); if (rt) lastPickedText = rt.slice(0, 60); } catch (_) {}
          ignore("IGNORED (" + src + "): inside the open list", path[0]); return;
        } else if (st === "closed" && ARM.skipAt) {
          // the click that closes the list arrives just after the list is gone: still the same gesture
          if (tnow - ARM.skipAt < 350) { ignore("IGNORED (" + src + "): the tap that closed the list", path[0]); return; }
          armClear();
        }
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
          } else if (atag0 === "input" && (actual.readOnly || !String(actual.value || "").trim())) {
            // v40: the box that was hit is the empty / read-only <input> of the picker; the "+86" is a label drawn over it inside the same wrapper
            const hh = selectHostOf(actual) || (actual.closest && actual.closest("[class*='select' i],[class*='dropdown' i],[class*='prefix' i],[class*='dial' i]"));
            if (hh && hh !== actual) {
              const ht = (hh.innerText || hh.textContent || "").replace(/\s+/g, " ").trim();
              const hr = hh.getBoundingClientRect();
              if (dialOnly(ht) && hr.width <= 260 && hr.height <= 120 && Array.prototype.every.call(hh.querySelectorAll("input:not([type='hidden'])"), function (i2) { return i2 === actual || i2.readOnly; }) && nearPhoneInput(hh)) { actual = hh; dialTrigger = true; }
            }
          }
        } catch (_) {}
      }

      // v29: a floating label / wrapper tapped instead of its input (Vinted "Email", "Username"): use the one input inside
      if (actual && !wheel && !dialTrigger && !pdFind(actual)) {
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
      if (!actual && PD && path[0]) {
        // v42: a DISABLED (greyed) option is not an interactive target, so it never reached the dropdown logic below. It picks nothing, but the dropdown is
        // still a short list of choices: the step becomes a choice of the value the field shows; the real pick (an enabled option) replaces it later.
        try {
          const t0 = path[0], inf0 = pdFind(t0);
          const row0 = inf0 ? inf0.rows.find(function (r) { return r === t0 || r.contains(t0); }) : null;
          if (row0 && isDisabledRow(row0)) {
            const o = PD, small0 = inf0.rows.length >= CHOICE_MIN && inf0.rows.length <= CHOICE_MAX && !inf0.scroll && !inf0.search;
            const txt0 = String(o.openerText || "").replace(/\s+/g, " ").trim().slice(0, 60);
            if (small0 && txt0 && ["dob", "dobYear", "dobMonth", "dobDay"].indexOf(o.type) === -1) {
              const upd0 = Object.assign({ op: "choice", makeChoice: true, displayLabel: o.displayLabel, label: o.displayLabel, ariaLabel: o.ariaLabel, placeholder: o.placeholder, chosen: txt0, seq: ++S.seq },
                { kind: "Update", fid: o.fid, cssSelector: o.css, xpath: o.xpath, frameHost: o.frameHost, frameDepth: o.frameDepth });
              S.pending.set(upd0.seq, { el: o.el, label: "choice " + txt0 }); sendToBridge(upd0, o.el);
            }
            ignore("IGNORED (" + src + "): a disabled option of the dropdown list", t0); return;
          }
        } catch (_) {}
      }
      if (!actual) {
        // v41: a field inside a CLOSED shadow root cannot be seen by page script: the tap lands on its host <div>. But the real input takes the focus, and the page
        // reports the host as document.activeElement. That is the signal: record the host with the tapped POSITION; the replay taps there for real and types.
        try {
          const host = path[0] && path[0].nodeType === 1 ? path[0] : null;
          if (host && host !== document.body && host !== document.documentElement && !host.shadowRoot && !/^(A|BUTTON|SELECT|TEXTAREA|INPUT|LABEL|SVG|IMG|P|SPAN|H[1-6])$/i.test(host.tagName)) {
            const tp = (e && e.changedTouches && e.changedTouches[0]) || e;
            const px = tp && tp.clientX != null ? tp.clientX : -1, py = tp && tp.clientY != null ? tp.clientY : -1;
            setTimeout(function () {
              try {
                if (document.activeElement !== host || S.lastShadow && S.lastShadow.el === host && Date.now() - S.lastShadow.t < 1500) return;
                const r = host.getBoundingClientRect();
                if (px < 0 || r.width < 4 || r.height < 4) return;
                const ax = Math.min(1, Math.max(0, (px - r.left) / r.width)), ay = Math.min(1, Math.max(0, (py - r.top) / r.height));
                let lbl = (host.getAttribute("aria-label") || "").trim();
                if (!lbl) { let pr = host.previousElementSibling; for (let k = 0; pr && k < 2 && !lbl; k++, pr = pr.previousElementSibling) { const pt = (pr.innerText || pr.textContent || "").replace(/\s+/g, " ").trim(); if (pt && pt.length <= 60 && !pr.shadowRoot && !/^DIV$/.test(pr.tagName)) lbl = pt; } }
                // v42: the label is often not a sibling of the host (letcode: it sits in a wrapper above it). Take the closest text just ABOVE the box on screen.
                if (!lbl) {
                  try {
                    const tw = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
                    let best = "", bestGap = 90, node, seen = 0;
                    while ((node = tw.nextNode()) && seen++ < 1500) {
                      const tx = String(node.nodeValue || "").replace(/\s+/g, " ").trim();
                      if (!tx || tx.length > 60 || (node.parentElement && /^(SCRIPT|STYLE|NOSCRIPT)$/.test(node.parentElement.tagName)) || (toastEl && toastEl.contains(node)) || armHudLike(node.parentElement)) continue;
                      const rg = document.createRange(); rg.selectNodeContents(node); const tr = rg.getBoundingClientRect();
                      const gap = py - tr.bottom;
                      if (tr.width > 0 && tr.bottom <= py && gap < bestGap && tr.left < r.right && tr.right > r.left) { best = tx; bestGap = gap; }
                    }
                    lbl = best;
                  } catch (_) {}
                }
                if (!lbl && host.parentElement) lbl = (host.parentElement.innerText || "").replace(/\s+/g, " ").trim();
                lbl = String(lbl || "").slice(0, 60);
                let t2 = ""; try { t2 = classifyCore(host, lbl.toLowerCase(), lbl.toLowerCase(), lbl.toLowerCase()) || ""; } catch (_) {}
                if (!t2 || t2 === "unknown" || t2 === "clickonly") t2 = "text";
                const pl = {
                  fid: FID_BASE + "-" + (++fidCounter), kind: "Field", tag: host.tagName.toLowerCase(), domType: "text", name: "", domId: host.id || "", placeholder: "", ariaLabel: host.getAttribute("aria-label") || "",
                  role: "", autocomplete: "", contextLabel: lbl, cssSelector: getCssSelector(host) + " @@" + ax.toFixed(3) + "," + ay.toFixed(3), xpath: getXPath(host), looksLike: t2,
                  frameHost: IS_TOP ? "" : frameKey(), frameDepth: IS_TOP ? 0 : frameDepth(), frameUrl: IS_TOP ? "" : String(location.href).slice(0, 200),
                  displayLabel: lbl || "Field", wheel: false, chosen: "", buttonLabel: "", verified: true };
                S.lastShadow = { el: host, t: Date.now() }; S.lastCap = { el: host, t: Date.now() }; S.captured++;
                log("CAPTURED (closed shadow root at " + ax.toFixed(2) + "," + ay.toFixed(2) + "):", pl.tag, pl.displayLabel);
                pl.seq = ++S.seq; S.pending.set(pl.seq, { el: host, label: pl.displayLabel });
                sendToBridge(pl, host);
              } catch (_) {}
            }, 160);
          }
        } catch (_) {}
        ignore("IGNORED (" + src + "): no interactive target, tapped " + describe(path[0]), path[0]); return;
      }
      // Hidden / not-visible / grayed fields ARE recorded: the replay gives them a value and enables them. Only a plain
      // <input type=hidden> (no field a person could fill) and elements that are gone are skipped.
      if (!actual.isConnected || (actual.tagName === "INPUT" && (actual.type || "").toLowerCase() === "hidden")) { ignore("IGNORED (" + src + "): hidden input " + describe(actual), actual); return; }

      const now = Date.now();
      // v27: the X / close icon of a "Choose country" style popup is not a step
      if (now - lastPickerAt < 60000 && isCloseLike(actual) && insidePopup(actual)) {
        ignore("IGNORED (" + src + "): closing a picker list", actual); return;
      }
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
      if (wheel) {
        if ((lastWheelCol === actual && now - lastWheelAt < 30000) || (wheelSeen.get(actual) && now - wheelSeen.get(actual) < 120000)) { ignore("IGNORED (" + src + "): same wheel tapped again", actual); return; }
        lastWheelCol = actual; lastWheelAt = now; wheelSeen.set(actual, now);
      }
      let inferredType = wheel ? wheel.type : classify(actual);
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
        if (dateTrig) { inferredType = "dob"; lastChoiceEl = actual; lastChoiceAt = now; }
      }
      // a drop-down with options that matches no data type ("monthly volume"): the step re-picks what was chosen now
      let isChoice = !wheel && tag === "select" && (inferredType === "text" || (actual.options && actual.options.length === 1));
      // v31: a custom (non-native) drop-down with no data type of its own ("Expertise": Beginner / Intermediate / Expert)
      let customChoice = false;
      if (!wheel && !isChoice && tag !== "select" && !isTextField(actual) && !dialTrigger && (inferredType === "text" || inferredType === "unknown" || inferredType === "") &&
          (role === "combobox" || /^(listbox|true)$/i.test(actual.getAttribute("aria-haspopup") || "") || isCustomSelectLike(actual)) && pickerish(actual, inferredType) &&
          !/\b(menu|navigation|nav|toggle|hamburger|more|options?\s*menu|account)\b/i.test((actual.getAttribute("aria-label") || "") + " " + (actual.getAttribute("class") || "")) && actual.getAttribute("aria-haspopup") !== "menu") {
        isChoice = true; customChoice = true;
      }
      const rgi = (!wheel && tag === "input" && type === "radio") ? radioGroupInfo(actual) : null;
      const radioChoice = !!rgi && inferredType !== "gender" && rgi.opts.length >= 2 && rgi.opts.length <= 10;
      if (rgi && RADIOREG.has(rgi.first)) {
        const rr = RADIOREG.get(rgi.first);
        if (rr.choice) {
          const picked = rgi.picked;
          const upd = { kind: "Update", op: "choice", makeChoice: true, fid: rr.fid, displayLabel: rr.label, label: rr.label, ariaLabel: "", placeholder: "", cssSelector: rr.css, xpath: rr.xpath, frameHost: rr.frameHost, frameDepth: rr.frameDepth, chosen: picked, seq: ++S.seq };
          S.pending.set(upd.seq, { el: actual, label: "choice " + picked });
          sendToBridge(upd, actual);
        } else ignore("IGNORED (" + src + "): same radio group", actual);
        return;
      }
      if (radioChoice) isChoice = true;
      // v38: a tap inside the popup the pending dropdown opened (row, search box, index, close) is part of that dropdown, never a step
      if (!wheel && !PD && PDX) {
        // the list opened on a NEW page (nerdwallet): the field was remembered across the navigation
        if (now - PDX.at > 45000) { PDX = null; try { sessionStorage.removeItem(PD_KEY); } catch (_) {} }
        else {
          const rowsX = rowGroup(document.body);
          const inRows = rowsX.some(function (r) { return r.contains(actual) || r === actual; });
          if (rowsX.length >= 10 && (inRows || isTextField(actual))) {
            if (inRows) { PDX = null; try { sessionStorage.removeItem(PD_KEY); } catch (_) {} }
            ignore("IGNORED (" + src + "): the list of the dropdown opened on the previous page", actual); return;
          }
          PDX = null; try { sessionStorage.removeItem(PD_KEY); } catch (_) {}
        }
      }
      if (!wheel && PD) {
        const tapEl = path[0] || actual;
        let inf = pdFind(tapEl) || pdFind(actual);
        // v40: the popup root can be a whole page container (Huawei): the "Next" / "Use phone number" buttons live in it too. Only a ROW, the
        // list's own search box / letter / close control, or a tap while the list view is open belongs to the list.
        if (inf) {
          const rowHit = inf.rows.some(function (r) { return r === tapEl || r.contains(tapEl); });
          if (!rowHit && !armLoose(path, actual)) inf = null;
        }
        if (inf) {
          try {
            const o = PD;
            FIDMAP.set(o.key, o.fid);
            const rowEl = inf.rows.find(function (r) { return r.contains(tapEl) || r === tapEl; }) || null;
            const base = { kind: "Update", fid: o.fid, cssSelector: o.css, xpath: o.xpath, frameHost: o.frameHost, frameDepth: o.frameDepth };
            if (rowEl) {
              const rowOff = isDisabledRow(rowEl);
              // a disabled option picks nothing: the field keeps the value it shows, and a short list is a choice of that value
              const txt = rowOff ? String(o.openerText || "").replace(/\s+/g, " ").trim().slice(0, 60) : (rowEl.innerText || rowEl.textContent || "").replace(/\s+/g, " ").trim().slice(0, 60);
              const small = inf.rows.length >= CHOICE_MIN && inf.rows.length <= CHOICE_MAX && !inf.scroll && !inf.search && !inf.rows.every(dateRow);
              if (rowOff && !small) { ignore("IGNORED (" + src + "): a disabled option of the dropdown list", actual); return; }
              if (small && txt && ["dob", "dobYear", "dobMonth", "dobDay"].indexOf(o.type) === -1) {
                const upd = Object.assign({ op: "choice", makeChoice: true, displayLabel: o.displayLabel, label: o.displayLabel, ariaLabel: o.ariaLabel, placeholder: o.placeholder, chosen: txt, seq: ++S.seq }, base);
                S.pending.set(upd.seq, { el: o.el, label: "choice " + txt }); sendToBridge(upd, o.el);
              } else if (["countryCode", "country", "currency", "state", "city"].indexOf(o.type) === -1) {
                // a long / searchable list: the opener is a field. A control that shows "+NN" and sits by a phone box is the country code
                const ot = o.openerText || "";
                if ((/\+\s?\d{1,4}\)?\s*$/.test(ot) || /^(?:\S{0,4}\s)?\+\s?\d{1,4}\b/.test(ot)) && (nearPhoneInput(o.ctlEl || o.el) || nearPhoneInput(o.el))) {
                  const upd = Object.assign({ op: "retype", fieldType: "countryCode", seq: ++S.seq }, base);
                  S.pending.set(upd.seq, { el: o.el, label: "retype countryCode" }); sendToBridge(upd, o.el);
                }
              }
              if (!rowOff) { pdStop(); if (rowEl && !isTextField(actual)) armClear(); }   // a disabled option leaves the list open: the real pick is still to come
            }
            ignore("IGNORED (" + src + "): " + (rowEl ? "a value of the dropdown list" : "inside the dropdown list"), actual); return;
          } catch (_) {}
        }
      }
      // v37: a tap inside the list the LAST picker opened. A short list (<= 10 rows, no scroll) makes that picker a CHOICE that remembers
      // the option; a long list keeps it a field (and a plain button that opens a country / dial-code list becomes one). The tap is not a step.
      if (!wheel && lastOpener && actual !== lastOpener.el && now - lastOpener.at < 30000 && tag !== "select" && lastOpener.host.isConnected &&
          !(actual.closest && actual.closest("a[href]") && !/^(#|javascript:)/i.test(actual.closest("a[href]").getAttribute("href") || "#")) &&
          !lastOpener.host.contains(actual) && !actual.contains(lastOpener.host)) {
        try {
          const o = lastOpener;
          const typed = isTextField(actual);
          let hit = false;
          if (!typed) hit = inOpenList(o.host, actual);
          let rows = null;
          if (typed) {
            // the search box of a long list ("search country / area code") belongs to that list
            const pop = actual.closest("[role=dialog],[class*='modal' i],[class*='popup' i],[class*='drawer' i],[class*='picker' i],[class*='overlay' i],[class*='country' i],[class*='select' i]");
            if (pop && !pop.contains(o.host)) { rows = openRowTexts(o.host); hit = rows.length >= 5; }
          }
          if (hit && ["dob", "dobYear", "dobMonth", "dobDay"].indexOf(o.type) === -1) {
            if (!rows) rows = openRowTexts(o.host);
            const scrolls = lastRowsScroll;
            const txt = typed ? "" : (actual.innerText || actual.textContent || "").replace(/\s+/g, " ").trim().slice(0, 60);
            const base = { kind: "Update", fid: o.fid, cssSelector: o.css, xpath: o.xpath, frameHost: o.frameHost, frameDepth: o.frameDepth };
            if (!typed && txt && rows.length >= CHOICE_MIN && rows.length <= CHOICE_MAX && !scrolls && !lastRowsSearch && !rows.every(dateRow)) {
              const upd = Object.assign({ op: "choice", makeChoice: true, displayLabel: o.displayLabel, label: o.displayLabel, ariaLabel: o.ariaLabel, placeholder: o.placeholder, chosen: txt, seq: ++S.seq }, base);
              S.pending.set(upd.seq, { el: o.el, label: "choice " + txt }); sendToBridge(upd, o.el);
              o.done = true; lastOpener = null; armClear();   // picked: the list is closed; a second tap on the picker re-arms it (lastOpenerMem)
            } else if (rows.length > CHOICE_MAX || scrolls || lastRowsSearch) {
              if (["countryCode", "country", "currency", "state", "city"].indexOf(o.type) === -1) {
                const ot = String(o.el.innerText || o.el.textContent || "").replace(/\s+/g, " ").trim();
                const rt = (/\+\s?\d{1,4}\)?\s*$/.test(ot) || /^(?:\S{0,4}\s)?\+\s?\d{1,4}\b/.test(ot)) && nearPhoneInput(o.el) ? "countryCode" : "";
                if (rt) {
                  const upd = Object.assign({ op: "retype", fieldType: rt, seq: ++S.seq }, base);
                  S.pending.set(upd.seq, { el: o.el, label: "retype " + rt }); sendToBridge(upd, o.el);
                  o.type = rt;
                }
              }
            }
            if (!isTextField(actual)) armClear();
            ignore("IGNORED (" + src + "): an option of the list just opened", actual); return;
          }
        } catch (_) {}
      }
      // v39: whatever is tapped inside the list that was just opened is part of that dropdown - never a step of its own
      if (!wheel && ARM) {
        const armWhy = armCheck(path, actual);
        if (armWhy) { ignore("IGNORED (" + src + "): " + armWhy + " (the list just opened)", actual); return; }
      }
      // v37: the same picker tapped again to change its choice: still the one step (its change / list watcher updates the choice)
      if (!wheel && lastOpenerMem && actual === lastOpenerMem.el && now - lastOpenerMem.at < 25000 && lastOpenerMem.done && !FIDMAP.has(dropdownKey(actual))) {
        lastOpenerMem.at = now; lastOpener = lastOpenerMem;
        ignore("IGNORED (" + src + "): same picker tapped again", actual); return;
      }
      // a row of the list that choice just opened is the answer, not a new step
      if (!wheel && !isChoice && lastChoiceEl && lastChoiceEl !== actual && now - lastChoiceAt < 20000 && tag !== "input" && tag !== "select" && !isTextField(actual)) {
        if (inOpenList(lastChoiceEl, actual)) { ignore("IGNORED (" + src + "): an option of the list just opened", actual); return; }
      }
      if (isChoice) { lastChoiceEl = actual; lastChoiceAt = now; }
      if (isChoice) inferredType = "choice";
      if (!wheel && tag !== "select" && !isTextField(actual) && (isChoice || ["country", "countryCode", "currency", "state", "city"].indexOf(inferredType) !== -1)) armPick(actual, inferredType);
      // nothing we know ("Subjects", "Card number"): leave it unassigned so the person can name it (custom field) right in the HUD
      if (!wheel && inferredType === "text" && (tag === "input" || tag === "textarea")) inferredType = "unknown";
      if (["dob", "dobYear", "dobMonth", "dobDay", "country", "countryCode", "currency"].indexOf(inferredType) !== -1) {
        lastFieldContext = inferredType.indexOf("dob") === 0 ? "date of birth dob" : inferredType;
        lastFieldContextAt = Date.now();
      }
      const isDatePart = ["dob", "dobYear", "dobMonth", "dobDay"].indexOf(inferredType) !== -1;
      if (["country", "countryCode", "currency", "state"].indexOf(inferredType) !== -1 && !isTextField(actual)) {
        // the same picker tapped again (to close it, or to re-open it) is still ONE step
        if (lastPickerEl === actual && now - lastPickerAt < 5000 && !FIDMAP.has(dropdownKey(actual))) { ignore("IGNORED (" + src + "): same picker tapped again", actual); return; }
        // a row of the list this picker just opened (same kind of field again, inside the list or right under the picker): the choice, not a new field
        if (lastPickerEl && lastPickerEl !== actual && lastPickerType === inferredType && now - lastPickerAt < 20000 && tag !== "input" && tag !== "select" && role !== "combobox" && !actual.hasAttribute("aria-haspopup")) {
          if (inOpenList(lastPickerEl, actual)) {
            lastPickedText = (actual.innerText || actual.textContent || "").replace(/\s+/g, " ").trim().slice(0, 60);
            ignore("IGNORED (" + src + "): an option of the list just opened", actual); return;
          }
        }
        lastPickerEl = actual; lastPickerAt = now; lastPickerType = inferredType;
      }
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
          if (sel.multiple) {   // v41: every picked option, not only the first one
            const all = Array.prototype.filter.call(sel.options, function (x) { return x.selected; }).map(function (x) { return (x.text || x.label || x.value || "").replace(/\s+/g, " ").trim().slice(0, 90); }).filter(Boolean);
            return all.length ? JSON.stringify(all) : "";
          }
          const o = sel.options[sel.selectedIndex]; return o ? (o.text || o.label || o.value || "").replace(/\s+/g, " ").trim().slice(0, 90) : "";
        } catch (_) { return ""; }
      };
      const ddKey = wheel ? actual : dropdownKey(actual);
      // v41: the same dropdown opened again (to change its pick): NOT a new step. The next pick replaces the choice of the step it already has.
      if (!wheel && PDREG.has(ddKey) && tag !== "select") {
        const rg = PDREG.get(ddKey);
        try {
          let ctl2 = "";
          for (let q = actual, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
            const tx = (q.innerText || q.textContent || q.value || "").replace(/\s+/g, " ").trim();
            if (tx && tx.length <= 40) { ctl2 = tx; break; }
            if (tx.length > 40) break;
          }
          pdStart(actual, rg.host, rg.fid, rg.type, ctl2, rg.css);
          PD.ctlEl = rg.ctlEl; PD.key = ddKey; PD.css = rg.css; PD.xpath = rg.xpath; PD.frameHost = rg.frameHost; PD.frameDepth = rg.frameDepth;
          PD.displayLabel = rg.displayLabel; PD.ariaLabel = rg.ariaLabel; PD.placeholder = rg.placeholder;
          armPick(actual, rg.type);
          multiWatch(actual, rg);
          lastPickerEl = actual; lastPickerAt = now; lastPickerType = rg.type;
        } catch (_) {}
        ignore("IGNORED (" + src + "): same dropdown opened again - the next pick replaces its choice", actual); return;
      }
      const ddKnown = !wheel && !isDatePart && (tag === "select" || /^(countryCode|country|state|city|currency)$/.test(String(inferredType || ""))) &&
        (!isTextField(actual) || !!selectHostOf(actual) || actual.readOnly || inferredType === "countryCode");
      const fidNow = FIDMAP.get(ddKey) || (FID_BASE + "-" + (++fidCounter));
      if (ddKnown && !FIDMAP.has(ddKey)) FIDMAP.set(ddKey, fidNow);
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
        displayLabel: (radioChoice ? rgi.label : niceLabel(actual, label)) || "Element",
        wheel: !!wheel,
        chosen: isChoice ? (radioChoice ? rgi.picked : chosenNow(actual)) : "",
        buttonLabel: kind === "ClickNext" ? (shortCaption(label, path[0]) || "Button") : "",
        verified: true,
      };
      if (rgi) { try { RADIOREG.set(rgi.first, { fid: payload.fid, choice: radioChoice, label: payload.displayLabel, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth }); } catch (_) {} }
      // v30: tap + the focus it causes (or a second event for the same tap) are one step
      if (!wheel && S.lastCap && S.lastCap.el === actual && Date.now() - S.lastCap.t < 1500) { S.ignored++; log("IGNORED (" + src + "): same control just recorded"); return; }
      S.lastCap = { el: actual, t: Date.now() };
      S.captured++;
      log("CAPTURED (" + src + "):", tag, payload.displayLabel);
      payload.seq = ++S.seq;
      S.pending.set(payload.seq, { el: actual, label: payload.displayLabel || tag });
      if (S.pending.size > 30) S.pending.delete(S.pending.keys().next().value);
      sendToBridge(payload, actual);
      try {
        // v38: start watching for the popup this control opens
        const sig0 = (actual.getAttribute("aria-label") || "") + " " + (typeof actual.className === "string" ? actual.className : "") + " " + (actual.id || "");
        const realLink0 = !!(actual.closest && actual.closest("a[href]") && !/^(#|javascript:)/i.test(actual.closest("a[href]").getAttribute("href") || "#"));
        const hostEl0 = selectHostOf(actual);
        const okText = !isTextField(actual) || !!hostEl0 || actual.readOnly || actual.getAttribute("inputmode") === "none" || inferredType === "countryCode";
        if (!wheel && !isDatePart && tag !== "select" && !realLink0 && okText && !(NAV_RX.test(sig0) && !/combobox|listbox/i.test(String(actual.getAttribute("role") || "") + String(actual.getAttribute("aria-haspopup") || ""))) &&
            !/^(checkbox|radio|submit|reset|image|file|range|color)$/.test(type)) {
          let ctl = "", ctlEl = actual;
          for (let q = actual, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
            const tx = (q.innerText || q.textContent || q.value || "").replace(/\s+/g, " ").trim();
            if (tx && tx.length <= 40) { ctl = tx; ctlEl = q; break; }
            if (tx.length > 40) break;
          }
          pdStart(actual, hostEl0 || ddKey, payload.fid, inferredType, ctl, payload.cssSelector);
          PD.ctlEl = ctlEl; PD.key = ddKey; PD.css = payload.cssSelector; PD.xpath = payload.xpath; PD.frameHost = payload.frameHost; PD.frameDepth = payload.frameDepth;
          PD.displayLabel = payload.displayLabel; PD.ariaLabel = payload.ariaLabel; PD.placeholder = payload.placeholder;
          try { const rg0 = { host: hostEl0 || ddKey, fid: payload.fid, type: inferredType, ctlEl: ctlEl, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, displayLabel: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder }; PDREG.set(ddKey, rg0); multiWatch(actual, rg0); } catch (_) {}
        }
      } catch (_) {}
      try {
        const hostEl = selectHostOf(actual);
        if (!isDatePart && (!isTextField(actual) || hostEl) && tag !== "select" && pickerish(actual, inferredType)) {
          lastOpener = lastOpenerMem = { el: actual, host: hostEl || actual, at: Date.now(), type: inferredType, fid: payload.fid, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth,
            displayLabel: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder, done: false };
        } else if (tag === "select") {
          lastOpenerMem = { el: actual, host: actual, at: Date.now(), type: inferredType, fid: payload.fid, done: false };
        }
      } catch (_) {}
      if (isTextField(actual)) lastTextCap = { el: actual, t: Date.now(), fid: payload.fid, css: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth };

      // v33: a tap on a plain button / box that then opens a list of countries or dial codes (Bybit "Location", eBay flag) was
      // the COUNTRY / COUNTRY CODE picker: turn the step into that field, and ignore the rows tapped inside the list
      if (!wheel && !isChoice && !isTextField(actual) && tag !== "select" && !isDatePart && kind === "ClickNext") {
        const opener = actual;
        const check = function (attempt) {
          try {
            const t = sniffListType(opener);
            if (t) {
              const upd = { kind: "Update", op: "retype", fid: payload.fid, fieldType: t, cssSelector: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, seq: ++S.seq };
              S.pending.set(upd.seq, { el: opener, label: "retype " + t });
              sendToBridge(upd, opener);
              lastPickerEl = opener; lastPickerAt = Date.now(); lastPickerType = t;
              lastChoiceEl = opener; lastChoiceAt = Date.now();
              lastFieldContext = t; lastFieldContextAt = Date.now();
            } else if (attempt < 3) setTimeout(function () { check(attempt + 1); }, 600);
          } catch (_) {}
        };
        setTimeout(function () { check(1); }, 500);
      }

      // v36: a SMALL list (2-12 options, nothing to scroll) that is not countries / dial codes / dates is a CHOICE: when one option is
      // picked the step becomes "Choose <option>" and remembers it. Opened and closed without picking: the step stays what it was
      // (a normal input that takes its value from My Data).
      // react-select style boxes: the tapped element is a tiny input inside the control; the shown value lives in the control
      const selHost = isTextField(actual) ? (function () {
        try {
          if (actual.type === "password" || actual.type === "email" || actual.type === "tel" || actual.type === "number") return null;
          const h = actual.closest("[class*='control' i],[class*='select' i],[role=combobox]");
          if (h && h !== actual && (actual.readOnly || actual.getAttribute("role") === "combobox" || /select|control/i.test(String(h.className || "")))) return h;
        } catch (_) {}
        return null;
      })() : null;
      if (!wheel && !isChoice && (!isTextField(actual) || selHost) && tag !== "select" && !isDatePart &&
          (kind === "ClickNext" || selHost || /^(countryCode|country|state|city|currency)$/.test(String(inferredType || ""))) && pickerish(actual, inferredType)) {
        const opener2 = selHost || actual; let armed = false;
        const arm = function (attempt) {
          try {
            if (armed) return;
            const rows = openRowTexts(opener2);
            if (rows.length >= CHOICE_MIN && rows.length <= CHOICE_MAX && !lastRowsScroll && !lastRowsSearch && !rows.every(dateRow)) {
              armed = true;
              lastPickerEl = opener2; lastPickerAt = Date.now(); lastChoiceEl = opener2; lastChoiceAt = Date.now();
              const t0 = chosenNow(opener2); let last = t0, stable = 0, ticks = 0, sent = false;
              const iv = setInterval(function () {
                ticks++;
                const t = chosenNow(opener2);
                if (t && t !== t0) { if (t === last) stable++; else { stable = 0; last = t; } }
                if (stable >= 2 || ticks > 150) {
                  clearInterval(iv);
                  if (!sent && t && t !== t0) {
                    sent = true;
                    const upd = { kind: "Update", op: "choice", fid: payload.fid, makeChoice: true, displayLabel: payload.displayLabel, label: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder,
                      cssSelector: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, chosen: t, seq: ++S.seq };
                    S.pending.set(upd.seq, { el: opener2, label: "choice " + t });
                    sendToBridge(upd, opener2);
                    if (lastOpenerMem && lastOpenerMem.host === opener2) { lastOpenerMem.done = true; lastOpenerMem.at = Date.now(); }
                  }
                }
              }, 400);
            } else if (attempt < 3) setTimeout(function () { arm(attempt + 1); }, 600);
          } catch (_) {}
        };
        setTimeout(function () { arm(1); }, 550);
      }

      // v37: a native <select> with a short list (country / state / city / currency, <= 10 options): picking one makes it a CHOICE
      if (!wheel && !isChoice && tag === "select" && inferredType !== "text" && inferredType !== "unknown") {
        try {
          const opts = Array.prototype.filter.call(actual.options || [], function (o) { return String(o.text || o.label || "").trim() && !/^(select|choose|please|--|—)/i.test(String(o.text || "").trim()) && o.value !== ""; });
          if (opts.length >= 1 && opts.length <= CHOICE_MAX) {
            const sel0 = actual, onPick2 = function () {
              try {
                const t = chosenNow(sel0); if (!t) return;
                const upd = { kind: "Update", op: "choice", fid: payload.fid, makeChoice: true, displayLabel: payload.displayLabel, label: payload.displayLabel, ariaLabel: payload.ariaLabel, placeholder: payload.placeholder,
                  cssSelector: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, chosen: t, seq: ++S.seq };
                S.pending.set(upd.seq, { el: sel0, label: "choice " + t });
                sendToBridge(upd, sel0);
                if (lastOpenerMem && lastOpenerMem.el === sel0) { lastOpenerMem.done = true; lastOpenerMem.at = Date.now(); }
              } catch (_) {}
            };
            sel0.addEventListener("change", onPick2);
            setTimeout(function () { try { sel0.removeEventListener("change", onPick2); } catch (_) {} }, 120000);
          }
        } catch (_) {}
      }

      // the option is picked AFTER the tap: tell the step what was chosen
      if (isChoice) {
        const onPick = function () {
          const upd = { kind: "Update", op: "choice", fid: payload.fid, cssSelector: payload.cssSelector, xpath: payload.xpath, frameHost: payload.frameHost, frameDepth: payload.frameDepth, chosen: chosenNow(actual), seq: ++S.seq };
          S.pending.set(upd.seq, { el: actual, label: "choice " + upd.chosen });
          sendToBridge(upd, actual);
        };
        try {
          if (customChoice) {
            // no change event on a custom control: watch what it shows until the new value has stayed for a moment
            const t0 = chosenNow(actual); let last = t0, stable = 0, ticks = 0, sent = false;
            const iv = setInterval(function () {
              ticks++;
              const t = chosenNow(actual);
              if (t && t !== t0) { if (t === last) stable++; else { stable = 0; last = t; } } 
              if (stable >= 2 || ticks > 300) {
                clearInterval(iv);
                if (!sent && t && t !== t0) { sent = true; onPick(); }
              }
            }, 400);
          } else {
            actual.addEventListener("change", onPick);
            setTimeout(function () { try { actual.removeEventListener("change", onPick); } catch (_) {} }, 120000);
          }
        } catch (_) {}
      }

      if (isTextField(actual)) { try { actual.blur(); } catch (_) {} }
    } catch (err) {
      warn("processEvent failed:", err && err.message);
    }
  }

  // ---- listeners (window + capture) ----
  const processed = new WeakSet();
  const HANDLERS = {};

  function on(type, fn, opts) {
    window.addEventListener(type, fn, opts);
    S.listeners.push([type, fn, opts]);
  }

  function track(type, fn) {
    const h = function (e) {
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
          if (d.ok) toast("\u2713 Recorded " + ackText(d.msg, label), "#10B981", p && p.el);
          else toast("\u2717 Not recorded: " + d.msg, "#DC2626", p && p.el);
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
      suppressKeyboard(e, true);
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
    HTMLElement.prototype.focus = wrappedFocus;
    bindListeners();
    evProto.stopPropagation = wrappedStop;
    evProto.stopImmediatePropagation = wrappedStopImm;
    S.active = true;
    g.__ddgRecorderState = S;
    S.watchdog = setInterval(function () { verifyListeners("watchdog"); }, 2000);

    g.__automationRecorderPause = function () { S.isPaused = true; restoreKeyboard(); relayCtl("pause"); log("Recorder paused"); };
    g.__automationRecorderResume = function () { S.isPaused = false; relayCtl("resume"); log("Recorder resumed"); };
    g.__automationRecorderStop = stop;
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
      if (ok) toast("\u2713 Recorded " + ackText(msg, label), "#10B981", p && p.el);
      else toast("\u2717 Not recorded: " + msg, "#DC2626", p && p.el);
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
    // v41: frames that were ALREADY on the page when recording started never got the recorder (it is only injected into documents that load afterwards),
    // so nothing typed or tapped inside them was seen (letcode "Frame": 0 steps). The top page now puts the recorder into every frame it is allowed to
    // reach (same origin, any depth); a frame from another origin cannot be reached this way.
    if (IS_TOP) {
      try {
        const SRC = "(" + __ddgRecorderMain.toString() + ")();";
        const sweep = function (w, depth) {
          try {
            const frs = w.document.querySelectorAll("iframe,frame");
            for (let i = 0; i < frs.length && i < 30; i++) {
              let cw = null;
              try { cw = frs[i].contentWindow; void cw.document.readyState; } catch (_) { continue; }
              if (!cw || !cw.document || cw.document.readyState === "uninitialized") continue;
              if (!cw.__automationRecorderInstalled) { try { cw.eval(SRC); } catch (_) {} }
              if (depth < 3) sweep(cw, depth + 1);
            }
          } catch (_) {}
        };
        sweep(window, 0);
        let sweeps = 0; const swIv = setInterval(function () { sweep(window, 0); if (++sweeps > 40) clearInterval(swIv); }, 1500);
      } catch (_) {}
    }
    // (the blue "Recorder ... ready" toast was debug noise on every page and frame: log only)
    if (!IS_TOP) { try { window.top.postMessage({ __ddgRec: "hello" }, "*"); } catch (_) {} }
    log("Recorder " + VERSION + " installed readyState=" + document.readyState + " url=" + location.href);
  } catch (err) {
    warn("INSTALL FAILED, will retry on next injection:", err && err.message);
    try { stop(); } catch (_) {}
  }
})();