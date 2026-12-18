/*
 * Automation Executor e1
 * ------------------------------------------------------------
 * Replaces the fill / click JavaScript that used to be built inside AutomationEngine.kt.
 * Loaded from assets/automation/automation_executor.js, injected into the page by the engine,
 * and ALSO registered as a document-start script so it exists inside iframes.
 *
 *   window.__ddgExec.run(kind, params, frameHost)  ->  Promise<JSON string>
 *       kind = "fill" | "click" | "verify"
 *       frameHost = ""            run in this frame
 *       frameHost = "example.com" run inside the child frame whose hostname is example.com
 *
 * What is new compared with the code that lived in Kotlin:
 *   - native <select>: options are matched on label / text / value (an <option label="Malaysia"> with no text works),
 *     accents and zero-width characters are ignored, other <select>s are searched when the recorded one has no match,
 *     and the error lists the first options so a mismatch is visible
 *   - <input type=date | datetime-local | month>: DD/MM/YYYY, MM/DD/YYYY, YYYY-MM-DD, "15 Aug 1999", "1999" are converted
 *     to what the browser accepts (the old code wrote the raw text and the value never stuck)
 *   - text inputs for a date of birth follow the placeholder format (dd/mm/yyyy, mm-dd-yyyy, ...)
 *   - masked inputs (phone numbers) count as filled when the digits match
 *   - custom dropdowns: rows are ranked (exact > same dial code > partial) and a container holding many rows can never win
 *   - after a synthetic click the selection is verified; if the page ignored it the result carries "native" coordinates so
 *     the engine can send a REAL touch (trusted event) and then call verify
 *   - open shadow roots are searched
 *   - fields inside cross-origin iframes are reached through postMessage (no eval, so page CSP does not matter)
 */
(function () {
  "use strict";
  var g = globalThis;
  if (g.__ddgExec) return;

  var IS_TOP = true;
  try { IS_TOP = window.top === window; } catch (_) { IS_TOP = false; }

  var ELEMENT_WAIT_MS = 15000;
  var FRAME_TIMEOUT_MS = 30000;

  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function J(o) { try { return JSON.stringify(o); } catch (_) { return '{"ok":false,"err":"result not serializable"}'; } }
  function lower(s) { return String(s || "").toLowerCase(); }
  function frameKey() { try { return location.hostname || location.protocol; } catch (_) { return ""; } }

  // ------------------------------------------------------------------ text helpers
  function text(el) {
    return String(el && (el.innerText || el.textContent || el.value) || "").replace(/\s+/g, " ").trim();
  }
  // lower-case, accents removed, zero-width characters removed, whitespace collapsed
  // Full-width (＋８６), Arabic-Indic (٩١) and Persian (۹۱) digits and the full-width plus become ASCII, so a dial code written
  // that way in a list is still found by "+86" / "91".
  function normDigits(s) {
    return String(s == null ? "" : s)
      .replace(/[\uFF10-\uFF19]/g, function (c) { return String.fromCharCode(c.charCodeAt(0) - 0xFF10 + 48); })
      .replace(/[\u0660-\u0669]/g, function (c) { return String.fromCharCode(c.charCodeAt(0) - 0x0660 + 48); })
      .replace(/[\u06F0-\u06F9]/g, function (c) { return String.fromCharCode(c.charCodeAt(0) - 0x06F0 + 48); })
      .replace(/\uFF0B/g, "+");
  }
  function canon(s) {
    var t = normDigits(s == null ? "" : s);
    try { t = t.normalize("NFKD"); } catch (_) {}
    return t.replace(/[̀-ͯ​-‏⁠﻿]/g, "").toLowerCase().replace(/[\s ]+/g, " ").trim();
  }
  // Digits of an option label that can be a dial code: "+853", "中国澳门 853", "India (+91)". More than 2 numbers means
  // the element is a container of many rows, never a single option.
  function numbersOf(s) { return normDigits(s).match(/\d+/g) || []; }
  function codeOf(s) { var m = numbersOf(s); return m.length && m.length <= 2 ? m[m.length - 1] : ""; }

  function visible(el) {
    if (!el || !el.isConnected) return false;
    try {
      var w = el.ownerDocument.defaultView, st = w.getComputedStyle(el), r = el.getBoundingClientRect();
      return st.display !== "none" && st.visibility !== "hidden" && Number(st.opacity) !== 0 && r.width > 0 && r.height > 0;
    } catch (_) { return false; }
  }

  // querySelectorAll that also walks open shadow roots
  function deepAll(selector, root, out, depth) {
    root = root || document; out = out || []; depth = depth || 0;
    try { var list = root.querySelectorAll(selector); for (var i = 0; i < list.length; i++) out.push(list[i]); } catch (_) {}
    if (depth >= 3) return out;
    var all;
    try { all = root.querySelectorAll("*"); } catch (_) { return out; }
    var n = Math.min(all.length, 6000);
    for (var k = 0; k < n; k++) { if (all[k].shadowRoot) deepAll(selector, all[k].shadowRoot, out, depth + 1); }
    return out;
  }

  function dispatch(el, type) {
    var w = el.ownerDocument.defaultView;
    el.dispatchEvent(new w.Event(type, { bubbles: true, composed: true }));
  }

  // Writes .value through the native setter that belongs to the element's OWN window and OWN interface (input / textarea /
  // select). Calling a setter taken from another window or another interface throws "Illegal invocation"; this never does:
  // it tries the matching native setter, then a plain assignment, and reports whether the write was possible at all.
  function nativeValueSet(el, v) {
    var w = null;
    try { w = el.ownerDocument && el.ownerDocument.defaultView; } catch (_) {}
    var tag = lower(el && el.tagName), ctor = null;
    if (w) ctor = tag === "textarea" ? w.HTMLTextAreaElement : tag === "select" ? w.HTMLSelectElement : tag === "input" ? w.HTMLInputElement : null;
    var d = null;
    try { d = ctor && ctor.prototype ? Object.getOwnPropertyDescriptor(ctor.prototype, "value") : null; } catch (_) {}
    if (d && d.set) { try { d.set.call(el, v); return true; } catch (_) {} }
    try { el.value = v; return true; } catch (_) { return false; }
  }

  // Scrolls a control into the middle band of the screen (clear of a HUD at either edge) before it is touched, so the page is
  // seen working and taps land on what is actually visible. Does nothing when it is already there.
  async function bringIntoView(el) {
    try {
      var r = el.getBoundingClientRect(), vh = window.innerHeight || 800;
      if (r.width === 0 && r.height === 0) return;
      // v41: the band is the part of the screen the HUD leaves free (safeBand), not a fixed 12%-62%: with the HUD on top a box at 20% was
      // "inside the band" but hidden behind the HUD, and every path that returned before this call never scrolled at all
      var band = safeBand(), cy = r.top + r.height / 2, vw = window.innerWidth || 9999;
      if (cy < band.lo || cy > band.hi || r.top < 0 || r.bottom > vh || r.left < 0 || r.right > vw) { el.scrollIntoView({ block: "center", inline: "nearest" }); await sleep(220); }
    } catch (_) {}
  }
  // An input event the way a keyboard makes it (InputEvent with inputType / data): frameworks that look at event.inputType or
  // event.data, or that only show a value after real input events, ignore a bare Event("input").
  function fireInput(el, data, inputType) {
    var w = el.ownerDocument.defaultView, ev;
    try { ev = new w.InputEvent("input", { bubbles: true, composed: true, inputType: inputType, data: data }); }
    catch (_) { ev = new w.Event("input", { bubbles: true, composed: true }); }
    el.dispatchEvent(ev);
  }

  // A readable description of a thrown error: what failed, on which element, and whether it looks like a cross-frame / stale node.
  function describeError(e, el, what) {
    var msg = String((e && e.message) || e);
    var hint = /illegal invocation/i.test(msg) ? " - a DOM method was called on an object of the wrong type or from another frame" : "";
    var info = "";
    try {
      if (el) {
        info = " [element <" + lower(el.tagName) + ">" + (el.id ? "#" + el.id : "") +
          ", " + (el.constructor && el.constructor.name || "unknown constructor") +
          (el.isConnected ? "" : ", no longer attached to the page (stale)") +
          (el.ownerDocument && el.ownerDocument.defaultView !== window ? ", belongs to another frame" : "") + "]";
      }
    } catch (_) {}
    return what + " error: " + msg + hint + info;
  }

  // The same message in all places, so it says what is missing instead of only that something is.
  function noData(p) {
    return "no data value available for this field: " + p.fieldType +
      " (the step carries no value and the selected data group has no matching entry" +
      (/^dob/.test(p.fieldType || "") ? "; a date of birth value is needed in My Data or the script's default group" : "") + ")";
  }

  // ------------------------------------------------------------------ synthetic click
  function synthClick(el, noScroll) {
    if (!el) return false;
    if (!noScroll) { try { el.scrollIntoView({ block: "center", inline: "nearest" }); } catch (_) {} }
    try {
      var w = el.ownerDocument.defaultView, r = el.getBoundingClientRect();
      var base = { bubbles: true, cancelable: true, composed: true, clientX: r.left + r.width / 2, clientY: r.top + r.height / 2, button: 0, view: w };
      function ev(Ctor, type, extra) { try { el.dispatchEvent(new w[Ctor](type, Object.assign({}, base, extra || {}))); } catch (_) {} }
      ev("PointerEvent", "pointerdown", { pointerId: 1, pointerType: "mouse", isPrimary: true, buttons: 1 });
      ev("MouseEvent", "mousedown", { buttons: 1 });
      ev("PointerEvent", "pointerup", { pointerId: 1, pointerType: "mouse", isPrimary: true });
      ev("MouseEvent", "mouseup");
    } catch (_) {}
    try { el.click(); return true; } catch (_) { return false; }
  }

  // ------------------------------------------------------------------ finding the recorded element
  var FIELD_SEL = "input:not([type=hidden]),textarea,select,button,[role=combobox],[aria-haspopup],.choose_value,#selectedCountry,.hwid-selectedCountryName,[id*=selectedCountry]";
  var CUSTOM_SEL = "button,[role=combobox],[aria-haspopup],.choose_value,[data-type=fydeos_select],#selectedCountry,.hwid-selectedCountryName,[id*=selectedCountry]";

  // The "+91 v" opener of a phone field: a small element whose whole text is a dial code, next to a phone input.
  function findDialTrigger() {
    var cands = deepAll("button,[role=button],[role=combobox],[aria-haspopup],div,span,a,p,label").filter(function (e) {
      if (!visible(e)) return false;
      var t = text(e).replace(/\s+/g, "");
      if (!/^\+\d{1,4}$/.test(t)) return false;
      var r = e.getBoundingClientRect();
      return r.width < 260 && r.height < 120;
    });
    if (!cands.length) return null;
    function nearPhone(e) {
      var n = e.parentElement;
      for (var d = 0; n && d < 5; d++, n = n.parentElement) {
        if (n.querySelector("input[type=tel],input[autocomplete^=tel],input[name*=phone i],input[name*=mobile i],input[placeholder*=phone i],input[placeholder*=mobile i]")) return true;
      }
      return false;
    }
    var near = cands.filter(nearPhone);
    var pool = near.length ? near : cands;
    // innermost element holding the dial code, then climb to something clickable
    var best = pool[pool.length - 1];
    for (var i = 0; i < pool.length; i++) { if (!pool.some(function (o) { return o !== pool[i] && pool[i].contains(o); })) { best = pool[i]; break; } }
    return best.closest("button,[role=button],[role=combobox],[aria-haspopup]") || best;
  }
  function checkLike(el) {
    if (!el || el.nodeType !== 1) return false;
    var t = lower(el.type), r = lower(el.getAttribute("role"));
    return t === "checkbox" || t === "radio" || r === "checkbox" || r === "switch" || r === "radio";
  }
  // a custom-styled checkbox hides the real <input> (opacity 0 / 1px): its label or wrapper is what is on screen
  function visibleLoose(el) {
    if (visible(el)) return true;
    if (!checkLike(el) || !el.isConnected) return false;
    var labs = el.labels ? Array.prototype.slice.call(el.labels) : [];
    return labs.some(visible) || visible(el.parentElement) || (el.parentElement && visible(el.parentElement.parentElement));
  }
  // The real state of a tick box, wherever the page keeps it: the <input>, aria-checked, or a "checked" class.
  // Returns true / false, or null when nothing on the page says.
  function boxInput(el) {
    function isCb(n) { return n && n.nodeType === 1 && lower(n.tagName) === "input" && (lower(n.type) === "checkbox" || lower(n.type) === "radio"); }
    if (isCb(el)) return el;
    var lab = el.closest ? el.closest("label") : null;
    var c = [lab && lab.control, el.labels && el.labels[0] && el.labels[0].control];
    var scopes = [el, lab, el.parentElement, el.parentElement && el.parentElement.parentElement];
    for (var i = 0; i < scopes.length; i++) if (scopes[i] && scopes[i].querySelector) { try { c.push(scopes[i].querySelector("input[type=checkbox],input[type=radio]")); } catch (_) {} }
    for (var k = 0; k < c.length; k++) if (isCb(c[k])) return c[k];
    return null;
  }
  function stateOf(el) {
    var inp = boxInput(el);
    if (inp) return inp.checked;
    var n = el, d = 0;
    while (n && n.nodeType === 1 && d < 4) {
      var a = n.getAttribute("aria-checked");
      if (a === "true" || a === "mixed") return true;
      if (a === "false") return false;
      n = n.parentElement; d++;
    }
    var q = el.querySelector && el.querySelector("[aria-checked]");
    if (q) return q.getAttribute("aria-checked") === "true";
    var scopes = [el, el.parentElement];
    for (var i = 0; i < scopes.length; i++) {
      var sc = scopes[i]; if (!sc) continue;
      var all = [sc].concat(Array.prototype.slice.call(sc.querySelectorAll ? sc.querySelectorAll("*") : [], 0, 12));
      for (var j = 0; j < all.length; j++) {
        var cl = " " + lower(typeof all[j].className === "string" ? all[j].className : (all[j].getAttribute("class") || "")).replace(/[_-]+/g, " ") + " ";
        if (/ (un|not )checked /.test(cl)) return false;
        if (/ (checked|is checked|selected|ticked) /.test(cl)) return true;
      }
    }
    return null;
  }
  function isChecked(el) { return stateOf(el) === true; }
  // a cheap fingerprint of whatever the page redraws when the box flips (used when no state can be read)
  function checkSig(el) {
    var w = (el.closest && el.closest("label")) || el.parentElement || el, inp = boxInput(el);
    var h = 0, t = (w.outerHTML || "").slice(0, 1500);
    for (var i = 0; i < t.length; i++) h = (h * 31 + t.charCodeAt(i)) | 0;
    return h + ":" + (inp ? inp.checked : "") + ":" + stateOf(el);
  }
  function checkDone(el, want, s0) {
    var st = stateOf(el);
    return st !== null ? st === want : checkSig(el) !== s0;
  }
  async function setChecked(el, want, p) {
    try { await bringIntoView(el); } catch (_) {}
    var s0 = checkSig(el);
    if (stateOf(el) === want) return { ok: true, via: "already set" };
    var inp = boxInput(el);
    var targets = [];
    if (inp) targets.push(inp);
    targets.push(el);
    if (el.labels && el.labels[0]) targets.push(el.labels[0]);
    var lab = el.closest ? el.closest("label") : null;
    if (lab) targets.push(lab);
    if (el.parentElement) targets.push(el.parentElement);
    for (var i = 0; i < targets.length; i++) {
      try { if (lower(targets[i].tagName) === "input") targets[i].click(); else synthClick(targets[i]); } catch (_) {}
      await sleep(300);
      if (checkDone(el, want, s0)) return { ok: true };
    }
    // the page ignores dispatched clicks: ask the engine for a real tap on the visible box
    var vis = [el.labels && el.labels[0], el.parentElement, el].filter(function (x) { return x && visible(x); })[0] || el;
    g.__ddgPick = { check: el, want: want, s0: s0, label: "checkbox" };
    var ni = nativeInfo(visible(el) && el.getBoundingClientRect().width >= 8 ? el : vis);
    var tp = checkTapPoint(el, vis);
    if (tp) { ni.x = tp.x; ni.y = tp.y; }
    return { ok: false, err: "the checkbox did not change", native: ni, stage: "option" };
  }
  // Where to put the finger: on the box itself, never on a link inside the label (terms / privacy links open a page).
  function checkTapPoint(el, vis) {
    function inLink(n) { while (n && n.nodeType === 1) { if (lower(n.tagName) === "a" || n.hasAttribute("href")) return true; n = n.parentElement; } return false; }
    function ok(x, y) {
      if (x < 0 || y < 0 || x > (window.innerWidth || 9999) || y > (window.innerHeight || 9999)) return false;
      var t = document.elementFromPoint(x, y);
      if (!t || inLink(t)) return false;
      return t === el || el.contains(t) || (vis && vis.contains(t)) || (el.labels && el.labels[0] && el.labels[0].contains(t));
    }
    var cands = [], r;
    if (visible(el)) { r = el.getBoundingClientRect(); if (r.width >= 8) cands.push([r.left + r.width / 2, r.top + r.height / 2]); }
    // visible box-like children (custom span / svg / i drawn as the tick box)
    var kids = [];
    [el.labels && el.labels[0], el.parentElement].forEach(function (c) {
      if (!c) return;
      Array.prototype.forEach.call(c.querySelectorAll("span,i,svg,div,b,em"), function (k) {
        var q = k.getBoundingClientRect();
        if (q.width >= 8 && q.width <= 48 && q.height >= 8 && q.height <= 48 && !k.children.length && !text(k) && visible(k) && !inLink(k)) kids.push(q);
      });
    });
    kids.forEach(function (q) { cands.push([q.left + q.width / 2, q.top + q.height / 2]); });
    // the leading edge of the label / wrapper (the box is drawn there), top-left
    [vis, el.parentElement].forEach(function (c) {
      if (!c) return;
      r = c.getBoundingClientRect();
      if (r.width < 4) return;
      var my = r.top + Math.min(r.height / 2, 14);
      [10, 16, 24, 32].forEach(function (dx) { cands.push([r.left + dx, my]); });
      cands.push([r.left + 12, r.top + r.height / 2]);
    });
    for (var i = 0; i < cands.length; i++) if (ok(cands[i][0], cands[i][1])) return { x: cands[i][0], y: cands[i][1] };
    return null;
  }
  // v41: "host selector >>> selector inside its open shadow root" (written by the recorder for fields inside shadow DOM)
  function queryCss(css) {
    css = String(css || "");
    if (css.indexOf(" >>> ") < 0) return document.querySelector(css);
    var segs = css.split(" >>> "), roots = [document];
    for (var i = 0; i < segs.length; i++) {
      var next = [];
      for (var r = 0; r < roots.length; r++) {
        var n = null; try { n = roots[r].querySelector(segs[i]); } catch (_) {}
        if (!n) continue;
        if (i === segs.length - 1) return n;
        if (n.shadowRoot) next.push(n.shadowRoot);
      }
      roots = next;
      if (!roots.length) return null;
    }
    return null;
  }
  function findElement(p) {
    var tries = [
      function () { return p.id ? (document.getElementById(p.id) || (String(p.css || "").indexOf(" >>> ") < 0 ? deepAll('[id="' + String(p.id).replace(/"/g, '\\"') + '"]')[0] : null)) : null; },
      function () { return p.css ? queryCss(p.css) : null; },
      function () { return p.xpath ? document.evaluate(p.xpath, document, null, 9, null).singleNodeValue : null; },
      function () { return p.name ? document.getElementsByName(p.name)[0] : null; }
    ];
    for (var i = 0; i < tries.length; i++) {
      try { var el = tries[i](); if (visibleLoose(el)) return el; } catch (_) {}
    }
    // ids with a counter in them (react-select-3-input, :r5:, ember123...) change on every page load: match the fixed parts
    try {
      var unstable = [];
      if (p.id) unstable.push(p.id);
      (String(p.css || "").match(/#[A-Za-z_][\w:.\-]*/g) || []).forEach(function (m) { unstable.push(m.slice(1)); });
      for (var u = 0; u < unstable.length; u++) {
        var uid = unstable[u], mm = uid.match(/^(.*?[-_])(\d+)([-_].*)?$/);
        if (!mm || mm[1].length < 3) continue;
        var sel = '[id^="' + mm[1] + '"]' + (mm[3] ? '[id$="' + mm[3] + '"]' : "");
        var rest = String(p.css || "").replace("#" + uid, "").trim();   // keep whatever followed the id ("#x-3-input > span")
        var cand = null;
        try { cand = Array.prototype.slice.call(document.querySelectorAll(sel)).filter(visibleLoose)[0]; } catch (_) {}
        if (cand && !rest) return cand;
        if (cand && rest === String(p.css || "").replace("#" + uid, "").trim() && String(p.css).trim() === "#" + uid) return cand;
      }
    } catch (_) {}
    var all = deepAll(FIELD_SEL).filter(visible);
    if (p.fieldType === "countrycode") {
      var cc = findDialTrigger();
      if (cc) return cc;
    }
    var hints = (p.hints || []).map(lower);
    for (var h = 0; h < hints.length; h++) {
      if (!hints[h]) continue;
      for (var k = 0; k < all.length; k++) {
        var e = all[k];
        var hay = lower((e.name || "") + " " + (e.id || "") + " " + (e.getAttribute("placeholder") || "") + " " + (e.getAttribute("aria-label") || "") + " " + text(e));
        if (hay.indexOf(hints[h]) >= 0) return e;
      }
    }
    // Last resort: a hidden / zero-size / not-yet-shown field the script was recorded on (it is filled by script, no finger needed)
    try {
      for (var q = 0; q < tries.length; q++) { try { var he = tries[q](); if (he && he.isConnected && lower(he.type) !== "hidden") return he; } catch (_) {} }
      var anyAll = deepAll("input:not([type=hidden]),textarea,select");
      for (var h2 = 0; h2 < hints.length; h2++) {
        if (!hints[h2]) continue;
        for (var k2 = 0; k2 < anyAll.length; k2++) {
          var e2 = anyAll[k2];
          var hay2 = lower((e2.name || "") + " " + (e2.id || "") + " " + (e2.getAttribute("placeholder") || "") + " " + (e2.getAttribute("aria-label") || ""));
          if (hay2.indexOf(hints[h2]) >= 0) return e2;
        }
      }
    } catch (_) {}
    return null;
  }

  // ------------------------------------------------------------------ dates
  var MONTHS = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"];
  function pad(n) { n = String(n); return n.length < 2 ? "0" + n : n; }
  function ymd(y, m, d) {
    y = +y; m = +m; d = +d;
    if (!(y >= 1000 && y <= 9999 && m >= 1 && m <= 12 && d >= 1 && d <= 31)) return null;
    var dt = new Date(Date.UTC(y, m - 1, d));
    if (dt.getUTCFullYear() !== y || dt.getUTCMonth() !== m - 1 || dt.getUTCDate() !== d) return null;
    return { y: y, m: m, d: d };
  }
  // returns {y,m,d} or null. A bare year becomes 1 January of that year.
  // two-digit year: 09 -> 2009, 99 -> 1999 (anything not in the future is taken as 20xx)
  function fullYear(yy) { return yy <= (new Date().getFullYear() % 100) ? 2000 + yy : 1900 + yy; }
  function parseDate(s) {
    s = String(s || "").trim();
    var m;
    if ((m = s.match(/^(\d{4})[-\/.](\d{1,2})[-\/.](\d{1,2})$/))) return ymd(m[1], m[2], m[3]);
    if ((m = s.match(/^(\d{1,2})[-\/.](\d{1,2})[-\/.](\d{4})$/))) {
      var a = +m[1], b = +m[2];
      if (a > 12) return ymd(m[3], b, a);       // 25/12/1999
      if (b > 12) return ymd(m[3], a, b);       // 12/25/1999
      return ymd(m[3], b, a);                   // ambiguous: day first (same assumption the scanner made)
    }
    if ((m = s.match(/^(\d{4})(\d{2})(\d{2})$/))) return ymd(m[1], m[2], m[3]);
    // 12/07/09 (two-digit year) and 12/may/2001, 12-May-01, 12 May 01 (month as a word, any separator)
    if ((m = s.match(/^(\d{1,2})\s*[-\/. ]\s*(\d{1,2}|[A-Za-z]{3,9})\.?\s*[-\/. ,]\s*(\d{2}|\d{4})$/))) {
      var yy = m[3].length === 2 ? fullYear(+m[3]) : +m[3];
      if (/^[A-Za-z]/.test(m[2])) {
        var im = MONTHS.indexOf(lower(m[2]).slice(0, 3));
        return im >= 0 ? ymd(yy, im + 1, m[1]) : null;
      }
      var da = +m[1], mb = +m[2];
      if (da > 12) return ymd(yy, mb, da);
      if (mb > 12) return ymd(yy, da, mb);
      return ymd(yy, mb, da);                   // day first
    }
    if ((m = s.match(/^(\d{4})\s*[-\/. ]\s*([A-Za-z]{3,9})\.?\s*[-\/. ]\s*(\d{1,2})$/))) {
      var iy = MONTHS.indexOf(lower(m[2]).slice(0, 3)); return iy >= 0 ? ymd(m[1], iy + 1, m[3]) : null;
    }
    if ((m = s.match(/^(\d{1,2})\s+([A-Za-z]{3,9})\.?,?\s+(\d{4})$/))) {
      var i1 = MONTHS.indexOf(lower(m[2]).slice(0, 3)); return i1 >= 0 ? ymd(m[3], i1 + 1, m[1]) : null;
    }
    if ((m = s.match(/^([A-Za-z]{3,9})\.?\s+(\d{1,2}),?\s+(\d{4})$/))) {
      var i2 = MONTHS.indexOf(lower(m[1]).slice(0, 3)); return i2 >= 0 ? ymd(m[3], i2 + 1, m[2]) : null;
    }
    if (/^\d{4}$/.test(s)) return ymd(s, 1, 1);
    return null;
  }
  // Format a parsed date for a text box that shows its expected pattern in the placeholder (dd/mm/yyyy ...).
  function formatForPlaceholder(d, placeholder) {
    var ph = lower(placeholder);
    var m = ph.match(/(d{1,2}|m{1,2}|y{2,4})\s*([\/\-.])\s*(d{1,2}|m{1,2}|y{2,4})\s*[\/\-.]\s*(d{1,2}|m{1,2}|y{2,4})/);
    if (!m) return null;
    var parts = [m[1], m[3], m[4]], sep = m[2], out = [];
    for (var i = 0; i < 3; i++) {
      var t = parts[i][0];
      if (t === "d") out.push(parts[i].length === 2 ? pad(d.d) : String(d.d));
      else if (t === "m") out.push(parts[i].length === 2 ? pad(d.m) : String(d.m));
      else out.push(parts[i].length === 4 ? String(d.y) : String(d.y).slice(-2));
    }
    return out.join(sep);
  }

  // The page's own date text ("30 Nov 2026", "Nov 30, 2026", "30-Nov-2026", "2026-11-30") shows the format to write.
  var MONTH_FULL = ["January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December"];
  function formatLikeSample(d, sample) {
    var t = String(sample || "").trim(), m;
    if (!t) return null;
    function mon(w) { var full = w.length > 3 && !/^(sept?)$/i.test(w); var n = full ? MONTH_FULL[d.m - 1] : MONTH_FULL[d.m - 1].slice(0, 3); return w === w.toUpperCase() ? n.toUpperCase() : (w === w.toLowerCase() ? n.toLowerCase() : n); }
    if ((m = t.match(/^(\d{1,2})(\s+|-)([A-Za-z]{3,9})\.?(,?\s+|-)(\d{4})$/))) return (m[1].length === 2 ? pad(d.d) : String(d.d)) + m[2] + mon(m[3]) + m[4] + d.y;
    if ((m = t.match(/^([A-Za-z]{3,9})\.?\s+(\d{1,2})(st|nd|rd|th)?,?\s+(\d{4})$/))) return mon(m[1]) + " " + (m[2].length === 2 ? pad(d.d) : String(d.d)) + (t.indexOf(",") >= 0 ? "," : "") + " " + d.y;
    if ((m = t.match(/^(\d{4})([-\/.])(\d{2})[-\/.](\d{2})$/))) return d.y + m[2] + pad(d.m) + m[2] + pad(d.d);
    return null;
  }

  // ------------------------------------------------------------------ country names in any language
  // "Turkey" = "Türkiye" = "Turquie" = "Турция"; "USA" = "United States" = "Estados Unidos". The browser itself knows every
  // country's name in every language (Intl.DisplayNames): build a name -> ISO code index once and compare CODES, not spellings.
  var CTRY_EXTRA = {
    "usa": "US", "us": "US", "u s a": "US", "u s": "US", "america": "US", "united states of america": "US", "united states": "US",
    "uk": "GB", "u k": "GB", "great britain": "GB", "britain": "GB", "england": "GB", "united kingdom": "GB",
    "uae": "AE", "emirates": "AE", "korea": "KR", "south korea": "KR", "republic of korea": "KR", "korea republic of": "KR",
    "north korea": "KP", "russia": "RU", "russian federation": "RU", "czech republic": "CZ", "czechia": "CZ",
    "ivory coast": "CI", "cote d ivoire": "CI", "burma": "MM", "myanmar": "MM", "swaziland": "SZ", "eswatini": "SZ",
    "macedonia": "MK", "north macedonia": "MK", "vietnam": "VN", "viet nam": "VN", "turkey": "TR", "turkiye": "TR",
    "holland": "NL", "netherlands": "NL", "macau": "MO", "macao": "MO", "palestine": "PS", "taiwan": "TW", "iran": "IR",
    "syria": "SY", "laos": "LA", "moldova": "MD", "tanzania": "TZ", "bolivia": "BO", "venezuela": "VE", "brunei": "BN",
    "cape verde": "CV", "east timor": "TL", "timor leste": "TL", "vatican": "VA", "vatican city": "VA", "hong kong": "HK",
    "drc": "CD", "dr congo": "CD", "democratic republic of the congo": "CD", "republic of the congo": "CG", "congo brazzaville": "CG",
    "falkland islands": "FK", "micronesia": "FM", "saint kitts and nevis": "KN", "st kitts and nevis": "KN", "ireland": "IE",
    "bosnia": "BA", "bosnia and herzegovina": "BA", "trinidad": "TT", "uk and northern ireland": "GB", "brasil": "BR", "deutschland": "DE",
    "espana": "ES", "italia": "IT", "nederland": "NL", "osterreich": "AT", "schweiz": "CH", "suisse": "CH", "svizzera": "CH"
  };
  function cnorm(s) {
    s = String(s || "");
    try { s = s.normalize("NFD").replace(/[\u0300-\u036f]/g, ""); } catch (_) {}
    s = s.toLowerCase().replace(/&/g, " and ").replace(/[^\p{L}\p{N}\s]/gu, " ").replace(/\s+/g, " ").trim();
    return s;
  }
  function regionIndex() {
    if (g.__ddgRegionIdx) return g.__ddgRegionIdx;
    var idx = {}, locs = [], seen = {};
    function addLoc(l) { if (l && !seen[l]) { seen[l] = 1; locs.push(l); } }
    addLoc("en");
    try { addLoc(document.documentElement.lang); } catch (_) {}
    try { (navigator.languages || []).forEach(addLoc); } catch (_) {}
    ["es", "fr", "de", "it", "pt", "ru", "tr", "ar", "zh", "ja", "ko", "hi", "id", "nl", "pl", "vi", "th", "uk", "fa", "he", "sv", "cs", "el", "ro", "hu", "ms", "bn", "ur"].forEach(addLoc);
    var A = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    locs.forEach(function (loc) {
      var dn = null;
      try { dn = new Intl.DisplayNames([loc], { type: "region", fallback: "none" }); } catch (_) { return; }
      for (var i = 0; i < 26; i++) for (var j = 0; j < 26; j++) {
        var code = A.charAt(i) + A.charAt(j), nm;
        try { nm = dn.of(code); } catch (_) { nm = null; }
        if (!nm || nm === code) continue;
        var k = cnorm(nm); if (k && !idx[k]) idx[k] = code;
        idx["#" + code] = 1;
      }
    });
    Object.keys(CTRY_EXTRA).forEach(function (k) { idx[k] = CTRY_EXTRA[k]; });
    g.__ddgRegionIdx = idx;
    return idx;
  }
  var _ctryCache = {};
  // ISO code of a country written in any language ("" when the text is not a country name)
  function countryOf(txt) {
    var raw = String(txt || "");
    if (_ctryCache.hasOwnProperty(raw)) return _ctryCache[raw];
    var idx = regionIndex(), out = "";
    var flagless = raw.replace(/[\uD83C][\uDDE6-\uDDFF]/g, " ");
    var vars = [flagless, flagless.replace(/\([^)]*\)/g, " "), flagless.replace(/\+\s*\d+/g, " ")];
    var m = flagless.match(/\(([^)]+)\)/g); if (m) m.forEach(function (x) { vars.push(x.slice(1, -1)); });
    vars.push(flagless.replace(/\([^)]*\)/g, " ").replace(/\+\s*\d+/g, " "));
    flagless.split(/\s[-\u2013\u2014\/|]\s/).forEach(function (x) { vars.push(x); });
    for (var i = 0; i < vars.length && !out; i++) {
      var k = cnorm(vars[i]); if (!k) continue;
      if (idx[k]) out = idx[k];
      else if (/^[a-z]{2}$/.test(k) && idx["#" + k.toUpperCase()]) out = k.toUpperCase();
    }
    _ctryCache[raw] = out;
    return out;
  }
  function sameCountry(a, b) { var x = countryOf(a); return !!x && x === countryOf(b); }

  // ------------------------------------------------------------------ currencies
  // A currency can be written as a code (USD), a name in any language (US Dollar, Dólar estadounidense) or a symbol (€).
  // currencyOf() returns the ISO 4217 code of a SHORT label, or "" when the text names none, names several (a container
  // holding the whole list) or only gives an ambiguous symbol ($ is a dozen currencies).
  var CUR_FALLBACK = "USD EUR GBP JPY CNY INR AUD CAD CHF HKD SGD NZD SEK NOK DKK KRW MXN BRL RUB ZAR TRY AED SAR PLN THB IDR MYR PHP CZK HUF ILS CLP COP PEN ARS EGP NGN KES PKR BDT VND UAH RON BGN HRK ISK TWD QAR KWD".split(" ");
  function curIndex() {
    if (g.__ddgCurIdx) return g.__ddgCurIdx;
    var codes = CUR_FALLBACK.slice();
    try { if (Intl.supportedValuesOf) codes = Intl.supportedValuesOf("currency"); } catch (_) {}
    var byName = {}, codeSet = {}, symbolOwners = {}, locs = ["en"];
    try { var dl = document.documentElement.lang; if (dl && locs.indexOf(dl) < 0) locs.push(dl); } catch (_) {}
    try { (navigator.languages || []).forEach(function (l) { if (locs.indexOf(l) < 0) locs.push(l); }); } catch (_) {}
    codes.forEach(function (c) { codeSet[c] = 1; });
    locs.forEach(function (loc) {
      var dn = null;
      try { dn = new Intl.DisplayNames([loc], { type: "currency", fallback: "none" }); } catch (_) { return; }
      codes.forEach(function (c) {
        var nm = null; try { nm = dn.of(c); } catch (_) {}
        var k = nm && cnorm(nm); if (k && !byName[k]) byName[k] = c;
      });
    });
    codes.forEach(function (c) {
      try {
        var parts = new Intl.NumberFormat("en", { style: "currency", currency: c, currencyDisplay: "narrowSymbol" }).formatToParts(1);
        parts.forEach(function (pt) { if (pt.type === "currency" && pt.value !== c) (symbolOwners[pt.value] = symbolOwners[pt.value] || []).push(c); });
      } catch (_) {}
    });
    g.__ddgCurIdx = { byName: byName, codeSet: codeSet, symbolOwners: symbolOwners };
    return g.__ddgCurIdx;
  }
  function currencyOf(txt) {
    var raw = String(txt == null ? "" : txt).replace(/\s+/g, " ").trim();
    if (!raw || raw.length > 60) return "";
    var ix = curIndex(), found = {}, n = 0, m, re = /(^|[^A-Za-z])([A-Z]{3})(?![A-Za-z])/g;
    if (/^[A-Za-z]{3}$/.test(raw) && ix.codeSet[raw.toUpperCase()]) return raw.toUpperCase();   // "usd"
    while ((m = re.exec(raw))) if (ix.codeSet[m[2]] && !found[m[2]]) { found[m[2]] = 1; n++; }
    if (n === 1) return Object.keys(found)[0];
    if (n > 1) return "";                                      // several codes: a list, not one row
    var vars = [raw, raw.replace(/\([^)]*\)/g, " "), raw.replace(/[\p{Sc}]/gu, " ")];
    var par = raw.match(/\(([^)]+)\)/g); if (par) par.forEach(function (x) { vars.push(x.slice(1, -1)); });
    raw.split(/\s[-\u2013\u2014\/|]\s/).forEach(function (x) { vars.push(x); });
    for (var i = 0; i < vars.length; i++) { var k = cnorm(vars[i]); if (k && ix.byName[k]) return ix.byName[k]; }
    var sym = raw.replace(/\s+/g, ""), own = ix.symbolOwners[sym];
    return own && own.length === 1 ? own[0] : "";
  }
  function sameCurrency(a, b) { var x = currencyOf(a); return !!x && x === currencyOf(b); }

  // ------------------------------------------------------------------ comparing what the page shows with what we wanted
  // For masked inputs: "(987) 654-3210" is the same number as "9876543210".
  function sameEntered(actual, wanted) {
    if (actual === wanted) return true;
    var a = canon(actual), w = canon(wanted);
    if (a === w) return true;
    var da = String(actual).replace(/\D/g, ""), dw = String(wanted).replace(/\D/g, "");
    return dw.length >= 4 && da === dw;
  }
  function valueMatches(cur, p, loose) {
    var c = canon(cur), w = canon(p.wanted);
    if (!c || !w) return false;
    if (p.fieldType === "countrycode") { var wd = w.replace(/\D/g, ""); return !!wd && (codeOf(c) === wd || numbersOf(c).indexOf(wd) >= 0 && numbersOf(c).length <= 2); }
    if (c === w) return true;
    if (p.fieldType === "country" && sameCountry(cur, p.wanted)) return true;
    if (p.fieldType === "currency" && sameCurrency(cur, p.wanted)) return true;
    return !!loose && (c.indexOf(w) >= 0 || (c.length >= 3 && w.indexOf(c) >= 0));
  }

  // ------------------------------------------------------------------ date parts (month / day / year lists)
  // p.fieldType dobmonth|dobday|dobyear -> {kind, n}; accepts a full date, a month name, or a number.
  function datePart(p) {
    var ft = p.fieldType, w = String(p.wanted == null ? "" : p.wanted).trim();
    if (ft !== "dobmonth" && ft !== "dobday" && ft !== "dobyear") return null;
    var kind = ft === "dobmonth" ? "m" : ft === "dobday" ? "d" : "y";
    var full = parseDate(w);
    if (full && !/^\d{4}$/.test(w)) return { kind: kind, n: kind === "m" ? full.m : kind === "d" ? full.d : full.y };
    var mi = MONTHS.indexOf(lower(w).slice(0, 3));
    if (kind === "m" && mi >= 0 && /^[a-z]/i.test(w)) return { kind: kind, n: mi + 1 };
    var num = parseInt(w.replace(/\D/g, ""), 10);
    if (!(num >= 0)) return null;
    if (kind === "y" && num < 100) num += num > 30 ? 1900 : 2000;
    return { kind: kind, n: num };
  }
  // does one option string (already canonical) stand for this date part?
  function datePartMatches(str, dp) {
    str = lower(str).trim();
    if (!str) return false;
    if (dp.kind === "m") {
      var mi = MONTHS.indexOf(str.slice(0, 3));
      if (mi >= 0 && /^[a-z]/.test(str)) return mi + 1 === dp.n;
      if (/^0?\d{1,2}$/.test(str)) return +str === dp.n;
      return false;
    }
    if (dp.kind === "d") return /^0?\d{1,2}(st|nd|rd|th)?$/.test(str) && parseInt(str, 10) === dp.n;
    return /^\d{2,4}$/.test(str) && (str.length === 4 ? +str === dp.n : (+str % 100) === (dp.n % 100));
  }

  // ------------------------------------------------------------------ native <select>
  function optStrings(o) {
    var a = [o.label, o.text, o.textContent, o.value, o.getAttribute("data-name"), o.getAttribute("aria-label")];
    var out = [];
    for (var i = 0; i < a.length; i++) { var c = canon(a[i]); if (c && out.indexOf(c) < 0) out.push(c); }
    return out;
  }
  // 0 exact, 1 starts with, 2 contains, -1 none
  function selectTier(o, p) {
    var strs = optStrings(o), target = canon(p.wanted), best = -1;
    var dp = datePart(p);
    if (dp) {
      for (var j = 0; j < strs.length; j++) if (datePartMatches(strs[j], dp)) return 0;
      return -1;
    }
    if (!target) return -1;
    var wd = target.replace(/\D/g, "");
    var wcc = (p.fieldType === "country" || (p.fieldType === "countrycode" && !wd)) ? countryOf(p.wanted) : "";
    var wcu = p.fieldType === "currency" ? currencyOf(p.wanted) : "";
    for (var i = 0; i < strs.length; i++) {
      var s = strs[i], t = -1;
      if (s === target) t = 0;
      else if (wcu && currencyOf(s) === wcu) t = 1;
      else if (wcc && countryOf(s) === wcc) t = 1;
      else if (p.fieldType === "countrycode" && wd && codeOf(s) === wd) t = 1;
      else if (s.indexOf(target) === 0) t = 1;
      else if (s.indexOf(target) >= 0) t = 2;
      if (t >= 0 && (best < 0 || t < best)) best = t;
    }
    return best;
  }
  function bestOption(sel, p) {
    var best = null, bt = 9, opts = sel.options;
    for (var i = 0; i < opts.length; i++) {
      var t = selectTier(opts[i], p);
      if (t >= 0 && t < bt) { best = opts[i]; bt = t; if (t === 0) break; }
    }
    return best ? { opt: best, tier: bt } : null;
  }
  function selectOptionSample(sel) {
    var out = [], n = Math.min(sel.options.length, 6);
    for (var i = 0; i < n; i++) out.push(String(sel.options[i].label || sel.options[i].text || sel.options[i].value).slice(0, 18));
    return "options(" + sel.options.length + "): " + out.join(" | ");
  }
  function setNativeSelect(sel, opt) {
    var w = sel.ownerDocument.defaultView;
    try { opt.selected = true; } catch (_) {}
    try {
      var d = Object.getOwnPropertyDescriptor(w.HTMLSelectElement.prototype, "value");
      if (d && d.set) d.set.call(sel, opt.value); else sel.value = opt.value;
    } catch (_) { try { sel.value = opt.value; } catch (_) {} }
    dispatch(sel, "input"); dispatch(sel, "change");
    return sel.selectedIndex === opt.index;
  }
  // v41: a multi-select step keeps ALL picked values as a JSON list: ["JavaScript","Python"]
  function parseMulti(w) {
    var t = String(w == null ? "" : w).trim();
    if (t.charAt(0) === "[" && t.charAt(t.length - 1) === "]") {
      try { var a = JSON.parse(t); if (Array.isArray(a)) return a.map(function (x) { return String(x).trim(); }).filter(Boolean); } catch (_) {}
    }
    return t ? [t] : [];
  }
  function fillMultiSelect(el, p) {
    var list = parseMulti(p.wanted), chosen = [], missing = [];
    for (var i = 0; i < list.length; i++) {
      var hit = bestOption(el, Object.assign({}, p, { wanted: list[i] }));
      if (hit) chosen.push(hit.opt); else missing.push(list[i]);
    }
    if (!chosen.length) return { ok: false, err: "no option matches " + list.join(", ") + " (" + selectOptionSample(el) + ")" };
    for (var k = 0; k < el.options.length; k++) { var o = el.options[k]; try { o.selected = chosen.indexOf(o) >= 0; } catch (_) {} }
    dispatch(el, "input"); dispatch(el, "change");
    var sel = Array.prototype.filter.call(el.options, function (o) { return o.selected; }).length;
    return sel === chosen.length && !missing.length ? { ok: true, via: "multi-select" } : { ok: false, err: missing.length ? "no option matches " + missing.join(", ") : "multi-select would not change" };
  }
  // a custom multi-select (chips + a list): open it and pick every wanted value, one after the other
  async function chooseCustomAny(el, p) {
    var ws = parseMulti(p.wanted);
    if (ws.length <= 1) return chooseCustom(el, ws.length ? Object.assign({}, p, { wanted: ws[0] }) : p);
    var last = { ok: true };
    for (var i = 0; i < ws.length; i++) {
      last = await chooseCustom(el, Object.assign({}, p, { wanted: ws[i] }));
      if (!last || last.ok === false) return last || { ok: false, err: "could not pick " + ws[i] };
      await sleep(300);
    }
    return last;
  }
  function fillSelect(el, p) {
    if (el.multiple) return fillMultiSelect(el, p);
    var hit = bestOption(el, p), via = "recorded select";
    if (!hit && !datePart(p)) {
      // The recorded select may be a different one than the page uses now: look for a select that has the option.
      var others = deepAll("select").filter(function (s) { return s !== el && s.options.length > 1 && visible(s); });
      var hints = (p.hints || []).map(lower).filter(Boolean);
      var bestSel = null, bestScore = -1;
      for (var i = 0; i < others.length; i++) {
        var h = bestOption(others[i], p);
        if (!h) continue;
        var hay = lower((others[i].name || "") + " " + (others[i].id || "") + " " + (others[i].getAttribute("aria-label") || ""));
        var score = 10 - h.tier;
        for (var k = 0; k < hints.length; k++) if (hints[k].length > 2 && hay.indexOf(hints[k]) >= 0) score += 5;
        if (score > bestScore) { bestScore = score; bestSel = { sel: others[i], hit: h }; }
      }
      if (bestSel) { el = bestSel.sel; hit = bestSel.hit; via = "other select"; }
    }
    if (!hit) return { ok: false, err: "no option matches " + p.wanted + " (" + selectOptionSample(el) + ")" };
    var ok = setNativeSelect(el, hit.opt);
    return ok ? { ok: true, via: via } : { ok: false, err: "select would not change to " + (hit.opt.label || hit.opt.text) };
  }

  // ------------------------------------------------------------------ custom dropdowns (div / li / span lists)
  var OPT_SEL = "[role=option],[role=menuitem],li,button,[data-value],[data-country],.dropdown-item,.country-item,.year-item,.MuiMenuItem-root,.ant-select-item-option,.hwid-country-item,.hwid-country-list li,div,span,a,p";

  // What a row is called: its text, else its accessible name (aria-label / title / data-name / the alt of a flag image).
  function optLabel(el) {
    var t = text(el);
    if (t) return t;
    try {
      var a = el.getAttribute("aria-label") || el.getAttribute("title") || el.getAttribute("data-name") || el.getAttribute("data-country-name") || "";
      if (a) return String(a).replace(/\s+/g, " ").trim();
      var im = el.querySelector && el.querySelector("img[alt]");
      if (im && im.getAttribute("alt")) return String(im.getAttribute("alt")).replace(/\s+/g, " ").trim();
    } catch (_) {}
    return "";
  }
  function findOptions() {
    return deepAll(OPT_SEL).filter(function (o) {
      if (!visible(o)) return false;
      var t = optLabel(o);
      return t.length > 0 && t.length <= 80;
    });
  }
  // 0 exact, 1 exact dial code, 2 partial; -1 no match
  function optionTier(el, p) {
    var label = canon(optLabel(el));
    var val = canon(el.getAttribute("data-value") || el.getAttribute("data-country") || el.getAttribute("value") || "");
    var target = canon(p.wanted);
    var dp = datePart(p);
    if (dp) return (datePartMatches(label, dp) || (val && datePartMatches(val, dp))) ? 0 : -1;
    if (!target) return -1;
    if (label === target || val === target) return 0;
    if (p.fieldType === "currency") {
      var wcu = currencyOf(p.wanted);
      if (wcu && (currencyOf(optLabel(el)) === wcu || (val && currencyOf(val) === wcu))) return 1;
    }
    if (p.fieldType === "country" || (p.fieldType === "countrycode" && !target.replace(/\D/g, ""))) {
      var wcc2 = countryOf(p.wanted);
      if (wcc2 && (countryOf(text(el)) === wcc2 || (val && countryOf(val) === wcc2))) return 1;
    }
    if (p.fieldType === "countrycode") {
      var want = target.replace(/\D/g, "");
      // a country NAME stored in the code pool ("malaysia"): match the row by its name
      if (!want) return (label.indexOf(target) === 0 || label.indexOf(" " + target) >= 0 || label.indexOf(target) >= 0) ? 1 : -1;
      var nums = numbersOf(label);
      if (label === "+" + want) return 0;
      if (nums.length <= 3 && new RegExp("\\+\\s*" + want + "(?!\\d)").test(label)) return 1;
      if (nums.length >= 1 && nums.length <= 2 && (nums[nums.length - 1] === want || nums[0] === want)) return 2;
      if (val && codeOf(val) === want) return 1;
      return -1;
    }
    if (label.indexOf(target) >= 0 || (val && val.indexOf(target) >= 0)) return 2;
    return -1;
  }
  // best tier first, then the SHORTEST text: a row always beats the container that holds it
  function pickOption(opts, p) {
    var best = null, bt = 9, bl = 1e9;
    for (var i = 0; i < opts.length; i++) {
      var t = optionTier(opts[i], p);
      if (t < 0) continue;
      var len = text(opts[i]).length;
      if (t < bt || (t === bt && len < bl)) { best = opts[i]; bt = t; bl = len; }
    }
    return best;
  }
  // the element that really owns the click handler: row / li / pointer cursor, never a block holding many rows
  function rowOf(el) {
    var best = el, n = el;
    for (var i = 0; i < 4 && n.parentElement; i++) {
      n = n.parentElement;
      var t = text(n);
      if (t.length > 80 || numbersOf(t).length > 2) break;
      if (n.matches("li,[role=option],[role=menuitem],[data-value],[onclick],a,button")) { best = n; break; }
      try { if (n.ownerDocument.defaultView.getComputedStyle(n).cursor === "pointer") best = n; } catch (_) {}
    }
    return best;
  }
  function scrollParent(n) {
    for (; n && n !== document.body && n !== document.documentElement; n = n.parentElement || (n.getRootNode && n.getRootNode().host) || null) {
      try {
        if (n.scrollHeight > n.clientHeight + 8 && /(auto|scroll|overlay)/.test(n.ownerDocument.defaultView.getComputedStyle(n).overflowY)) return n;
      } catch (_) {}
    }
    return null;
  }
  // the selection really happened if the list went away or the control now shows the wanted value
  // the box that holds a row and its sibling rows
  function listBoxOf(row) {
    var n = row && (row.parentElement || row.parentNode);
    for (var i = 0; n && i < 4; i++, n = n.parentElement || n.parentNode || n.host) if (n.children && n.children.length >= 3 && Array.prototype.filter.call(n.children, function (c) { return c.tagName !== "INPUT" && text(c); }).length >= 3) return n;   // rows, not the two spans + radio of ONE row
    return null;
  }
  // What the control shows now, when it POSITIVELY names a different country / code / currency than the wanted one ("" otherwise:
  // an unreadable label, a flag only or an ambiguous "$" is never reported as a mismatch).
  function shownMismatch(p) {
    var ft = p.fieldType;
    if (ft !== "country" && ft !== "countrycode" && ft !== "currency") return "";
    var live = null; try { live = findElement(p); } catch (_) {}
    if (!live) return "";
    var shown = text(live) || (live.value != null ? String(live.value) : "");
    if (!shown || shown.length > 60) return "";
    if (ft === "country") { var a = countryOf(shown), b = countryOf(p.wanted); return a && b && a !== b ? shown : ""; }
    if (ft === "currency") { var c1 = currencyOf(shown), c2 = currencyOf(p.wanted); return c1 && c2 && c1 !== c2 ? shown : ""; }
    var wd = String(p.wanted == null ? "" : p.wanted).replace(/\D/g, ""), sc = codeOf(shown);
    return wd && sc && sc !== wd && numbersOf(shown).indexOf(wd) < 0 ? shown : "";
  }
  function settled(p, found, box, sig0) {
    var live = findElement(p);
    if (live && valueMatches(text(live) || live.value || "", p, true)) return true;
    if (!found.isConnected || !visible(found)) {
      // the row is gone: that is a pick only if the list closed. A long list that redraws its rows while it moves is still open.
      if (box && box.isConnected && (box.nodeType === 11 || visible(box)) && Array.prototype.filter.call(box.children, function (c) { return isTop(c); }).length >= 3) return false;
      // The list closed, but a closed list is not proof: the control must not still show another country / code / currency.
      if (shownMismatch(p)) return false;
      // no box to look at (rows in a shadow tree): the list is gone only if the screen no longer looks the same
      if (!box && sig0 !== undefined) return pointSig() !== sig0;
      return true;
    }
    return false;
  }

  // The native HUD sits over the top or bottom part of the screen and page script cannot see it. Real touches must
  // stay in the band it leaves free.
  function safeBand() {
    var vh = window.innerHeight || 800;
    return g.__ddgHudTop ? { lo: vh * 0.38, hi: vh * 0.96 } : { lo: vh * 0.04, hi: vh * 0.64 };
  }
  // the part of an element that is really on screen: its box cut by every clipping ancestor and the viewport
  function visibleRect(el) {
    var r = el.getBoundingClientRect(), vw = window.innerWidth || 9999, vh = window.innerHeight || 9999;
    var L = Math.max(r.left, 0), T = Math.max(r.top, 0), R = Math.min(r.right, vw), B = Math.min(r.bottom, vh);
    for (var n = el.parentElement; n && n !== document.body && n !== document.documentElement; n = n.parentElement) {
      try {
        var st = n.ownerDocument.defaultView.getComputedStyle(n);
        if (/(hidden|auto|scroll|clip)/.test(st.overflowY + " " + st.overflowX)) {
          var c = n.getBoundingClientRect();
          L = Math.max(L, c.left); T = Math.max(T, c.top); R = Math.min(R, c.right); B = Math.min(B, c.bottom);
        }
      } catch (_) {}
    }
    return { left: L, top: T, right: Math.max(R, L), bottom: Math.max(B, T), width: Math.max(R - L, 0), height: Math.max(B - T, 0) };
  }
  // Stop the page from panning while a real finger drag is sent over a wheel: every touchmove is cancelled before the
  // browser can use it to scroll or to hide the toolbar. The wheel's own touch handlers still receive the events.
  function lockPage(on) {
    var L = g.__ddgLock;
    if (!on) {
      if (L) { try { L.doc.removeEventListener("touchmove", L.fn, { capture: true }); } catch (_) {} clearTimeout(L.t); g.__ddgLock = null; }
      return;
    }
    if (L) return;
    var fn = function (ev) { if (ev.cancelable) ev.preventDefault(); };
    var doc = document;
    doc.addEventListener("touchmove", fn, { capture: true, passive: false });
    g.__ddgLock = { doc: doc, fn: fn, t: setTimeout(function () { lockPage(false); }, 9000) };   // never leave a page frozen
  }

  function nativeInfo(found, trigger, kind, label, p, noScroll) {
    if (!noScroll) {
      // only move the page when the target is off screen or under the HUD; never smooth-scroll (the rect is read at once)
      var r0 = found.getBoundingClientRect(), band = safeBand(), cy0 = r0.top + r0.height / 2;
      if (r0.height === 0 || cy0 < band.lo || cy0 > band.hi || r0.left < 0 || r0.right > (window.innerWidth || 9999)) {
        try { found.scrollIntoView({ block: "center", inline: "nearest", behavior: "instant" }); } catch (_) {}
      }
    }
    var rect = found.getBoundingClientRect();
    var vv = window.visualViewport;
    return {
      x: rect.left + rect.width / 2, y: rect.top + rect.height / 2,
      dpr: window.devicePixelRatio || 1,
      vx: vv ? vv.offsetLeft : 0, vy: vv ? vv.offsetTop : 0, vs: vv ? vv.scale : 1
    };
  }

  // The scrollable box that holds the option rows: the one containing the most option-like rows.
  // (The LAST element of the page-wide option scan is often a footer, which has no scroll box at all.)
  function listScroller(opts, trigger) {
    var counts = [], boxes = [];
    for (var i = 0; i < opts.length; i++) {
      var t = text(opts[i]);
      if (t.length > 60) continue;
      var sc = scrollParent(opts[i]);
      if (!sc) continue;
      var k = boxes.indexOf(sc);
      if (k < 0) { boxes.push(sc); counts.push(1); } else counts[k]++;
    }
    var best = null, bc = 0;
    for (var j = 0; j < boxes.length; j++) {
      var area = boxes[j].clientHeight * boxes[j].clientWidth;
      if (counts[j] > bc || (counts[j] === bc && best && area < best.clientHeight * best.clientWidth)) { best = boxes[j]; bc = counts[j]; }
    }
    return bc >= 3 ? best : null;
  }

  // A row that is really on top where it is drawn (not hidden behind an overlay: the page under a full-screen country list).
  function isTop(o) {
    try {
      var r = o.getBoundingClientRect(), w = o.ownerDocument.defaultView;
      if (r.width <= 0 || r.height <= 0) return false;
      var cx = r.left + r.width / 2, cy = r.top + r.height / 2;
      if (cx < 0 || cy < 0 || cx > w.innerWidth || cy > w.innerHeight) return false;
      var e = deepPoint(cx, cy);
      return !!e && (e === o || o.contains(e) || e.contains(o) || within(o, e) || within(e, o));
    } catch (_) { return false; }
  }

  // Look for the wanted option in the list that is open NOW (trigger may be null: list rendered elsewhere).
  // what the finger would hit on screen, whatever the page structure is: the element under a few points down the middle
  // element under a point, looking inside open shadow trees
  function deepPoint(x, y) {
    var e = document.elementFromPoint(x, y);
    for (var i = 0; e && e.shadowRoot && i < 5; i++) { var e2 = e.shadowRoot.elementFromPoint(x, y); if (!e2 || e2 === e) break; e = e2; }
    return e;
  }
  function describeNode(n) {
    try { return lower(n.tagName) + (n.id ? "#" + String(n.id).slice(0, 24) : "") + (n.getAttribute("class") ? "." + String(n.getAttribute("class")).split(/\s+/)[0].slice(0, 24) : ""); } catch (_) { return "element"; }
  }
  // The element that would receive a finger at the centre of `el` when it is NOT `el` (or part of it): an overlay, a backdrop,
  // a cookie banner or the closing animation of a list. null when `el` itself is on top or the point is off screen.
  function coveredBy(el) {
    try {
      var r = el.getBoundingClientRect();
      if (!(r.width > 0 && r.height > 0)) return null;
      var vw = window.innerWidth || 400, vh = window.innerHeight || 800;
      var x = Math.min(Math.max(r.left + r.width / 2, 1), vw - 1), y = Math.min(Math.max(r.top + r.height / 2, 1), vh - 1);
      var top = deepPoint(x, y);
      if (!top || top === el || el.contains(top) || top.contains(el)) return null;
      var lab = el.closest && el.closest("label");
      if (lab && (lab === top || lab.contains(top))) return null;
      return top;
    } catch (_) { return null; }
  }
  function pointSig() {
    var w = window, vw = w.innerWidth || 400, vh = w.innerHeight || 800, out = [];
    [0.18, 0.3, 0.42, 0.54, 0.66].forEach(function (fy) {
      try {
        var e = deepPoint(vw * 0.5, vh * fy), lbl = "";
        // an invisible radio / link laid over a row has no text: use the nearest ancestor that has some
        for (var n = e, d = 0; n && d < 4 && !lbl; d++, n = n.parentNode || n.host) { var tt = (n.tagName === "INPUT" || n.tagName === "TEXTAREA") ? "" : (n.textContent || "").replace(/\s+/g, " ").trim(); if (tt && tt.length <= 80) lbl = tt; }
        out.push(lbl ? lbl.slice(0, 24) : (e ? e.tagName : "-"));
      } catch (_) { out.push("!"); }
    });
    return out.join("|");
  }
  function within(a, b) { for (var n = b; n; n = n.parentNode || n.host) if (n === a) return true; return false; }

  // The open list is the TOPMOST overlay (dialog / modal / fixed panel) under the middle of the screen. Options are searched
  // inside it only: the page behind a full-screen list holds rows of its own ("Back", headings...) that must never be taken.
  function overlayRoot(trigger) {
    try {
      var vw = window.innerWidth || 400, vh = window.innerHeight || 800, cand = [];
      [[0.5, 0.3], [0.5, 0.5], [0.5, 0.7], [0.3, 0.5], [0.7, 0.5], [0.5, 0.2]].forEach(function (pt) {
        var e = deepPoint(vw * pt[0], vh * pt[1]);
        for (var n = e, d = 0; n && n.nodeType === 1 && d < 40; n = n.parentNode || n.host, d++) {
          if (n === document.body || n === document.documentElement) break;
          var cs = getComputedStyle(n), r = n.getBoundingClientRect(), role = lower(n.getAttribute && n.getAttribute("role"));
          var lay = cs.position === "fixed" || cs.position === "absolute" || cs.position === "sticky" || n.tagName === "DIALOG" ||
            /dialog|listbox|alertdialog|menu/.test(role) || n.getAttribute("aria-modal") === "true" || cs.zIndex !== "auto" && +cs.zIndex > 0;
          if (lay && r.width * r.height >= 0.3 * vw * vh && cand.indexOf(n) < 0) cand.push(n);
        }
      });
      // the innermost layer that holds at least 3 rows of text and is not the page the trigger sits in
      cand.sort(function (a, b) { return within(a, b) ? -1 : within(b, a) ? 1 : 0; });
      for (var i = 0; i < cand.length; i++) {
        var c = cand[i];
        if (trigger && within(c, trigger) && !(c.tagName === "DIALOG" || /dialog|listbox/.test(lower(c.getAttribute("role"))))) continue;
        if (rowsIn(c).length >= 3) return c;
      }
    } catch (_) {}
    return null;
  }
  // the row elements of a layer: the biggest element that holds exactly one short line of text (looking inside shadow trees)
  function rowsIn(root) {
    var out = [];
    (function walk(n, depth) {
      if (depth > 40 || !n) return;
      var kids = n.children ? Array.prototype.slice.call(n.children) : [];
      if (n.shadowRoot) kids = kids.concat(Array.prototype.slice.call(n.shadowRoot.children));
      kids.forEach(function (k) {
        var t = (k.textContent || "").replace(/\s+/g, " ").trim();
        if (t && t.length <= 60 && visible(k)) {
          var pt = ((k.parentNode && k.parentNode.textContent) || "").replace(/\s+/g, " ").trim();
          if (pt !== t) { out.push(k); return; }   // a row: its parent holds more than this
        }
        walk(k, depth + 1);
      });
    })(root, 0);
    return out;
  }

  // What the finger can hit, whatever the page structure: rows of text found by looking at the screen itself. Used when the
  // open list is not a recognisable dialog (Badoo's full-screen country list): the page behind must never be read instead.
  function hitRows() {
    var vw = window.innerWidth || 400, vh = window.innerHeight || 800, rows = [];
    [0.3, 0.5, 0.7].forEach(function (fx) {
      for (var fy = 0.1; fy <= 0.92; fy += 0.04) {
        var e = deepPoint(vw * fx, vh * fy), row = null;
        for (var n = e, d = 0; n && n.nodeType === 1 && d < 7; n = n.parentNode || n.host, d++) {
          if (n === document.body || n === document.documentElement) break;
          var t = (n.tagName === "INPUT" || n.tagName === "TEXTAREA") ? "" : (n.textContent || "").replace(/\s+/g, " ").trim();
          if (!t) continue;
          if (t.length > 60) break;
          var pt = ((n.parentNode && n.parentNode.textContent) || "").replace(/\s+/g, " ").trim();
          if (pt !== t) { row = n; break; }
        }
        if (row && rows.indexOf(row) < 0) rows.push(row);
      }
    });
    return rows;
  }
  function lcaOf(a, b) { for (var n = a; n; n = n.parentNode || n.host) if (within(n, b)) return n; return null; }
  // the list the hit rows belong to: their common container, widened to its scroll box when it has one
  function hitRoot(rows) {
    var c = rows[0];
    for (var i = 1; i < rows.length && c; i++) c = lcaOf(c, rows[i]);
    if (!c || c === document.body || c === document.documentElement) return null;
    var sp = null; try { sp = scrollParent(rows[0]); } catch (_) {}
    if (sp && sp !== document.body && sp !== document.documentElement && within(sp, c)) return sp;
    return c;
  }

  async function findInOpenList(p, trigger, scanOnly) {
    // a trigger that is only a small button hides its own children; one that wraps the whole widget (input + dropdown) must not hide the rows
    var trigSmall = !!trigger && text(trigger).length <= 24;
    function notTrigger(o) { return !trigger || (o !== trigger && !(trigSmall && trigger.contains(o))); }
    var isYear = p.fieldType === "dobyear";
    function scan() {
      var opts = findOptions().filter(notTrigger);
      if (isYear || (trigger && trigger.matches && trigger.matches(".choose_value,[data-type=fydeos_select]"))) {
        opts = opts.concat(deepAll("li,button,[role=option],div,span").filter(function (n) { return visible(n) && /^\d{4}$/.test(text(n)) && notTrigger(n); }));
      }
      var root = overlayRoot(trigger);
      if (root) {
        var inside = opts.filter(function (o) { return within(root, o); });
        rowsIn(root).forEach(function (r) { if (inside.indexOf(r) < 0 && notTrigger(r)) inside.push(r); });
        g.__ddgRoot = root;
        return inside;
      }
      var hr = hitRows();
      if (hr.length >= 3) {
        var hroot = hitRoot(hr);
        if (hroot && !(trigger && within(hroot, trigger) && hroot.contains(trigger) && text(hroot).length > 400)) {
          g.__ddgRoot = hroot;
          var inH = opts.filter(function (o) { return within(hroot, o); });
          hr.forEach(function (r) { if (inH.indexOf(r) < 0 && notTrigger(r)) inH.push(r); });
          return inH;
        }
      }
      g.__ddgRoot = null;
      return opts;
    }
    var found = null, opts = [];
    var stuck = 0, lastCount = -1, ghosts = [];
    // a list that is still being fetched / rendered: give it a few seconds to show rows before judging it
    if (!scanOnly) {
      var tw = Date.now();
      while (Date.now() - tw < 4000) { var o0 = scan(); if (o0.length >= 2) break; await sleep(150); }
    }
    g.__ddgNeedSwipe = null;
    for (var i = 0; i < 160 && !found; i++) {
      opts = scan();
      found = pickOption(opts, p);
      // a scroll box that moved without changing what is on screen is a page behind the list: ignore it and its rows
      if (ghosts.length) opts = opts.filter(function (o) { return !ghosts.some(function (gs) { return within(gs, o); }); });
      var tops = opts.filter(isTop);   // rows the finger could reach: the open list, not the page behind it
      g.__ddgSeen = (tops.length ? tops : opts).slice(0, 6).map(function (o) { return text(o).slice(0, 18); }).join(" | ");
      if (found || scanOnly) break;   // scanOnly: the list is not open yet, so there is nothing to scroll (never scroll the page)
      var sc = listScroller(tops.length >= 3 ? tops : opts, trigger);
      if (sc && g.__ddgRoot && !within(g.__ddgRoot, sc)) sc = null;   // never the page behind the list
      if (!sc) {
        // no scroll box found: ask the browser to bring the last row into view, then give up to a real drag
        // (never scrollIntoView here: it scrolls the whole page instead of the list)
        g.__ddgNeedSwipe = tops.length >= 3 ? tops : opts;
        break;
      }
      var prevTop = sc.scrollTop, prevCount = opts.length, sig0 = pointSig();
      // one full window per step: long lists (240 countries) render more rows only while they are scrolled
      sc.scrollTop += Math.max(240, sc.clientHeight * 0.95);
      try { sc.dispatchEvent(new (sc.ownerDocument.defaultView.Event)("scroll", { bubbles: true })); } catch (_) {}
      await sleep(i < 4 ? 160 : 110);
      if (sc.scrollTop !== prevTop && pointSig() === sig0) {
        await sleep(160);
        if (pointSig() === sig0) { ghosts.push(sc); sc.scrollTop = prevTop; stuck = 0; if (ghosts.length >= 3) { g.__ddgNeedSwipe = []; break; } continue; }
      }
      if (sc.scrollTop === prevTop) { if (++stuck >= 3) { g.__ddgNeedSwipe = tops.length >= 3 ? tops : opts; break; } await sleep(250); } else stuck = 0;
      lastCount = prevCount;
    }
    try {
      var ce = deepPoint((window.innerWidth || 400) * 0.5, (window.innerHeight || 800) * 0.5), cd = [];
      for (var cn = ce, ci = 0; cn && cn.nodeType === 1 && ci < 4; cn = cn.parentNode || cn.host, ci++) cd.push(lower(cn.tagName) + (cn.id ? "#" + String(cn.id).slice(0, 16) : "") + (cn.getAttribute("class") ? "." + String(cn.getAttribute("class")).split(/\s+/)[0].slice(0, 16) : ""));
      var ifr = ce && lower(ce.tagName) === "iframe" ? " IFRAME" : "";
      g.__ddgCenter = cd.join(" < ") + ifr + " rows=" + hitRows().length + (g.__ddgRoot ? " root=yes" : " root=no");
    } catch (_) {}
    if (found) return found;
    // a search box inside the list: type the wanted value to filter it
    var boxes = deepAll("input").filter(function (x) {
      var t = lower(x.type || "text");
      return visible(x) && (t === "search" || t === "text" || t === "") && notTrigger(x) && x !== trigger &&
        /search|country|find|filter|code/.test(lower((x.placeholder || "") + " " + (x.getAttribute("aria-label") || "") + " " + (x.name || "")));
    });
    if (boxes.length) {
      var box = boxes[0], q = p.fieldType === "countrycode" ? String(p.wanted).replace(/\D/g, "") : String(p.wanted);
      try {
        var w = box.ownerDocument.defaultView;
        var d = Object.getOwnPropertyDescriptor(w.HTMLInputElement.prototype, "value");
        d.set.call(box, q); dispatch(box, "input"); dispatch(box, "change");
      } catch (_) {}
      for (var k = 0; k < 6 && !found; k++) { await sleep(300); found = pickOption(scan(), p); }
    }
    return found;
  }

  // a long list that will not scroll from script: describe a real upward drag over its rows for the engine
  function listSwipe(opts, p) {
    var band = safeBand();
    var rows = (opts || []).filter(function (o) {
      var t = text(o); if (!t || t.length > 60) return false;
      var r = visibleRect(o); if (!(r.height > 8 && r.height < 120 && r.width > 0)) return false;
      var cy = r.top + r.height / 2; return cy >= band.lo && cy <= band.hi;
    });
    if (rows.length < 3) {
      // rows we cannot trust (behind an overlay, or inside a shadow tree): drag down the middle of the screen
      var Wg = g.__ddgScrollSwipe = g.__ddgScrollSwipe && g.__ddgScrollSwipe.want === p.wanted ? g.__ddgScrollSwipe : { want: p.wanted, n: 0, sig: "", same: 0 };
      var sg = pointSig(); Wg.n++; if (Wg.sig === sg) Wg.same++; else Wg.same = 0; Wg.sig = sg;
      if (Wg.n > 60 || Wg.same >= 4) { g.__ddgScrollSwipe = null; return null; }
      var vvg = window.visualViewport, vwg = window.innerWidth || 400;
      var gy = band.hi - 10, gy2 = band.hi - (band.hi - band.lo) * 0.7;
      return { x: vwg * [0.5, 0.3, 0.7, 0.4][Wg.same % 4], y: gy, y2: gy2, dpr: window.devicePixelRatio || 1, vx: vvg ? vvg.offsetLeft : 0, vy: vvg ? vvg.offsetTop : 0, vs: vvg ? vvg.scale : 1 };
    }
    // the column of rows that has the most members
    var cols = {};
    rows.forEach(function (o) { var r = o.getBoundingClientRect(), k = Math.round((r.left + r.width / 2) / 60); (cols[k] = cols[k] || []).push(o); });
    var best = null; Object.keys(cols).forEach(function (k) { if (!best || cols[k].length > best.length) best = cols[k]; });
    var ys = best.map(function (o) { var r = o.getBoundingClientRect(); return r.top + r.height / 2; }).sort(function (a, b) { return a - b; });
    var rowH = best.reduce(function (a, o) { return a + o.getBoundingClientRect().height; }, 0) / best.length;
    var first = best[0], fr = first.getBoundingClientRect();
    var sig = text(best[0]) + "|" + text(best[best.length - 1]) + "|" + best.length;
    var W = g.__ddgScrollSwipe = g.__ddgScrollSwipe && g.__ddgScrollSwipe.want === p.wanted ? g.__ddgScrollSwipe : { want: p.wanted, n: 0, sig: "", same: 0 };
    W.n++; if (W.sig === sig) W.same++; else W.same = 0; W.sig = sig;
    if (W.n > 60 || W.same >= 4) { g.__ddgScrollSwipe = null; return null; }
    // Move by about 70% of the rows that are on screen so no row is skipped (a lazily rendered list only holds the rows
    // near the window). Start on the lowest visible row and stay inside the band the HUD leaves free.
    var span = ys[ys.length - 1] - ys[0] + rowH;
    var dist = Math.max(rowH * 2, span * 0.7);
    var yStart = Math.min(ys[ys.length - 1], band.hi), yEnd = yStart - dist;
    if (yEnd < band.lo) { yEnd = band.lo; }
    // a list that did not move last time: grab it somewhere else
    var fx = [0.5, 0.25, 0.75, 0.4][W.same % 4];
    var vv = window.visualViewport;
    return { x: fr.left + fr.width * fx, y: yStart, y2: yEnd, dpr: window.devicePixelRatio || 1, vx: vv ? vv.offsetLeft : 0, vy: vv ? vv.offsetTop : 0, vs: vv ? vv.scale : 1 };
  }

  async function clickOption(found, trigger, p) {
    var tries = [], cand = [rowOf(found), found], box = listBoxOf(found), sig0 = pointSig();
    cand.forEach(function (x) { if (x && tries.indexOf(x) < 0) tries.push(x); });
    for (var t = 0; t < tries.length; t++) {
      synthClick(tries[t]);
      await sleep(500);
      if (settled(p, found, box, sig0)) return { ok: true, via: "click" };
    }
    // The page ignored synthetic events. Hand the exact screen position to the engine so it can send a real touch.
    // bring the row to the free part of the screen first, and wait: a long list redraws its rows after it moves
    for (var k = 0; k < 3; k++) {
      if (!found.isConnected) { var f2 = pickOption(findOptions(), p); if (f2) found = f2; }
      var rr = found.getBoundingClientRect(), bd = safeBand(), cyr = rr.top + rr.height / 2;
      if (rr.height === 0 || cyr < bd.lo || cyr > bd.hi) {
        try { found.scrollIntoView({ block: "center", inline: "nearest", behavior: "instant" }); } catch (_) {}
        await sleep(300); continue;
      }
      break;
    }
    if (!found.isConnected) { var f3 = pickOption(findOptions(), p); if (f3) found = f3; }
    var n = nativeInfo(found, null, null, null, null, true);
    g.__ddgPick = { p: p, found: found, box: box, sig0: sig0, label: text(found).slice(0, 40) };
    return {
      ok: false,
      err: 'clicked option <' + lower(found.tagName) + '> "' + text(found).slice(0, 40) + '" but the page ignored it' + (trigger ? ' (trigger still "' + text(trigger).slice(0, 20) + '")' : ""),
      native: n, stage: "option"
    };
  }

  // "pick": choose from a list that is already open in THIS document (the list can live outside the frame of its trigger)
  async function pick(p) {
    var wanted = String(p.wanted || "");
    if (!wanted) return J({ ok: false, err: noData(p) });
    var found = await findInOpenList(p, null);
    if (!found) {
      var sw0 = g.__ddgNeedSwipe && listSwipe(g.__ddgNeedSwipe, p);
      if (sw0) return J({ ok: false, stage: "scroll", swipe: sw0, err: "the list needs a drag" });
      return J({ ok: false, err: "no matching option found: " + wanted });
    }
    return J(await clickOption(found, null, p));
  }

  // ------------------------------------------------------------------ date picker opened by a button ("Pick a date")
  function calRoot() {
    var c = document.querySelectorAll('[role=dialog],[role=grid],[class*="calendar" i],[class*="datepicker" i],[class*="date-picker" i],[class*="flatpickr"],[class*="datepick" i],[class*="picker" i],table');
    var best = null, bl = 1e9;
    for (var i = 0; i < c.length; i++) {
      var n = c[i]; if (!visibleLoose(n)) continue;
      var t = n.innerText || ""; var nums = (t.match(/(^|\D)([1-9]|[12]\d|3[01])(?=\D|$)/g) || []).length;
      if (nums >= 25 && t.length < bl) { best = n; bl = t.length; }
    }
    // the day grid alone has no month title: climb until the title ("December 2026") and the arrows are inside
    for (var up = 0; best && up < 5 && !/\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?,?\s+\d{4}\b/i.test((best.innerText || "").replace(/\s+/g, " ")); up++) {
      if (!best.parentElement || best.parentElement === document.body) break;
      best = best.parentElement;
    }
    return best;
  }
  function calCurrent(root) {
    var t = (root.innerText || "").replace(/\s+/g, " ");
    var m = t.match(/\b(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?,?\s+(\d{4})\b/i);
    if (m) return { m: MONTHS.indexOf(lower(m[1])) + 1, y: +m[2] };
    return null;
  }
  function calDay(root, n) {
    var cs = root.querySelectorAll("button,td,div,span,a,[role=gridcell]");
    var cand = [];
    for (var i = 0; i < cs.length; i++) {
      var c = cs[i]; if (c.children.length > 1) continue;
      // not visibleLoose: the last rows of the grid may sit below the screen edge; they are scrolled into view before the tap
      if ((c.textContent || "").trim() !== String(n) || !c.getClientRects().length) continue;
      if (c.getAttribute("aria-disabled") === "true" || c.disabled === true) continue;
      cand.push(c);
    }
    // a <td> and the <button> in it both say "10": keep the innermost
    cand = cand.filter(function (a) { return !cand.some(function (b) { return b !== a && a.contains(b); }); });
    if (cand.length > 1) {
      // days of the neighbouring months: first try the page's own "outside" marks (tokens, so tailwind "disabled:opacity-50" does not count) ...
      var real = cand.filter(function (c) {
        var toks = ((c.getAttribute("class") || "") + " " + ((c.parentElement && c.parentElement.getAttribute("class")) || "")).split(/\s+/);
        return !toks.some(function (t) { return t.indexOf(":") < 0 && /(^|[-_])(outside|other-?month|adjacent|prev-?month|next-?month)($|[-_])/i.test(t); }) && c.getAttribute("data-outside") === null && c.getAttribute("data-outside-month") === null;
      });
      if (real.length) cand = real;
      // ... then by place in the grid: 1-7 also appear at the end (next month), 22-31 also at the start (previous month)
      if (cand.length > 1) cand = [n <= 7 ? cand[0] : cand[cand.length - 1]];
    }
    var d = cand[0];
    return d ? (d.querySelector("button") || d) : null;
  }
  async function calClickText(root, txt) {
    var cs = root.querySelectorAll("button,td,div,span,a,li,[role=gridcell],[role=option]");
    for (var i = 0; i < cs.length; i++) {
      var c = cs[i]; if (c.children.length > 1 || !visibleLoose(c)) continue;
      var t = lower((c.textContent || "").trim());
      if (t === lower(txt) || (txt.length === 3 && t.slice(0, 3) === lower(txt) && t.length <= 9)) { synthClick(c); await sleep(250); return true; }
    }
    return false;
  }
  // previous / next arrows found by position: small clickable things left / right of the month title (no aria-label needed)
  function calArrow(root, dir) {
    var title = null, tn = root.querySelectorAll("button,div,span,a,h1,h2,h3,[role=heading]");
    for (var i = 0; i < tn.length; i++) {
      var tx = (tn[i].textContent || "").trim();
      if (tn[i].children.length <= 1 && /^(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?,?\s+\d{4}$/i.test(tx) && visibleLoose(tn[i])) { title = tn[i]; break; }
    }
    if (!title) return null;
    var tr = title.getBoundingClientRect(), tcy = tr.top + tr.height / 2, best = null, bd = 1e9;
    var cs = root.querySelectorAll("button,[role=button],a,svg,span,div");
    for (var j = 0; j < cs.length; j++) {
      var c = cs[j]; if (c === title || c.contains(title) || title.contains(c)) continue;
      var r = c.getBoundingClientRect();
      if (r.width < 8 || r.height < 8 || r.width > 70 || r.height > 70) continue;
      var cy = r.top + r.height / 2; if (Math.abs(cy - tcy) > 26) continue;
      var cx = r.left + r.width / 2;
      var d = dir < 0 ? (tr.left - cx) : (cx - tr.right);
      if (d < 0) continue;
      var clickable = c.tagName === "BUTTON" || c.getAttribute("role") === "button" || c.tagName === "A" || getComputedStyle(c).cursor === "pointer" || c.querySelector("svg");
      if (!clickable) continue;
      if (d < bd) { bd = d; best = c; }
    }
    if (best && best.tagName === "svg" && best.parentElement) best = best.parentElement;
    return best;
  }
  function dateText(d, ph) {
    function z(n) { return (n < 10 ? "0" : "") + n; }
    ph = String(ph || "").toLowerCase();
    if (/^y{2,4}[-\/.]m+[-\/.]d+/.test(ph)) return d.y + "-" + z(d.m) + "-" + z(d.d);
    if (/^m+[-\/.]d+[-\/.]y/.test(ph)) return z(d.m) + "/" + z(d.d) + "/" + d.y;
    var sep = (ph.match(/[-.]/) || ["/"])[0];
    return z(d.d) + sep + z(d.m) + sep + d.y;
  }
  async function fillDateViaPopup(el, p) {
    try { await bringIntoView(el); } catch (_) {}
    var d = parseDate(String(p.wanted || ""));
    if (!d) return { ok: false, err: 'cannot read "' + p.wanted + '" as a date (use DD/MM/YYYY, YYYY-MM-DD or 15 Aug 1999)' };
    var root = calRoot();
    if (!root) { synthClick(el); await sleep(700); root = calRoot(); }
    if (!root) { await sleep(900); root = calRoot(); }
    if (!root) return { ok: false, err: "opened the date picker but no calendar appeared" };
    // a date box in the pop-up ("DD/MM/YYYY"): type the date, the calendar follows it
    try {
      var dbox = null, ins = (root.parentElement || root).querySelectorAll("input:not([type=hidden]):not([type=checkbox]):not([type=radio])");
      for (var ii = 0; ii < ins.length; ii++) if (visibleLoose(ins[ii]) && /d{1,2}.?m{1,2}|y{2,4}|mm|dd|date/i.test((ins[ii].placeholder || "") + " " + (ins[ii].getAttribute("aria-label") || ""))) { dbox = ins[ii]; break; }
      if (dbox) {
        var txt = dateText(d, dbox.placeholder);
        try { dbox.focus(); } catch (_) {}
        var setter = { call: function (t, v) { nativeValueSet(t, v); } };   // realm-safe (no "Illegal invocation" for a box in another frame)
        // type it character by character (masked / validating boxes only react to real typing)
        setter.call(dbox, "");
        for (var ci = 0; ci < txt.length; ci++) {
          setter.call(dbox, txt.slice(0, ci + 1));
          try { dbox.dispatchEvent(new InputEvent("input", { data: txt.charAt(ci), inputType: "insertText", bubbles: true })); } catch (_) { dispatch(dbox, "input"); }
          await sleep(25);
        }
        dispatch(dbox, "change");
        await sleep(350);
        var c0 = calCurrent(calRoot() || root);
        if (!c0 || c0.y !== d.y || c0.m !== d.m) {
          try { dbox.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true })); } catch (_) {}
          await sleep(400);
        }
        root = calRoot() || root;
        c0 = calCurrent(root);
        if (c0 && c0.y === d.y && c0.m === d.m) {
          var dd0 = calDay(root, d.d);
          if (dd0) {
            var wasSel = /selected|active/.test(lower(dd0.getAttribute("class") || "")) || dd0.getAttribute("aria-selected") === "true";
            if (!wasSel) { synthClick(dd0); await sleep(350); }
            return { ok: true, via: "calendar (typed)" };
          }
        }
      }
    } catch (_) {}
    // year / month drop-downs inside the calendar
    var sels = root.querySelectorAll("select");
    for (var si = 0; si < sels.length; si++) {
      var sl = sels[si], want = null;
      for (var oi = 0; oi < sl.options.length; oi++) {
        var ot = lower((sl.options[oi].text || "") + "|" + (sl.options[oi].value || ""));
        if (ot.indexOf(String(d.y)) >= 0 && /^\d{4}/.test(sl.options[oi].text.trim())) want = sl.options[oi];
        else if (!/\d{4}/.test(ot) && (lower(sl.options[oi].text).slice(0, 3) === MONTHS[d.m - 1] || String(sl.options[oi].value) === String(d.m - 1))) want = want || sl.options[oi];
      }
      if (want) { sl.value = want.value; dispatch(sl, "input"); dispatch(sl, "change"); await sleep(250); root = calRoot() || root; }
    }
    var cur = calCurrent(root);
    if (cur && (cur.y !== d.y || cur.m !== d.m)) {
      // 1) click the title: most pickers then show years, then months (a 20-year jump in two taps)
      var title = null, tn = root.querySelectorAll("button,div,span,a,h1,h2,h3,[role=heading]");
      for (var ti = 0; ti < tn.length; ti++) {
        var tx = (tn[ti].textContent || "").trim();
        if (tn[ti].children.length <= 1 && /^(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?,?\s+\d{4}$/i.test(tx) && visibleLoose(tn[ti])) { title = tn[ti]; break; }
      }
      var drilled = false;
      if (title) {
        synthClick(title); await sleep(300);
        for (var pg = 0; pg < 40 && !drilled; pg++) {
          root = calRoot() || root;
          if (await calClickText(root, String(d.y))) { drilled = true; break; }
          var prevB = root.querySelector('[aria-label*="prev" i],[class*="prev" i],[title*="prev" i]') || calArrow(root, -1);
          if (!prevB) break;
          synthClick(prevB); await sleep(120);
        }
        if (drilled) { root = calRoot() || root; await calClickText(root, MONTHS[d.m - 1]); await sleep(200); root = calRoot() || root; }
      }
      // 2) fall back to the previous / next arrows
      cur = calCurrent(root);
      var guard = 0, slow = false;
      while (cur && (cur.y !== d.y || cur.m !== d.m) && guard++ < 700) {
        var diff = (d.y * 12 + d.m) - (cur.y * 12 + cur.m);
        // far away: click many times in a row, then look where we are (one look per 10-12 months instead of one per month)
        var burst = slow ? 1 : Math.min(Math.abs(diff) > 2 ? Math.abs(diff) - 1 : 1, 12);
        var btn = (diff < 0
          ? root.querySelector('[aria-label*="prev" i],[class*="prev" i],[title*="prev" i]')
          : root.querySelector('[aria-label*="next" i],[class*="next" i],[title*="next" i]')) || calArrow(root, diff < 0 ? -1 : 1);
        if (!btn) break;
        for (var bi = 0; bi < burst; bi++) { synthClick(btn); await new Promise(function (r) { setTimeout(r, 0); }); }
        await sleep(burst > 1 ? 120 : 60);
        if (!root.isConnected) root = calRoot() || root;
        var nc = calCurrent(root); if (!nc) { root = calRoot() || root; nc = calCurrent(root); if (!nc) break; }
        // the page ignored the fast clicks: fall back to one click at a time
        if (burst > 1 && nc.y === cur.y && nc.m === cur.m) slow = true;
        // overshot (the page took every click): the next round goes the other way, one at a time
        if (burst > 1 && ((diff < 0 && (nc.y * 12 + nc.m) < (d.y * 12 + d.m)) || (diff > 0 && (nc.y * 12 + nc.m) > (d.y * 12 + d.m)))) slow = true;
        cur = nc;
      }
    }
    root = calRoot() || root;
    var day = calDay(root, d.d);
    if (!day) return { ok: false, err: "calendar: could not find day " + d.d + " of " + String(d.m) + "/" + d.y };
    try { day.scrollIntoView({ block: "center", inline: "nearest" }); } catch (_) {}
    await sleep(150);
    synthClick(day); await sleep(350);
    return { ok: true, via: "calendar" };
  }

  // Says what was detected, what was tried and why it failed, instead of "no matching option".
  var KIND_NAME = { country: "country", countrycode: "country-code", currency: "currency", state: "state / region", choice: "drop-down",
                    dobyear: "birth-year", dobmonth: "birth-month", dobday: "birth-day", dob: "date-of-birth" };
  function listMiss(p, trigger, opened) {
    var kind = KIND_NAME[p.fieldType] || "custom";
    var shown = ""; try { shown = text(trigger).slice(0, 24); } catch (_) {}
    var msg = "A " + kind + " selector was detected (<" + lower(trigger && trigger.tagName) + ">" + (shown ? ' currently showing "' + shown + '"' : "") + "). ";
    if (!opened) {
      msg += "It did not visibly open after a click, so no option list could be read; the control may ignore scripted clicks or be covered. ";
    } else {
      msg += 'The list opened, but no option matched "' + p.wanted + '" among the options currently loaded' +
        (g.__ddgNeedSwipe ? " (the list did not scroll from script and needs a real drag)" : "") +
        ". The list may need scrolling or more loading, or label the value differently" +
        (p.fieldType === "countrycode" ? " (try the country name instead of the dial code, or the reverse)" : "") +
        (p.fieldType === "currency" ? " (try the currency code, e.g. USD, instead of the name, or the reverse)" : "") + ". ";
    }
    return msg + "[seen: " + (g.__ddgSeen || "nothing") + "] [screen: " + (g.__ddgCenter || "?") + "]";
  }

  // v39: a value typed into a box that opens a list of matching rows (FydeOS "Birth year" -> a "2004" row) is only committed when that row
  // is clicked. Finds the row whose whole text is the value, just under the box, and clicks it. Returns true when it did.
  async function commitTypedPick(el, value) {
    try {
      var vv = String(value || "").trim().toLowerCase();
      if (!vv) return false;
      await sleep(300);
      var r0 = el.getBoundingClientRect();
      var cands = deepAll("li,[role=option],[role=listitem],div,span,a,button,p").filter(function (x) {
        if (x === el || x.contains(el) || el.contains(x) || !visible(x)) return false;
        if (String(text(x) || "").trim().toLowerCase() !== vv) return false;
        var r = x.getBoundingClientRect();
        return r.top >= r0.top - 4 && r.top <= r0.bottom + 420 && Math.abs((r.left + r.width / 2) - (r0.left + r0.width / 2)) <= Math.max(r0.width, 320);
      });
      if (!cands.length) return false;
      cands.sort(function (a, b) { var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect(); return ra.width * ra.height - rb.width * rb.height; });
      synthClick(cands[0], true);
      await sleep(250);
      return true;
    } catch (_) { return false; }
  }

  async function chooseCustom(el, p) {
    try { await bringIntoView(el); } catch (_) {}
    await bringIntoView(el);
    var wanted = String(p.wanted || "");
    if (!wanted) return { ok: false, err: noData(p) };
    var trigger = el;
    if (el.id === "selectedCountry" || el.matches(".hwid-selectedCountryName,[id*=selectedCountry]")) {
      trigger = el.closest("[role=button],button,[onclick],.hwid-countryWidthFix,.hwid-selectedCountryName") || el;
    }
    var before = text(trigger);
    if (valueMatches(before, p, false)) return { ok: true, via: "already set" };
    var opened = !!p.skipOpen;
    if (!p.skipOpen) {
      var sigBefore = pointSig();
      if (!synthClick(trigger)) return { ok: false, err: "custom select trigger could not be clicked" };
      await sleep(450);
      opened = pointSig() !== sigBefore;   // the screen changed: the list is open, so no real tap on the trigger is needed
      if (!opened) { await sleep(800); opened = pointSig() !== sigBefore; }   // a slow list: do not tap the trigger again and close it
    }
    var found = await findInOpenList(p, trigger, !opened);
    if (!found) {
      var sw1 = g.__ddgNeedSwipe && opened && listSwipe(g.__ddgNeedSwipe, p);
      if (sw1) return { ok: false, stage: "scroll", swipe: sw1, err: "the list needs a drag" };
      if (!opened) {
        // The page may ignore synthetic clicks on the trigger (list never opened): ask the engine for a real tap on it.
        try { trigger.scrollIntoView({ block: "center", inline: "nearest" }); await sleep(150); } catch (_) {}
        return { ok: false, stage: "open", native: nativeInfo(trigger), err: listMiss(p, trigger, false) };
      }
      return { ok: false, err: listMiss(p, trigger, true) };
    }
    return await clickOption(found, trigger, p);
  }

  async function verify() {
    var pk = g.__ddgPick;
    if (!pk) return J({ ok: false, err: "nothing to verify" });
    await sleep(300);
    if (pk.check) {
      var ce = pk.check;
      // the page may redraw a moment later: read the state up to 3 times
      for (var r = 0; r < 3; r++) {
        if (checkDone(ce, pk.want, pk.s0)) return J({ ok: true, via: "real tap" });
        await sleep(400);
      }
      // last resorts: click the input / label, then set it directly and fire the events
      var inp2 = boxInput(ce), lab2 = (ce.labels && ce.labels[0]) || (ce.closest && ce.closest("label"));
      try { if (inp2) inp2.click(); } catch (_) {}
      await sleep(250);
      if (checkDone(ce, pk.want, pk.s0)) return J({ ok: true, via: "input click" });
      try { if (lab2) synthClick(lab2); } catch (_) {}
      await sleep(250);
      if (checkDone(ce, pk.want, pk.s0)) return J({ ok: true, via: "label click" });
      try {
        if (inp2) {
          inp2.checked = pk.want;
          ["input", "click", "change"].forEach(function (t) { try { inp2.dispatchEvent(new Event(t, { bubbles: true, cancelable: true })); } catch (_) {} });
        }
      } catch (_) {}
      await sleep(250);
      if (checkDone(ce, pk.want, pk.s0) || (inp2 && inp2.checked === pk.want)) return J({ ok: true, via: "set checked" });
      return J({ ok: false, err: "a real tap did not change the checkbox" });
    }
    // v41: one look 300 ms after the tap was too early for a list that is a whole page (NerdWallet): the form is only back a moment later, and until then
    // the finder returned some other control ("back-action") and the run failed although the field then showed the right country. Look for up to ~3.5 s.
    for (var sv = 0; sv < 12; sv++) {
      if (settled(pk.p, pk.found, pk.box, pk.sig0)) return J({ ok: true, via: "real tap" });
      await sleep(300);
    }
    var live = findElement(pk.p);
    return J({ ok: false, err: 'a real tap on "' + pk.label + '" did not change the field (it shows "' + (live ? text(live).slice(0, 20) : "?") + '")' });
  }

  // ------------------------------------------------------------------ wheel pickers (day / month / year columns)
  // A column of stacked numbers (23 24 [25] 26 27) in which the centred one is selected. The recorded target is the
  // COLUMN, because its items change every time it moves.
  function wheelNum(t, kind) {
    t = lower(t).trim();
    if (!t) return null;
    if (kind === "m") { var mi = MONTHS.indexOf(t.slice(0, 3)); if (mi >= 0 && /^[a-z]/.test(t)) return mi + 1; }
    if (!/^\d{1,4}(st|nd|rd|th)?$/.test(t)) return null;
    var n = parseInt(t, 10);
    if (kind === "y" && n < 100) n += n > 30 ? 1900 : 2000;
    return n;
  }
  // true when the point lies outside an ancestor that clips its content (overflow hidden / scroll / auto)
  function clippedAway(n, cx, cy) {
    var win = n.ownerDocument.defaultView, e = n.parentElement;
    for (var k = 0; e && k < 8 && e !== n.ownerDocument.body; k++, e = e.parentElement) {
      var cs = win.getComputedStyle(e);
      if (/(hidden|scroll|auto|clip)/.test(cs.overflow + cs.overflowY)) {
        var r = e.getBoundingClientRect();
        if (r.height > 0 && (cy < r.top - 1 || cy > r.bottom + 1 || cx < r.left - 1 || cx > r.right + 1)) return true;
      }
    }
    return false;
  }
  function wheelItems(col, kind) {
    var out = [], all;
    try { all = Array.prototype.slice.call(col.querySelectorAll("*")); } catch (_) { return out; }
    var doc = col.ownerDocument;
    for (var i = 0; i < all.length; i++) {
      var n = all[i];
      var hasKidText = Array.prototype.some.call(n.children || [], function (c) { return text(c); });
      if (hasKidText) continue;
      var t = text(n);
      if (!t || t.length > 12) continue;
      var v = wheelNum(t, kind);
      if (v === null) continue;
      var r = n.getBoundingClientRect();
      if (r.width <= 0 || r.height <= 0) continue;
      var cx = r.left + r.width / 2, cy = r.top + r.height / 2;
      var vw = doc.defaultView.innerWidth, vh = doc.defaultView.innerHeight;
      if (cx < 0 || cy < 0 || cx > vw || cy > vh) continue;
      if (clippedAway(n, cx, cy)) continue;   // outside the wheel window (a mask on top of it does not matter)
      out.push({ el: n, n: v, cy: cy, cx: cx, h: r.height });
    }
    out.sort(function (a, b) { return a.cy - b.cy; });
    return out;
  }
  function isWheelColumn(el, p) {
    var tag = lower(el.tagName);
    if (tag === "input" || tag === "select" || tag === "textarea" || tag === "button") return false;
    var dp = datePart(p);
    if (!dp) return false;
    var it = wheelItems(el, dp.kind);
    if (it.length < 3) return false;
    var xs = it.map(function (i) { return i.cx; });
    return Math.max.apply(null, xs) - Math.min.apply(null, xs) < 60;   // stacked vertically
  }
  // the item the page itself marks as chosen: aria-selected / a "selected" class, or the one row styled unlike all others
  function wheelSelected(items, col) {
    var marked = items.filter(function (i) {
      var e = i.el;
      for (var k = 0; k < 3 && e && e !== col.parentElement; k++, e = e.parentElement) {
        var cn = e.className && e.className.baseVal !== undefined ? e.className.baseVal : String(e.className || "");
        if ((e.getAttribute && e.getAttribute("aria-selected") === "true") || /(^|[\s_-])(sel|selected|active|current|checked|picked|chosen)([\s_-]|$)/i.test(cn)) return true;
      }
      return false;
    });
    if (marked.length === 1) return marked[0];
    if (items.length < 4) return null;
    var sig = items.map(function (i) { var cs = i.el.ownerDocument.defaultView.getComputedStyle(i.el); return cs.color + "|" + cs.fontSize + "|" + cs.fontWeight; });
    var cnt = {}; sig.forEach(function (x) { cnt[x] = (cnt[x] || 0) + 1; });
    var odd = items.filter(function (i, k) { return cnt[sig[k]] === 1; });
    return odd.length === 1 ? odd[0] : null;
  }
  function wheelState(col, kind) {
    var items = wheelItems(col, kind);
    if (!items.length) return { items: items };
    var center = wheelSelected(items, col), marked = !!center;
    if (!center) {
      // nearest to the middle of the visible window (edge rows can be empty, so the items' own middle is not reliable)
      var cr = col.getBoundingClientRect(), vh = col.ownerDocument.defaultView.innerHeight;
      var mid = (Math.max(cr.top, 0) + Math.min(cr.bottom, vh)) / 2;
      if (!(cr.height > 0) || Math.min(cr.bottom, vh) - Math.max(cr.top, 0) < 20) mid = (items[0].cy + items[items.length - 1].cy) / 2;
      center = items[0];
      items.forEach(function (i) { if (Math.abs(i.cy - mid) < Math.abs(center.cy - mid)) center = i; });
    }
    var first = items[0].n, last = items[items.length - 1].n;
    return { items: items, center: center, marked: marked, sign: last > first ? 1 : last < first ? -1 : 0 };
  }
  // the date the page shows above the wheels ("03/10/2005"): the most reliable read-out of what is selected
  function headerPart(col, kind) {
    var e = col.parentElement, rx = /(?:^|[^\d])(\d{1,4})\s*[\/.\-]\s*(\d{1,2})\s*[\/.\-]\s*(\d{1,4})(?:[^\d]|$)/;
    for (var k = 0; e && k < 7; k++, e = e.parentElement) {
      var nodes = e.querySelectorAll("*");
      for (var i = 0; i < nodes.length && i < 600; i++) {
        var n = nodes[i];
        if (n.children && n.children.length) continue;
        var t = (n.textContent || "").replace(/\s+/g, " ").trim();
        if (t.length < 6 || t.length > 14) continue;
        var m = rx.exec(t);
        if (!m) continue;
        var a = parseInt(m[1], 10), b = parseInt(m[2], 10), c = parseInt(m[3], 10);
        var y, mo, d;
        if (m[1].length === 4) { y = a; mo = b; d = c; }
        else { y = c; if (a > 12) { d = a; mo = b; } else if (b > 12) { mo = a; d = b; } else { d = a; mo = b; } }
        return kind === "y" ? y : kind === "m" ? mo : d;
      }
    }
    return null;
  }
  // wait until the wheel stops moving (snap animation), then read it
  async function settledState(col, kind, W) {
    var last = null, same = 0, st = null;
    await sleep(70);
    for (var i = 0; i < 16; i++) {
      st = wheelState(col, kind);
      var hp = headerPart(col, kind);
      var key = (hp === null ? "-" : hp) + "|" + (st.center ? st.center.n : "-");
      if (key === last) { if (++same >= 2) break; } else same = 0;
      last = key;
      await sleep(110);
    }
    st.header = headerPart(col, kind);
    if (st.items.length >= 3) {
      var ds = [];
      for (var j = 1; j < st.items.length; j++) ds.push(st.items[j].cy - st.items[j - 1].cy);
      ds.sort(function (a, b) { return a - b; });
      W.rowH = Math.max(8, ds[Math.floor(ds.length / 2)] || 0) || W.rowH;
      if (st.sign) W.sign = st.sign;
    }
    return st;
  }
  // Inject a finger drag from page script (touch, then pointer, then mouse events): any distance, fast, no real touch, no HUD, no page scroll.
  function fireDrag(col, fam, dy) {
    var r = visibleRect(col), x = r.left + r.width / 2, y0 = (r.top + r.bottom) / 2;
    if (!(r.height > 0)) { var cr0 = col.getBoundingClientRect(); x = cr0.left + cr0.width / 2; y0 = cr0.top + cr0.height / 2; }
    var tgt = document.elementFromPoint(x, y0); if (!tgt || !(col.contains(tgt) || tgt.contains(col))) tgt = col;
    var w = tgt.ownerDocument.defaultView, n = Math.max(8, Math.min(60, Math.ceil(Math.abs(dy) / 18)));
    function ev(type, y) {
      var o = { bubbles: true, cancelable: true, clientX: x, clientY: y, screenX: x, screenY: y, view: w };
      try {
        if (fam === "touch") {
          var t = new w.Touch({ identifier: 7, target: tgt, clientX: x, clientY: y, pageX: x + w.pageXOffset, pageY: y + w.pageYOffset, screenX: x, screenY: y });
          var list = type === "touchend" ? [] : [t];
          return new w.TouchEvent(type, { bubbles: true, cancelable: true, touches: list, targetTouches: list, changedTouches: [t], view: w });
        }
        if (fam === "pointer") { o.pointerId = 7; o.pointerType = "touch"; o.isPrimary = true; o.buttons = type === "pointerup" ? 0 : 1; o.pressure = 0.5; return new w.PointerEvent(type, o); }
        o.buttons = type === "mouseup" ? 0 : 1; return new w.MouseEvent(type, o);
      } catch (_) { return null; }
    }
    var names = fam === "touch" ? ["touchstart", "touchmove", "touchend"] : fam === "pointer" ? ["pointerdown", "pointermove", "pointerup"] : ["mousedown", "mousemove", "mouseup"];
    var e0 = ev(names[0], y0); if (!e0) return Promise.resolve(false);
    tgt.dispatchEvent(e0);
    return (async function () {
      for (var i = 1; i <= n; i++) {
        var em = ev(names[1], y0 + dy * i / n); if (!em) return false;
        (fam === "mouse" ? w : tgt).dispatchEvent(em); await sleep(14);
      }
      await sleep(160);   // hold still before lifting: no fling
      var eu = ev(names[2], y0 + dy); if (eu) (fam === "mouse" ? w : tgt).dispatchEvent(eu);
      return true;
    })();
  }

  // Some wheels sit on top of a real (often hidden) date input. When one is there and its text can be rebuilt for the wanted
  // date, write it and fire input/change: no dragging at all. The wheel's own read-out must confirm it, else it is put back.
  async function trySetHiddenDate(col, p, dp) {
    try {
      var want = parseDate(p.wanted); if (!want) return false;
      var cy = headerPart(col, "y"), cm = headerPart(col, "m"), cd = headerPart(col, "d");
      if (cy === null || cm === null || cd === null || cm === cd) return false;
      var box = col.parentElement, seen = [];
      for (var k = 0; box && k < 8; k++, box = box.parentElement) {
        var ins = box.querySelectorAll("input");
        for (var i = 0; i < ins.length && i < 40; i++) {
          var inp = ins[i], v = String(inp.value || ""), toks = v.match(/\d+/g);
          if (!toks || toks.length !== 3 || v.length > 12 || seen.indexOf(inp) >= 0) continue;
          seen.push(inp);
          var roles = toks.map(function (t) { var n = parseInt(t, 10); return n === cy || (t.length === 2 && n === cy % 100) ? "y" : n === cm ? "m" : n === cd ? "d" : ""; });
          if (roles.slice().sort().join("") !== "dmy") continue;
          var idx = 0, nv = v.replace(/\d+/g, function (t) {
            var r = roles[idx++], n = r === "y" ? want.y : r === "m" ? want.m : want.d;
            var s2 = String(n); return t.length > s2.length ? s2.padStart(t.length, "0") : (r === "y" && t.length === 2 ? s2.slice(-2) : s2);
          });
          var w = inp.ownerDocument.defaultView, d = Object.getOwnPropertyDescriptor(w.HTMLInputElement.prototype, "value");
          if (!d || !d.set) continue;
          d.set.call(inp, nv); dispatch(inp, "input"); dispatch(inp, "change");
          await sleep(350);
          var h = headerPart(col, dp.kind);
          if (h === dp.n) return true;
          d.set.call(inp, v); dispatch(inp, "input"); dispatch(inp, "change");   // did not move the wheel: put it back
        }
      }
    } catch (_) {}
    return false;
  }

  async function chooseWheel(col, p) {
    try { await bringIntoView(col); } catch (_) {}
    var dp = datePart(p);
    if (!g.__ddgWheel || g.__ddgWheel.col !== col) g.__ddgWheel = { col: col, lastCenter: null, stuck: 0, synthDead: false, flip: false, swipes: 0, lastDist: null, gain: 1, lastReq: null, lastCur: null, sign: 0, rowH: 0, noMove: 0, rounds: 0, okHits: 0, lastNom: null, hist: [], cyc: 0, gainSmall: 0 };
    var W = g.__ddgWheel;
    for (var it = 0; it < 120; it++) {
      var s = await settledState(col, dp.kind, W);
      // the wheel's real window: its list is often taller than what its clipping parent shows
      var cr = visibleRect(col), band = safeBand();
      var top = cr.top, bot = cr.bottom;
      if (s.items.length >= 2) {
        var ity = s.items.map(function (i2) { var q = visibleRect(i2.el); return q.height > 0 ? q : null; }).filter(Boolean);
        if (ity.length >= 2) { top = Math.max(top, Math.min.apply(null, ity.map(function (q) { return q.top; }))); bot = Math.min(bot, Math.max.apply(null, ity.map(function (q) { return q.bottom; }))); }
      }
      if (bot - top < 60) { top = Math.max(cr.top, 0); bot = Math.min(cr.bottom, window.innerHeight || 800); }
      var ctr = (top + bot) / 2;
      if (ctr > band.hi || ctr < band.lo) {
        // the wheel lies under the HUD: bring it to mid-screen first
        try { col.scrollIntoView({ block: "center", behavior: "instant" }); } catch (_) {}
        await sleep(150); continue;
      }
      var haveCenter = s.items.length >= 1 && s.center;
      // a date text that does not change when the wheel moves is not a read-out: stop trusting it
      if (W.prevHdr !== undefined && W.prevHdr !== null && s.header === W.prevHdr && haveCenter && W.prevRaw !== undefined && s.center.n !== W.prevRaw) W.hdrDead = true;
      W.prevHdr = s.header; W.prevRaw = haveCenter ? s.center.n : undefined;
      if (W.hdrDead) s.header = null;
      // injected touches moved the page's state but not the drawn wheel (header and wheel disagree): use a real finger instead
      if (g.__ddgFam && g.__ddgFam !== "none" && s.header !== null && haveCenter && s.marked && s.header !== s.center.n) {
        g.__ddgFam = "none"; W.gain = 1; W.gainSmall = 0; W.lastNom = null; W.lastCur = null; W.hist = []; W.cyc = 0; W.noMove = 0; continue;
      }
      var cn = (haveCenter && s.marked) ? s.center.n : (s.header !== null ? s.header : (haveCenter ? s.center.n : null));
      if (cn === null) return { ok: false, err: "the wheel shows no readable items" };
      var need = dp.n - cn;
      if (need !== 0 && (!W.hiddenTried || (W.cyc >= 3 && W.hiddenTried === true))) {
        W.hiddenTried = W.hiddenTried ? 2 : true;
        if (await trySetHiddenDate(col, p, dp)) { await sleep(150); continue; }
      }
      if (need === 0) {
        // the value must still be right a moment later (a wheel can settle back)
        await sleep(350);
        var s3 = wheelState(col, dp.kind), h3 = headerPart(col, dp.kind);
        var c3 = (s3.center && s3.marked) ? s3.center.n : (h3 !== null ? h3 : (s3.center ? s3.center.n : null));
        if (c3 === dp.n) { g.__ddgWheel = null; return { ok: true, via: "wheel" }; }
        continue;
      }
      W.rounds++;
      // learn how far the wheel really moves for a finger drag: rows moved per row of finger travel
      if (W.lastNom !== null && W.lastCur !== null) {
        var moved = cn - W.lastCur;
        if (moved === 0) W.noMove++;
        else {
          W.noMove = 0;
          var gn = moved / W.lastNom;
          if (gn > 0.05) { if (Math.abs(W.lastNom) < 2.2) W.gainSmall = Math.min(40, gn); else W.gain = Math.min(40, gn); }
        }
        W.lastNom = null;
      }
      // the last drag was a try at ONE row: it moved too little (lo) or too far (hi). Narrow the drag size between them.
      if (W.f1 && W.f1.last) {
        var L = W.f1.last, prog = (cn - L.cur) * L.nsign;
        if (prog >= 2) W.f1.hi = Math.min(W.f1.hi, L.d);
        else if (prog === 0) W.f1.lo = Math.max(W.f1.lo, L.d);
        else if (prog === 1) W.f1.ok = L.d;
        W.f1.last = null;
      }
      // a value visited again without arriving: the drag size must change, not repeat
      W.hist.push(cn);
      if (W.hist.length > 6) W.hist.shift();
      if (W.hist.length >= 3 && W.hist.indexOf(cn) < W.hist.length - 1) W.cyc++; else if (W.hist.length >= 2 && W.hist[W.hist.length - 2] !== cn) W.cyc = Math.max(0, W.cyc - 1);
      if (W.lastCenter === cn) W.stuck++; else W.stuck = 0;
      W.lastCenter = cn;
      if (W.noMove >= 5 || W.rounds > 90) { g.__ddgWheel = null; return { ok: false, err: "the " + dp.kind + " wheel would not move to " + p.wanted + " (stuck on " + cn + ")" }; }

      // first try plain taps on the target row (cheap), exactly as before
      if (!W.synthDead && W.swipes === 0 && s.items.length >= 3 && s.center) {
        var tgt = null; s.items.forEach(function (i) { if (i.n === dp.n) tgt = i; });
        var down0 = (need * (s.sign || 1) > 0);
        var pick = tgt || (down0 ? s.items[s.items.length - 1] : s.items[0]);
        if (pick !== s.center) {
          synthClick(pick.el, true);
          await sleep(420);
          var s2 = wheelState(col, dp.kind);
          if (s2.items.length && s2.center && s2.center.n !== s.center.n) continue;
          W.synthDead = true;   // the wheel ignores dispatched clicks
          if (W.tapped !== true) { W.tapped = true; return { ok: false, stage: "wheel", err: "wheel needs a real tap", native: nativeInfo(pick.el, null, null, null, null, true) }; }
        }
      }
      // real drag: how many rows of finger travel, corrected by the learned gain
      var sign = W.sign || 1, rowH = W.rowH || (bot - top) / 5 || 40;
      var gUse = (Math.abs(need) < 3 && W.gainSmall) ? W.gainSmall : (W.gain || 1);
      var scales = [1, 0.55, 0.8, 0.35, 1.3, 0.7];
      var reqVal = need / gUse * (W.cyc > 0 ? scales[W.cyc % scales.length] : 1);
      if (W.noMove > 0) reqVal *= Math.pow(1.7, W.noMove);
      var dy = -reqVal * sign * rowH;               // finger moves up when the wanted value lies further down the list
      var minTravel = Math.max(14, rowH * 0.4);
      // 1st choice: inject the drag from script (any distance). Probed once per page; real touch when ignored.
      if (g.__ddgFam === undefined) {
        W.lastCur = cn;
        var probe = ["touch", "pointer", "mouse"], hit = null;
        for (var pi = 0; pi < probe.length && !hit; pi++) {
          await fireDrag(col, probe[pi], rowH * 1.6 * (need > 0 ? -sign : sign));
          await sleep(320);
          var sp = await settledState(col, dp.kind, W), hp = headerPart(col, dp.kind);
          var cp = (sp.center && sp.marked) ? sp.center.n : (hp !== null ? hp : (sp.center ? sp.center.n : null));
          var visOk = !!(sp.center && sp.marked && sp.center.n !== cn && (hp === null || hp === sp.center.n));   // header AND the drawn wheel moved together
          if (cp !== null && cp !== cn && (visOk || !(sp.center && sp.marked))) hit = probe[pi];
        }
        g.__ddgFam = hit || "none";
        W.lastNom = null; W.lastCur = null; W.gain = 1; W.gainSmall = 0; W.hist = [];
        continue;
      }
      if (Math.abs(need) === 1) {
        // last row: a bracket search on the drag length (the generic gain is not linear for tiny drags)
        W.f1 = W.f1 || { lo: 0, hi: Infinity, ok: 0, last: null };
        var F = W.f1, dmag = F.ok || (isFinite(F.hi) ? (F.lo + F.hi) / 2 : (F.lo > 0 ? F.lo * 1.6 : rowH * 0.7));
        if (isFinite(F.hi) && F.hi - F.lo < 2) dmag = F.hi;
        dmag = Math.max(6, dmag);
        var nsg = need > 0 ? 1 : -1;
        dy = -nsg * sign * dmag;
        W.f1.last = { d: dmag, cur: cn, nsign: nsg };
        W.lastNom = null;
        if (g.__ddgFam !== "none") { W.swipes++; await fireDrag(col, g.__ddgFam, dy); await sleep(250); continue; }
      } else if (Math.abs(dy) < minTravel) dy = dy > 0 ? minTravel : -minTravel;
      if (g.__ddgFam !== "none") {
        if (Math.abs(dy) > 3000) dy = dy > 0 ? 3000 : -3000;
        W.lastNom = -dy * sign / rowH; W.lastCur = cn; W.swipes++;
        await fireDrag(col, g.__ddgFam, dy);
        await sleep(250);
        continue;
      }
      // a real finger. The drag is handed straight to the page's view (the HUD cannot block it), so it may run across the
      // whole screen: start at the end of the wheel that leaves room for the full travel.
      var vh = window.innerHeight || 800;
      if (Math.abs(dy) > vh - 24) dy = dy > 0 ? vh - 24 : -(vh - 24);
      W.swipes++;
      var nat = nativeInfo(col, null, null, null, null, true);
      var wl = Math.max(top + 6, 4), wh = Math.min(bot - 6, vh - 4);
      if (wh - wl < 10) { wl = 4; wh = vh - 4; }
      var y1 = dy < 0 ? wh : wl, y2 = y1 + dy;
      if (y2 < 4) y2 = 4; if (y2 > vh - 4) y2 = vh - 4;
      dy = y2 - y1;
      if (Math.abs(dy) < 8) dy = dy >= 0 ? 8 : -8;
      W.lastNom = (Math.abs(need) === 1) ? null : -dy * sign / rowH; W.lastCur = cn;
      lockPage(true);
      return { ok: false, stage: "wheel", err: "wheel needs a drag", swipe: { x: cr.left + cr.width / 2, y: y1, y2: y2, dpr: nat.dpr, vx: nat.vx, vy: nat.vy, vs: nat.vs } };
    }
    g.__ddgWheel = null;
    return { ok: false, err: "the wheel never reached " + p.wanted };
  }

  var RADIO_SYN = { male: ["male", "man", "m", "boy", "mr", "he"], female: ["female", "woman", "f", "girl", "ms", "mrs", "miss", "she"], other: ["other", "non binary", "nonbinary", "non-binary", "prefer not to say", "unspecified", "x"] };
  function radioByValue(el, wanted) {
    try {
      var w = canon(wanted).replace(/\s+/g, " ").trim(), grp = [];
      var scope = el.form || document;
      var nm = el.getAttribute("name");
      grp = nm ? Array.prototype.slice.call(scope.querySelectorAll('input[type=radio]')).filter(function (r) { return r.getAttribute("name") === nm; }) : [];
      if (grp.length < 2) return null;
      var ws = [w];
      Object.keys(RADIO_SYN).forEach(function (k) { if (RADIO_SYN[k].indexOf(w) >= 0) ws = ws.concat(RADIO_SYN[k]); });
      var best = null;
      grp.forEach(function (r) {
        if (best) return;
        var lb = (r.labels && r.labels[0]) || r.closest("label");
        var lt = canon(lb ? text(lb) : "").replace(/\s+/g, " ").trim(), vv = canon(r.value || "");
        var words = lt.split(/[^a-z0-9]+/).filter(Boolean);
        for (var i = 0; i < ws.length; i++) {
          var x = ws[i];
          if (lt === x || vv === x || words.indexOf(x) >= 0 && x.length > 1) { best = r; return; }
        }
      });
      return best;
    } catch (_) { return null; }
  }
  // The control that holds an input which is only the keyboard handle of a custom select (react-select, downshift...).
  function comboHost(el) {
    try {
      if (lower(el.tagName) !== "input") return null;
      var t = lower(el.type || "text");
      if (t !== "text" && t !== "search" && t !== "") return null;
      var r = el.getBoundingClientRect();
      var cs = el.ownerDocument.defaultView.getComputedStyle(el);
      var tiny = r.width < 14 || cs.opacity === "0" || el.readOnly;
      var listy = lower(el.getAttribute("aria-autocomplete") || "") === "list" || lower(el.getAttribute("role") || "") === "combobox";
      var host = el.closest("[class*=control i],[class*=-container],[class*=select i],[role=combobox]");
      if (!host || host === el) return null;
      if (!(tiny || (listy && el.closest("[class*=control i]")))) return null;
      // the control itself (what a finger hits), not the whole wrapper that also holds the open menu
      var ctl = el.closest("[class*=control i]") || host;
      return ctl;
    } catch (_) { return null; }
  }
  // Disabled / grayed fields (City before State is chosen, a field a script enables later): wait a moment for the page to
  // enable it, then enable it ourselves so the value can go in.
  function disabledish(el) {
    try {
      for (var n = el, d = 0; n && n.nodeType === 1 && d < 4; n = n.parentElement, d++) {
        if (n.disabled === true || lower(n.getAttribute("aria-disabled")) === "true") return true;
        if (/(^|[\s_-])(is-)?disabled|--is-disabled|isDisabled/i.test(String(n.getAttribute("class") || ""))) return true;
      }
      return !!(el.closest && el.closest("fieldset[disabled]"));
    } catch (_) { return false; }
  }
  async function ensureEnabled(el, waitMs) {
    if (!el || !disabledish(el)) return;
    var t0 = Date.now();
    while (Date.now() - t0 < (waitMs == null ? 3000 : waitMs) && disabledish(el)) await sleep(200);
    if (!disabledish(el)) return;
    try {
      for (var n = el, d = 0; n && n.nodeType === 1 && d < 4; n = n.parentElement, d++) {
        if (n.disabled === true) { try { n.disabled = false; } catch (_) {} }
        n.removeAttribute("disabled"); n.removeAttribute("aria-disabled");
        var cl = n.getAttribute("class");
        if (cl && /disabled/i.test(cl)) n.setAttribute("class", cl.split(/\s+/).filter(function (c) { return !/disabled/i.test(c); }).join(" "));
        if (d === 0) { n.removeAttribute("readonly"); try { n.readOnly = false; } catch (_) {} }
      }
      var fs = el.closest && el.closest("fieldset[disabled]"); if (fs) fs.removeAttribute("disabled");
    } catch (_) {}
  }
  // ------------------------------------------------------------------ fill
  // the flag / "+91" control in the same row as [box]
  function dialTriggerNear(box) {
    var re = /^(?:[A-Za-z]{2,3}\s?)?\(?\+\s?\d{1,4}\)?$/;
    for (var q = box.parentElement, d = 0; q && d < 5; d++, q = q.parentElement) {
      var c = q.querySelectorAll("button,[role=button],[role=combobox],div,span,a");
      for (var i = 0; i < c.length && i < 200; i++) {
        var x = c[i]; if (x === box || x.contains(box) || x.querySelector("input")) continue;
        var t = (x.innerText || x.textContent || "").replace(/[\u25B2-\u25BF\u2304\u02C5]/g, "").replace(/\s+/g, " ").trim();
        if (t && t.length <= 12 && re.test(t) && visible(x)) return x;
      }
    }
    return null;
  }
  async function fill(p) {
    var posM = String(p.css || "").match(/\s@@([\d.]+),([\d.]+)$/);   // v41: "css @@0.42,0.55" = a field behind a closed shadow root, tapped at that position
    if (posM) p = Object.assign({}, p, { css: String(p.css).replace(posM[0], "") });
    var started = Date.now(), el = null;
    while (Date.now() - started < ELEMENT_WAIT_MS && !el) { el = findElement(p); if (!el) await sleep(250); }
    if (!el) return J({ ok: false, err: "field not found" });
    try { await bringIntoView(el); } catch (_) {}
    if (posM) {
      // v41: the field is behind a closed shadow root: page script cannot reach it. Ask for a REAL tap at the recorded position; the app then types the text.
      var pr = el.getBoundingClientRect(), vv = window.visualViewport;
      return J({ ok: false, stage: "typeat", native: { x: pr.left + pr.width * parseFloat(posM[1]), y: pr.top + pr.height * parseFloat(posM[2]), dpr: window.devicePixelRatio || 1,
        vx: vv ? vv.offsetLeft : 0, vy: vv ? vv.offsetTop : 0, vs: vv ? vv.scale : 1 } });
    }
    try { await ensureEnabled(el); } catch (_) {}
    try {
      var tag = lower(el.tagName), type = lower(el.type), wanted = String(p.wanted == null ? "" : p.wanted);
      // a radio group recorded as one "gender" step: tick the option the DATA names ("Female"), not only the one tapped while recording
      if (lower(el.type) === "radio" && wanted && !/^(true|false|1|0|on|off)$/i.test(wanted.trim())) {
        var alt = radioByValue(el, wanted);
        if (alt) { el = alt; try { await bringIntoView(el); } catch (_) {} }
      }
      if (checkLike(el) || /checkbox$/.test(lower(p.fieldType || ""))) {
        // ticking a box (terms, newsletter...) needs no stored data
        var wantTick = !/^(false|0|no|off|untick|uncheck)$/i.test(wanted.trim()) || lower(el.type) === "radio";
        return J(await setChecked(el, wantTick, p));
      }
      if (datePart(p) && !el.isContentEditable && isWheelColumn(el, p)) return J(await chooseWheel(el, p));
      // react-select style box: the recorded element is the tiny / read-only <input> inside the control. Typing into it does
      // nothing: open the control (mouse-down) and pick the option.
      var cb = comboHost(el);
      if (cb) { el = cb; try { await bringIntoView(el); } catch (_) {} await ensureEnabled(el); return J(await chooseCustomAny(el, p)); }
      // A country-code step that landed on the phone / e-mail box itself (the page swapped its layout after typing: Binance shows the
      // "+91" picker NEXT to the number): never type the code into the number, find the picker beside it and use that.
      if (p.fieldType === "countrycode" && (tag === "input" || tag === "textarea") && !el.readOnly &&
          !/^\s*\+?\s*\d{1,4}\s*$/.test(String(el.value || ""))) {
        var trig = null; try { trig = findDialTrigger(); } catch (_) {}
        if (!trig) { try { trig = dialTriggerNear(el); } catch (_) {} }
        if (trig && trig !== el) { el = trig; try { await bringIntoView(el); } catch (_) {} await ensureEnabled(el); return J(await chooseCustom(el, p)); }
        return J({ ok: false, err: "country-code picker not visible (the phone box is not split yet)" });
      }
      await bringIntoView(el);
      var isNative = tag === "input" || tag === "textarea" || tag === "select" || el.isContentEditable;
      // a date field that is a button ("Pick a date") opening a calendar
      if (/^dob/.test(p.fieldType || "") && !isNative && !datePart(p)) return J(await fillDateViaPopup(el, p));
      var isCustom = !isNative || el.matches(CUSTOM_SEL) ||
        (tag === "input" && !/^dob/.test(p.fieldType || "") && (el.readOnly || /^(combobox|button)$/.test(lower(el.getAttribute("role"))) || el.hasAttribute("aria-haspopup")));
      if (isCustom) return J(await chooseCustomAny(el, p));
      if (!wanted) return J({ ok: false, err: noData(p) });

      if (type === "checkbox" || type === "radio") {
        var want = !/^(false|0|no|off)$/i.test(wanted.trim());
        if (el.checked !== want) el.click();
        return J({ ok: el.checked === want, err: "checkbox did not change" });
      }
      if (tag === "select") return J(fillSelect(el, p));
      if (tag !== "input" && tag !== "textarea") {
        if (el.isContentEditable) { el.textContent = wanted; dispatch(el, "input"); return J({ ok: true }); }
        return J({ ok: false, err: "unsupported field element " + tag });
      }

      var win = el.ownerDocument.defaultView;
      function setValue(v) { if (!nativeValueSet(el, v)) throw new Error("could not write a value into <" + tag + ">"); }

      var isDate = /^date(time)?\d*$/.test(String(p.fieldType || "").toLowerCase());
      var isDob = /^dob/.test(p.fieldType) || isDate;
      var value = wanted;
      var wantedDate = String(wanted).replace(/[\sT]+\d{1,2}:\d{2}(:\d{2})?\s*(am|pm)?\s*$/i, "");   // a date-time keeps its time apart
      if (type === "date" || type === "datetime-local" || type === "month") {
        var d = parseDate(wantedDate);
        if (!d) return J({ ok: false, err: 'cannot read "' + wanted + '" as a date (use DD/MM/YYYY, YYYY-MM-DD or 15 Aug 1999)' });
        value = d.y + "-" + pad(d.m) + "-" + pad(d.d);
        if (type === "datetime-local") { var tm = String(wanted).match(/(\d{1,2}):(\d{2})\s*(am|pm)?/i); var hh = tm ? +tm[1] : 0; if (tm && tm[3]) { var pm = /pm/i.test(tm[3]); if (pm && hh < 12) hh += 12; if (!pm && hh === 12) hh = 0; } value += "T" + pad(hh) + ":" + (tm ? tm[2] : "00"); }
        if (type === "month") value = d.y + "-" + pad(d.m);
      } else if (datePart(p)) {
        // a single month/day/year text box: write just that part
        var dpt = datePart(p);
        var padTo = el.maxLength === 2 || /^(mm|dd)$/i.test(el.getAttribute("placeholder") || "");
        value = dpt.kind === "y" ? String(dpt.n) : (padTo ? pad(dpt.n) : String(dpt.n));
        if (dpt.kind === "y" && el.maxLength === 2) value = String(dpt.n).slice(-2);
      } else if (isDob) {
        var pd = parseDate(wantedDate);
        var shaped = pd ? (formatForPlaceholder(pd, el.getAttribute("placeholder") || "") || formatLikeSample(pd, el.value)) : null;
        if (shaped) value = shaped;
        // a date-time text box: the time of the data goes after the date
        var tm2 = String(wanted).match(/(\d{1,2}):(\d{2})/);
        if (shaped && tm2 && /^datetime/i.test(String(p.fieldType || "")) && !/:/.test(shaped)) value = shaped + " " + pad(+tm2[1]) + ":" + tm2[2];
      }

      // v39: a phone box that is ALSO the country-code box (VK ID: "+353" is in it after the code step). Clearing it and typing the number
      // letter by letter lets the page re-read the first digits as a new code ("+353 ..." became "+53 ..."): keep the code, add the number.
      var keepPrefix = "";
      try {
        var curv = String(el.value || "").trim();
        if (/^phone\d?$/i.test(String(p.fieldType || "")) && /^\+\s?\d{1,4}$/.test(curv)) {
          keepPrefix = curv.replace(/\s+/g, "");
          var natl = String(value).trim(), cd = keepPrefix.replace(/\D/g, "");
          if (natl.charAt(0) === "+") { var nd = natl.replace(/^\+\s*/, ""); natl = nd.indexOf(cd) === 0 ? nd.slice(cd.length) : natl; }
          value = keepPrefix + " " + natl.replace(/^\s+/, "");
        }
      } catch (_) {}
      // v39: the box is centred on screen while it is filled, and the soft keyboard never opens (inputmode=none for the moment of the fill)
      try { el.scrollIntoView({ block: "center", inline: "nearest" }); await sleep(180); } catch (_) {}
      var prevIM = el.getAttribute("inputmode"), hadIM = el.hasAttribute("inputmode");
      var restoreIM = function () { try { if (hadIM) el.setAttribute("inputmode", prevIM); else el.removeAttribute("inputmode"); } catch (_) {} };
      try { el.setAttribute("inputmode", "none"); } catch (_) {}
      setTimeout(restoreIM, 2500);
      // focus first: a box that only shows or accepts its value after it was focused (floating labels, "touched" state) needs it
      try { el.focus({ preventScroll: true }); } catch (_) {}
      setValue(keepPrefix); fireInput(el, null, "deleteContentBackward");
      // v40: a date is written in ONE go. Typed letter by letter, the half-written "1", "15", "15 A" ... reach the page's date parser one after the
      // other, and some pages (demoqa's react-datepicker) throw on them and the whole page turns white while the run says "Finished".
      if (p.humanize && !keepPrefix && !isDob && type !== "date" && type !== "datetime-local" && type !== "month") {
        var cur = "";
        for (var i = 0; i < value.length; i++) { cur += value[i]; setValue(cur); fireInput(el, value[i], "insertText"); await sleep(50 + Math.random() * 80); }
      } else { setValue(value); fireInput(el, value, "insertText"); }
      dispatch(el, "change");
      if (isDob) {
        var typedPicked = false;
        try { typedPicked = await commitTypedPick(el, value); } catch (_) {}
        // A calendar pop-up that opened on focus (react-datepicker, jQuery UI...): close it with Escape, never Enter
        // (Enter makes the calendar re-select its highlighted day, today, and the typed date is lost).
        if (!typedPicked) try { ["keydown", "keyup"].forEach(function (t) { el.dispatchEvent(new win.KeyboardEvent(t, { key: "Escape", code: "Escape", keyCode: 27, which: 27, bubbles: true, cancelable: true })); }); } catch (_) {}
        await sleep(120);
        try { el.blur(); } catch (_) {}
        await sleep(200);
        if (!(el.value === value || sameEntered(el.value, value))) {
          // the page put its own date back: write ours once more and leave the box
          try { setValue(value); dispatch(el, "input"); dispatch(el, "change"); el.blur(); } catch (_) {}
          await sleep(150);
        }
      }
      if (!isDob && value) {
        // a page that is still starting up (hydration) wipes or replaces the box a moment later: look again and write it once more
        await sleep(450);
        if (!el.isConnected) { var e2 = null; try { e2 = findElement(p); } catch (_) {} if (e2 && e2.value !== undefined) el = e2; }
        if (el.isConnected && el.value !== value && !sameEntered(el.value, value)) {
          try { setValue(value); dispatch(el, "input"); dispatch(el, "change"); } catch (_) {}
          await sleep(250);
        }
      }
      // leave the box the way a person does: this is what makes a page commit the value into what it shows
      if (!isDob) { try { el.blur(); } catch (_) {} await sleep(150); }
      restoreIM();
      if (!el.isConnected) {
        var e3 = null; try { e3 = findElement(p); } catch (_) {}
        if (!e3) return J({ ok: false, err: 'the page removed the box while it was being filled - its own script most likely crashed on "' + String(value).slice(0, 24) + '"' });
        el = e3;
      }
      var ok = el.value === value || sameEntered(el.value, value);
      return J(ok ? { ok: true } : { ok: false, err: 'value did not stick (page shows "' + String(el.value).slice(0, 24) + '", wanted "' + String(value).slice(0, 24) + '", input type ' + (type || "text") + ")" });
    } catch (e) { return J({ ok: false, err: describeError(e, el, "fill") }); }
  }

  // ------------------------------------------------------------------ click
  async function click(p) {
    var labels = (p.labels || []).map(function (s) { return canon(s); }).filter(function (l) { return l && !/^(button|element|option|click|link|item|icon|div|span|text)$/.test(l); });
    var SEL = 'a,button,input[type=submit],input[type=button],input[type=image],[role=button],[role=link],[role=menuitem],[role=menuitemradio],[role=option],[role=tab],[role=treeitem],[onclick],[aria-haspopup],[aria-expanded],[aria-controls],[tabindex]:not([tabindex="-1"]),summary,li';
    function attr(el, a) { return (el.getAttribute(a) || "").toLowerCase().trim(); }
    function textMatches(el, exact) {
      var t = canon(text(el)), a = canon(attr(el, "aria-label")), ti = canon(attr(el, "title"));
      return labels.some(function (l) { return exact ? (t === l || a === l || ti === l) : (t.indexOf(l) >= 0 || a.indexOf(l) >= 0 || ti.indexOf(l) >= 0); });
    }
    function clickable(el) {
      if (!el) return el;
      var direct = el.closest && el.closest(SEL);
      if (direct && direct !== document.body && direct !== document.documentElement) {
        // a big wrapper that merely contains the label is not the control
        if (direct === el || text(direct).length <= text(el).length + 40) return direct;
        return el;
      }
      var n = el;
      for (var i = 0; n && i < 5; i++, n = n.parentElement) {
        if (!n || n === document.body || n === document.documentElement) break;
        var role = attr(n, "role"), cls = attr(n, "class"), st = null;
        try { st = getComputedStyle(n); } catch (_) {}
        if (/option|menuitem|treeitem|tab|button|link/.test(role) || n.hasAttribute("onclick") || n.hasAttribute("aria-haspopup") ||
            n.hasAttribute("aria-expanded") || n.hasAttribute("data-value") || (st && st.cursor === "pointer") ||
            /country|region|dropdown|select|option|picker|calendar|date|year/.test(cls)) return n;
      }
      return el;
    }
    function bySelectors() {
      var tries = [
        ["id", function () { return p.id ? document.getElementById(p.id) : null; }],
        ["css", function () { return p.css ? document.querySelector(p.css) : null; }],
        ["xpath", function () { return p.xpath ? document.evaluate(p.xpath, document, null, 9, null).singleNodeValue : null; }],
        ["name", function () { return p.name ? document.getElementsByName(p.name)[0] : null; }]
      ];
      for (var i = 0; i < tries.length; i++) { try { var e = tries[i][1](); if (e && visible(e)) return { el: e, via: tries[i][0] }; } catch (_) {} }
      return null;
    }
    function byText() {
      if (!labels.length) return null;
      var all = deepAll(SEL).filter(visible);
      function smallest(list) {
        return list.slice().sort(function (a, b) {
          var d = text(a).length - text(b).length; if (d) return d;
          var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect(); return ra.width * ra.height - rb.width * rb.height;
        })[0];
      }
      var ex = all.filter(function (x) { return textMatches(x, true); });
      if (ex.length) return clickable(smallest(ex));
      var loose = deepAll("div,span,li,p,[role=option],[data-value]").filter(function (x) {
        if (!visible(x)) return false;
        var t = text(x); return t.length > 0 && t.length <= 120 && textMatches(x, true);
      });
      if (loose.length) return clickable(smallest(loose));
      // contains the label, but only a control that is about the label's size (never a wrapper holding other buttons)
      var maxLen = Math.max.apply(null, labels.map(function (l) { return l.length; })) + 30;
      var part = all.filter(function (x) { return textMatches(x, false) && text(x).length <= maxLen; });
      return part.length ? clickable(smallest(part)) : null;
    }
    // "Use AMERICAN SAMOA" / "Use UNITED STATES OF AMERICA": a button whose text carries a value that changes from run to run.
    // The step is not tied to the recorded text: take the button with the same first word(s) that names what was just entered.
    var PREFIX = /^(use|select|choose|continue with|continue to|stay (?:on|in)|shop (?:in|on)|go to|switch to|visit)\s+\S/;
    var recent = (p.recent || []).map(function (v) { return canon(v); }).filter(function (v) { return v.length >= 2; });
    var dynPrefix = null;
    labels.forEach(function (l) { var m = PREFIX.exec(l); if (m && !dynPrefix) dynPrefix = m[1]; });
    function acronym(t) { return t.split(/\s+/).filter(function (w) { return !/^(of|the|and|de|del|la)$/.test(w); }).map(function (w) { return w[0]; }).join(""); }
    function byDynamic() {
      if (!dynPrefix || !recent.length) return null;
      var cands = deepAll("a,button,[role=button],[role=link],input[type=submit],input[type=button],[onclick]").filter(function (x) {
        if (!visible(x)) return false;
        var t = canon(text(x)); return t.indexOf(dynPrefix + " ") === 0 && t.length <= 90;
      });
      var good = cands.filter(function (x) {
        var rem = canon(text(x)).slice(dynPrefix.length).trim();
        return recent.some(function (v) {
          var vv = v.replace(/[^a-z0-9 ]/g, " ").replace(/\s+/g, " ").trim(), rr = rem.replace(/[^a-z0-9 ]/g, " ").replace(/\s+/g, " ").trim();
          return vv && rr && (rr.indexOf(vv) >= 0 || (rr.length >= 3 && vv.indexOf(rr) >= 0) || acronym(rr) === vv.replace(/ /g, ""));
        });
      });
      if (!good.length) return null;
      good.sort(function (a, b2) { return text(a).length - text(b2).length; });
      return good[0];
    }
    var lenient = false;
    function find() {
      var dyn = byDynamic();
      if (dyn) return { el: clickable(dyn), via: "dynamic" };
      var s = bySelectors(), t = byText();
      if (s) {
        if (!labels.length || !text(s.el) || textMatches(s.el, false)) return { el: clickable(s.el), via: s.via };
        if (t) return { el: t, via: "text" };
        // the recorded selector now points at a control with other text ("Continue with Email" instead of "Create account"):
        // wait for the right one before settling for it
        return lenient ? { el: clickable(s.el), via: s.via + "?" } : null;
      }
      return t ? { el: t, via: "text" } : null;
    }
    var start = Date.now(), hit = null;
    while (Date.now() - start < ELEMENT_WAIT_MS) { lenient = Date.now() - start > ELEMENT_WAIT_MS * 0.6; hit = find(); if (hit) break; await sleep(300); }
    if (!hit) {
      var shown = deepAll("a,button").filter(visible).slice(0, 10).map(function (x) { return text(x).slice(0, 25); });
      return J({ ok: false, err: "click target not found. labels=" + JSON.stringify(p.labels || []) +
        " selectors(id/css/xpath/name)=" + [!!p.id, !!p.css, !!p.xpath, !!p.name].join("/") + " visible a/button=" + JSON.stringify(shown) });
    }
    try {
      var el = hit.el;
      // A radio / checkbox choice (Bootstrap "custom-control": hidden <input> + drawn circle on its <label>): click the LABEL
      // (what a finger hits), never the wrapper div that merely contains the text. A disabled choice is waited for just
      // before the click (see below), not rejected here.
      var choiceIn = null, choiceName = "";
      try {
        var ins = el.tagName === "INPUT" ? [el] : Array.prototype.slice.call(el.querySelectorAll ? el.querySelectorAll("input[type=radio],input[type=checkbox]") : []);
        ins = ins.filter(function (x) { var t = lower(x.type); return t === "radio" || t === "checkbox"; });
        if (ins.length > 1 && labels.length) {
          var ml = ins.filter(function (x) { var lb = (x.labels && x.labels[0]) || x.closest("label"); return lb && textMatches(lb, true); });
          if (ml.length) ins = ml;
        }
        if (ins.length === 1 && (el.tagName === "INPUT" || text(el).length <= 60 || labels.length)) {
          var rin = ins[0], lab0 = (rin.labels && rin.labels[0]) || rin.closest("label");
          // a wrapper that also holds its own button / select / link (outside the choice's label) is something else: leave it alone
          var others = el.tagName === "INPUT" ? [] : Array.prototype.filter.call(el.querySelectorAll("button,select,[role=button],a[href]"), function (q) { return !(lab0 && lab0.contains(q)); });
          if (!others.length) {
            choiceIn = rin; choiceName = lab0 ? text(lab0) : rin.value;
            el = lab0 && visible(lab0) ? lab0 : (visible(rin) ? rin : el);
          }
        }
      } catch (_) {}
      // the element that really carries the label (a wrapper's centre can sit on some other button)
      if (labels.length && text(el).length > Math.max.apply(null, labels.map(function (l) { return l.length; })) + 30) {
        var inner = deepAll("a,button,span,div,p,li,[role=button],[role=link]").filter(function (x) {
          return x !== el && el.contains(x) && visible(x) && textMatches(x, true);
        });
        if (inner.length) { inner.sort(function (a, b) { return text(a).length - text(b).length; }); el = inner[0]; }
      }
      el.scrollIntoView({ block: "center" });
      await sleep(250);
      // The page may have re-rendered while we scrolled: a click on a detached node goes nowhere but "succeeds". Find it again once.
      if (!el.isConnected) {
        var again = null; try { again = find(); } catch (_) {}
        if (again && again.el && again.el.isConnected) { el = again.el; try { el.scrollIntoView({ block: "center" }); } catch (_) {} await sleep(150); }
        else return J({ ok: false, err: "the click target was replaced by the page after it was found (stale element) and could not be found again. labels=" + JSON.stringify(p.labels || []) });
      }
      if (el.tagName === "A" && el.target === "_blank") el.target = "_self";
      window.__ddgNavMark = true;
      try { el.focus(); } catch (_) {}
      // check enabled / disabled AT CLICK TIME (the fields were just filled, the page may still be enabling the control)
      if (choiceIn) {
        var cw = Date.now();
        while (choiceIn.disabled && Date.now() - cw < 4000) await sleep(200);
        if (choiceIn.disabled) return J({ ok: false, err: 'the choice "' + choiceName + '" is still disabled after 4 s' });
      } else {
        var isOff = function () { return !!(el.disabled || el.getAttribute("aria-disabled") === "true"); };
        if (isOff()) {
          var bw = Date.now();
          while (isOff() && Date.now() - bw < 3000) await sleep(200);
          // still disabled after 3 s: click anyway, exactly as before
        }
      }
      // v29: watch the page for a reaction, so the engine can tap for real when the page ignored the dispatched click
      var chk = { el: el, href: location.href, muts: 0, mo: null, root: null };
      try {
        chk.root = el.closest("[role=dialog],[aria-modal=true],dialog,form,[class*=modal i],[class*=dialog i],[class*=popup i],main,section") || null;
        if (chk.root === document.body || chk.root === document.documentElement) chk.root = null;
      } catch (_) {}
      try {
        chk.cb = function (list) {
          for (var i = 0; i < list.length; i++) {
            var t = list[i].target;
            if (t && t.nodeType === 1 && t.closest && t.closest("[data-automation-hud]")) continue;
            // only changes around the clicked control count (a modal / form / its section), not ads and animations elsewhere
            if (chk.root && t && !(chk.root.contains(t) || (t.contains && t.contains(chk.root)))) continue;
            chk.muts++;
          }
        };
        chk.mo = new MutationObserver(chk.cb);
        chk.mo.observe(document.documentElement, { subtree: true, childList: true, attributes: true, characterData: true });
      } catch (_) {}
      // Wait (bounded) until nothing sits on top of the control: an overlay that is still fading out swallows a finger.
      var cover = coveredBy(el), cw2 = Date.now();
      while (cover && Date.now() - cw2 < 3000) { await sleep(150); cover = el.isConnected ? coveredBy(el) : null; }
      chk.coveredBy = cover ? describeNode(cover) : "";
      g.__ddgClickCheck = chk;
      synthClick(el);
      return J({ ok: true, via: hit.via, covered: chk.coveredBy });
    } catch (e) { return J({ ok: false, err: "click error: " + e.message }); }
  }

  // After a ClickNext: did the page react? Answers ok:true when it did (or the page was replaced); otherwise a real tap position.
  async function clickcheck() {
    var c = g.__ddgClickCheck;
    g.__ddgClickCheck = null;
    if (!c) return J({ ok: true, via: "page replaced" });
    await sleep(250);
    try { if (c.mo) c.mo.disconnect(); } catch (_) {}
    var el = c.el;
    if (c.muts > 0 || location.href !== c.href) return J({ ok: true, via: "page reacted" });
    // detached with nothing changing around it: the node was already stale, the click never landed (not a reaction)
    if (!el || !el.isConnected) return J({ ok: false, stage: "stale", err: "the clicked element was removed from the page without any other change: the click did not land on a live element" });
    if (!visible(el)) return J({ ok: true, via: "page reacted" });
    // keep watching: the engine now taps for real and asks again, and a reaction in place (no navigation) must still count
    try { if (c.cb) { c.muts = 0; c.mo = new MutationObserver(c.cb); c.mo.observe(document.documentElement, { subtree: true, childList: true, attributes: true, characterData: true }); g.__ddgClickCheck = c; } } catch (_) {}
    return J({ ok: false, stage: "tap", native: nativeInfo(el), err: "the page ignored the click" + (c.coveredBy ? "; the target was covered by <" + c.coveredBy + ">" : "") });
  }

  // ------------------------------------------------------------------ Selenium-style reads and waits
  // query:   {op: exists|visible|enabled|text|value|attr|checked, attr?, expect?}  + the usual locator fields (id/css/xpath/name/hints)
  //          -> {ok, found, value}; with `expect` the answer is also compared (verify entered value / verify selection)
  function readOp(el, p) {
    var op = p.op || "exists";
    if (op === "exists") return true;
    if (!el) return null;
    if (op === "visible") return visible(el);
    if (op === "enabled") return !disabledish(el);
    if (op === "text") return text(el);
    if (op === "value") return el.value != null && el.value !== "" ? String(el.value) : text(el);
    if (op === "attr") return el.getAttribute(p.attr || "");
    if (op === "checked") return stateOf(el);
    return null;
  }
  async function query(p) {
    var el = null; try { el = findElement(p); } catch (_) {}
    var found = !!el, v = readOp(el, p);
    if (p.op && p.op !== "exists" && !found) return J({ ok: false, found: false, err: "element not found, so '" + p.op + "' could not be read" });
    if (p.expect !== undefined && p.expect !== null) {
      var same = p.op === "text" || p.op === "value" || p.op === "attr"
        ? (sameEntered(v, p.expect) || valueMatches(v, { fieldType: p.fieldType || "", wanted: p.expect }, true))
        : String(v) === String(p.expect);
      return J({ ok: same, found: found, value: v, err: same ? undefined : "expected " + JSON.stringify(p.expect) + " but the page shows " + JSON.stringify(v == null ? null : String(v).slice(0, 60)) });
    }
    return J({ ok: true, found: found, value: v });
  }
  // waitfor: {condition: exists|visible|hidden|gone|clickable|enabled|text|value|urlchange|urlcontains, text?, fromUrl?, timeoutMs?}
  async function waitFor(p) {
    var cond = p.condition || "visible", limit = Math.min(Math.max(Number(p.timeoutMs) || 15000, 200), 120000);
    var t0 = Date.now(), last = "";
    function check() {
      var el = null; try { el = p.css || p.id || p.xpath || p.name ? findElement(p) : null; } catch (_) {}
      switch (cond) {
        case "exists": last = el ? "present" : "absent"; return !!el;
        case "gone": last = el ? "still present" : "absent"; return !el;
        case "visible": last = el ? (visible(el) ? "visible" : "present but not visible") : "absent"; return !!el && visible(el);
        case "hidden": last = el ? (visible(el) ? "still visible" : "hidden") : "absent"; return !el || !visible(el);
        case "enabled": last = el ? (disabledish(el) ? "present but disabled" : "enabled") : "absent"; return !!el && !disabledish(el);
        case "clickable": {
          if (!el) { last = "absent"; return false; }
          if (!visible(el)) { last = "present but not visible"; return false; }
          if (disabledish(el)) { last = "present but disabled"; return false; }
          var cv = coveredBy(el); if (cv) { last = "covered by <" + describeNode(cv) + ">"; return false; }
          last = "clickable"; return true;
        }
        case "text": {
          var hay = canon(el ? text(el) : (document.body ? document.body.innerText : "")); last = "text not found (" + hay.length + " characters read)";
          return !!canon(p.text) && hay.indexOf(canon(p.text)) >= 0;
        }
        case "value": last = el ? 'shows "' + String(el.value == null ? "" : el.value).slice(0, 40) + '"' : "absent"; return !!el && sameEntered(el.value, p.text);
        case "urlchange": last = "still " + location.href.slice(0, 80); return location.href !== (p.fromUrl || "");
        case "urlcontains": last = "url is " + location.href.slice(0, 80); return location.href.indexOf(p.text || "") >= 0;
        default: last = "unknown condition " + cond; return false;
      }
    }
    if (!/^(exists|gone|visible|hidden|enabled|clickable|text|value|urlchange|urlcontains)$/.test(cond)) return J({ ok: false, err: "unknown wait condition '" + cond + "'" });
    while (Date.now() - t0 < limit) { if (check()) return J({ ok: true, waitedMs: Date.now() - t0 }); await sleep(150); }
    return J({ ok: false, err: "timed out after " + (Date.now() - t0) + " ms waiting for '" + cond + "'; last state: " + last });
  }

  // ------------------------------------------------------------------ frames
  async function local(kind, params) {
    g.__ddgHudTop = !!(params && params.hudTop);
    lockPage(false);
    if (kind === "clickcheck") return await clickcheck();
    if (kind === "fill") return await fill(params);
    if (kind === "click") return await click(params);
    if (kind === "verify") return await verify();
    if (kind === "peek") {
      var pe = null; try { pe = findElement(params); } catch (_) {}
      return J({ ok: !!pe, value: pe ? String(pe.value != null && pe.value !== "" ? pe.value : (pe.isContentEditable ? pe.textContent : "")) : "" });
    }
    if (kind === "pick") return await pick(params);
    if (kind === "query") return await query(params);
    if (kind === "waitfor") return await waitFor(params);
    return J({ ok: false, err: "unknown executor call " + kind });
  }

  // Run inside the child frame whose hostname is `host`.
  function relay(kind, params, host) {
    return new Promise(function (resolve) {
      var id = "x" + Math.random().toString(36).slice(2);
      var kids = [];
      try { for (var i = 0; i < window.frames.length; i++) kids.push(window.frames[i]); } catch (_) {}
      if (!kids.length) return resolve(J({ ok: false, err: "this page has no frames (step was recorded inside a frame)" }));
      var pending = kids.length, firstFail = null, done = false, timer = null;
      function finish(r) {
        if (done) return; done = true;
        window.removeEventListener("message", onMsg); clearTimeout(timer); resolve(r);
      }
      function addFrameOffset(n, src) {
        try {
          var f = Array.prototype.slice.call(document.querySelectorAll("iframe,frame")).filter(function (x) { return x.contentWindow === src; })[0];
          if (f) { var r = f.getBoundingClientRect(); n.x += r.left + f.clientLeft; n.y += r.top + f.clientTop; }
        } catch (_) {}
      }
      function onMsg(ev) {
        var d = ev.data;
        if (!d || typeof d !== "object" || d.__ddgRec !== "res" || d.id !== id) return;
        pending--;
        if (d.skipped) { if (pending <= 0) finish(firstFail || J({ ok: false, err: "no frame with host " + host + " answered (the executor must be loaded in the frame: reload the page after starting automation)" })); return; }
        var r; try { r = JSON.parse(d.result); } catch (_) { r = { ok: false, err: "bad frame answer" }; }
        if (r.native) addFrameOffset(r.native, ev.source);
        if (r.ok || r.native) return finish(J(r));
        if (!firstFail) firstFail = J(r);
        if (pending <= 0) finish(firstFail);
      }
      window.addEventListener("message", onMsg);
      timer = setTimeout(function () { finish(firstFail || J({ ok: false, err: "frame " + host + " did not answer in time" })); }, FRAME_TIMEOUT_MS);
      kids.forEach(function (w) {
        try { w.postMessage({ __ddgRec: "exec", id: id, kind: kind, params: params, host: host }, "*"); } catch (_) { pending--; }
      });
    });
  }

  async function run(kind, params, host) {
    params = params || {};
    if (host) return await relay(kind, params, host);
    return await local(kind, params);
  }

  // every frame (not the top page) executes requests that name its hostname
  window.addEventListener("message", function (ev) {
    var d = ev.data;
    if (!d || typeof d !== "object" || d.__ddgRec !== "exec" || IS_TOP) return;
    var src = ev.source;
    function send(o) { try { src.postMessage(Object.assign({ __ddgRec: "res", id: d.id }, o), "*"); } catch (_) {} }
    if (d.host && d.host !== frameKey()) { send({ skipped: true }); return; }
    local(d.kind, d.params || {}).then(
      function (r) { send({ result: r }); },
      function (e) { send({ result: J({ ok: false, err: "frame error: " + (e && e.message) }) }); }
    );
  }, false);

  g.__ddgExec = { run: run, fill: fill, click: click, verify: verify, version: "e1" };
})();