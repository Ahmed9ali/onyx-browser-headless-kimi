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
      (/^dob/.test(p.fieldType || "") ? "; a date of birth value is needed in My Data or the script's default group" : /^date/.test(p.fieldType || "") ? "; a date is generated for this field, check that the Data group has one" : "") + ")";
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
  // country names as sites write them in their own language (generated from CLDR): matching must not depend on what this WebView's Intl knows
  var CTRY_I18N = {"AC":"阿森松岛|阿森松島|о-в Вознесения|جزيرة أسينشيون|アセンション島|어센션섬|Isla de la Ascensión|Île de l’Ascension|Ascension|Ilha de Ascensão|असेंशन द्वीप|เกาะแอสเซนชัน|Đảo Ascension|Ascension Adası|Isola Ascensione|Pulau Ascension|جزایر آسنسیون|האי אסנשן|Острів Вознесіння|Wyspa Wniebowstąpienia","AD":"安道尔|安道爾|Андорра|أندورا|アンドラ|안도라|Andorre|एंडोरा|อันดอร์รา|آندورا|אנדורה|Andora","AE":"阿拉伯联合酋长国|阿拉伯聯合大公國|ОАЭ|الإمارات العربية المتحدة|アラブ首長国連邦|아랍에미리트|Emiratos Árabes Unidos|Émirats arabes unis|Vereinigte Arabische Emirate|Emirados Árabes Unidos|संयुक्त अरब अमीरात|สหรัฐอาหรับเอมิเรตส์|Các Tiểu Vương quốc Ả Rập Thống nhất|Birleşik Arap Emirlikleri|Emirati Arabi Uniti|Uni Emirat Arab|امارات متحدهٔ عربی|איחוד האמירויות הערביות|Обʼєднані Арабські Емірати|Zjednoczone Emiraty Arabskie|Verenigde Arabische Emiraten|阿联酋","AF":"阿富汗|Афганистан|أفغانستان|アフガニスタン|아프가니스탄|Afganistán|Afeganistão|अफ़गानिस्तान|อัฟกานิสถาน|Afganistan|افغانستان|אפגניסטן|Афганістан","AG":"安提瓜和巴布达|安地卡及巴布達|Антигуа и Барбуда|أنتيغوا وبربودا|アンティグア・バーブーダ|앤티가 바부다|Antigua y Barbuda|Antigua-et-Barbuda|Antigua und Barbuda|Antígua e Barbuda|एंटिगुआ और बरबुडा|แอนติกาและบาร์บูดา|Antigua và Barbuda|Antigua ve Barbuda|Antigua e Barbuda|Antigua dan Barbuda|آنتیگوا و باربودا|אנטיגואה וברבודה|Антигуа і Барбуда|Antigua i Barbuda|Antigua en Barbuda","AI":"安圭拉|安奎拉|Ангилья|أنغويلا|アンギラ|앵귈라|Anguila|एंग्विला|แองกวิลลา|آنگویلا|אנגווילה|Ангілья","AL":"阿尔巴尼亚|阿爾巴尼亞|Албания|ألبانيا|アルバニア|알바니아|Albanie|Albanien|Albânia|अल्बानिया|แอลเบเนีย|Arnavutluk|آلبانی|אלבניה|Албанія|Albanië","AM":"亚美尼亚|亞美尼亞|Армения|أرمينيا|アルメニア|아르메니아|Arménie|Armenien|Armênia|आर्मेनिया|อาร์เมเนีย|Ermenistan|ارمنستان|ארמניה|Вірменія|Armenië","AO":"安哥拉|Ангола|أنغولا|アンゴラ|앙골라|अंगोला|แองโกลา|آنگولا|אנגולה","AQ":"南极洲|南極洲|Антарктида|أنتاركتيكا|南極|남극 대륙|Antártida|Antarctique|Antarktis|अंटार्कटिका|แอนตาร์กติกา|Nam Cực|Antarktika|Antartide|جنوبگان|אנטארקטיקה|Антарктика|Antarktyda","AR":"阿根廷|Аргентина|الأرجنتين|アルゼンチン|아르헨티나|Argentine|Argentinien|अर्जेंटीना|อาร์เจนตินา|Arjantin|آرژانتین|ארגנטינה|Argentyna|Argentinië","AS":"美属萨摩亚|美屬薩摩亞|Американское Самоа|ساموا الأمريكية|米領サモア|아메리칸 사모아|Samoa Americana|Samoa américaines|Amerikanisch-Samoa|अमेरिकी समोआ|อเมริกันซามัว|Samoa thuộc Mỹ|Amerikan Samoası|Samoa Americane|Samoa Amerika|ساموآی امریکا|סמואה האמריקנית|Американське Самоа|Samoa Amerykańskie|Amerikaans-Samoa","AT":"奥地利|奧地利|Австрия|النمسا|オーストリア|오스트리아|Autriche|Österreich|Áustria|ऑस्ट्रिया|ออสเตรีย|Áo|Avusturya|اتریش|אוסטריה|Австрія|Oostenrijk","AU":"澳大利亚|澳洲|Австралия|أستراليا|オーストラリア|오스트레일리아|Australie|Australien|Austrália|ऑस्ट्रेलिया|ออสเตรเลีย|Avustralya|استرالیا|אוסטרליה|Австралія|Australië","AW":"阿鲁巴|荷屬阿魯巴|Аруба|أروبا|アルバ|아루바|अरूबा|อารูบา|آروبا|ארובה","AX":"奥兰群岛|奧蘭群島|Аландские о-ва|جزر آلاند|オーランド諸島|올란드 제도|Islas Aland|Îles Åland|Ålandinseln|Ilhas Aland|एलैंड द्वीपसमूह|หมู่เกาะโอลันด์|Quần đảo Åland|Åland Adaları|Isole Åland|Kepulauan Aland|جزایر آلاند|איי אולנד|Аландські Острови|Wyspy Alandzkie|Åland","AZ":"阿塞拜疆|亞塞拜然|Азербайджан|أذربيجان|アゼルバイジャン|아제르바이잔|Azerbaiyán|Azerbaïdjan|Aserbaidschan|Azerbaijão|अज़रबैजान|อาเซอร์ไบจาน|Azerbaycan|Azerbaigian|جمهوری آذربایجان|אזרבייג׳ן|Azerbejdżan|Azerbeidzjan","BA":"波斯尼亚和黑塞哥维那|波士尼亞與赫塞哥維納|Босния и Герцеговина|البوسنة والهرسك|ボスニア・ヘルツェゴビナ|보스니아 헤르체고비나|Bosnia y Herzegovina|Bosnie-Herzégovine|Bosnien und Herzegowina|Bósnia e Herzegovina|बोस्निया और हर्ज़ेगोविना|บอสเนียและเฮอร์เซโกวีนา|Bosnia và Herzegovina|Bosna-Hersek|Bosnia ed Erzegovina|Bosnia dan Herzegovina|بوسنی و هرزگوین|בוסניה והרצגובינה|Боснія і Герцеговина|Bośnia i Hercegowina|Bosnië en Herzegovina","BB":"巴巴多斯|巴貝多|Барбадос|بربادوس|バルバドス|바베이도스|Barbade|बारबाडोस|บาร์เบโดส|باربادوس|ברבדוס","BD":"孟加拉国|孟加拉|Бангладеш|بنغلاديش|バングラデシュ|방글라데시|Bangladés|Bangladesch|बांग्लादेश|บังกลาเทศ|Bangladeş|بنگلادش|בנגלדש|Bangladesz","BE":"比利时|比利時|Бельгия|بلجيكا|ベルギー|벨기에|Bélgica|Belgique|Belgien|बेल्जियम|เบลเยียม|Bỉ|Belçika|Belgio|Belgia|بلژیک|בלגיה|Бельгія|België","BF":"布基纳法索|布吉納法索|Буркина-Фасо|بوركينا فاسو|ブルキナファソ|부르키나파소|Burquina Faso|बुर्किना फ़ासो|บูร์กินาฟาโซ|بورکینافاسو|בורקינה פאסו|Буркіна-Фасо","BG":"保加利亚|保加利亞|Болгария|بلغاريا|ブルガリア|불가리아|Bulgarie|Bulgarien|Bulgária|बुल्गारिया|บัลแกเรีย|Bulgaristan|بلغارستان|בולגריה|Болгарія|Bułgaria|Bulgarije","BH":"巴林|Бахрейн|البحرين|バーレーン|바레인|Baréin|Bahreïn|Barein|बहरीन|บาห์เรน|Bahreyn|Bahrein|بحرین|בחריין|Bahrajn","BI":"布隆迪|蒲隆地|Бурунди|بوروندي|ブルンジ|부룬디|बुरुंडी|บุรุนดี|بوروندی|בורונדי|Бурунді","BJ":"贝宁|貝南|Бенин|بنين|ベナン|베냉|Benín|Bénin|बेनिन|เบนิน|بنین|בנין|Бенін","BL":"圣巴泰勒米|聖巴瑟米|Сен-Бартелеми|سان بارتليمي|サン・バルテルミー|생바르텔레미|San Bartolomé|Saint-Barthélemy|São Bartolomeu|सेंट बार्थेलेमी|เซนต์บาร์เธเลมี|Saint Barthelemy|Saint Barthélemy|سن بارتلمی|סנט ברתולומיאו|Сен-Бартелемі","BM":"百慕大|百慕達|Бермудские о-ва|برمودا|バミューダ|버뮤다|Bermudas|Bermudes|बरमूडा|เบอร์มิวดา|ברמודה|Бермудські Острови|Bermudy","BN":"文莱|汶萊|Бруней|بروناي|ブルネイ|브루나이|Brunéi|Brunei Darussalam|ब्रूनेई|บรูไน|برونئی|ברוניי","BO":"玻利维亚|玻利維亞|Боливия|بوليفيا|ボリビア|볼리비아|Bolivie|Bolivien|Bolívia|बोलीविया|โบลิเวีย|Bolivya|بولیوی|בוליביה|Болівія|Boliwia","BQ":"荷属加勒比区|荷蘭加勒比區|Бонэйр, Синт-Эстатиус и Саба|هولندا الكاريبية|オランダ領カリブ|네덜란드령 카리브|Caribe neerlandés|Pays-Bas caribéens|Karibische Niederlande|Países Baixos Caribenhos|कैरिबियन नीदरलैंड|เนเธอร์แลนด์แคริบเบียน|Ca-ri-bê Hà Lan|Karayip Hollandası|Caraibi Olandesi|Belanda Karibia|جزایر کارائیب هلند|האיים הקריביים ההולנדיים|Карибські Нідерланди|Niderlandy Karaibskie|Caribisch Nederland","BR":"巴西|Бразилия|البرازيل|ブラジル|브라질|Brasil|Brésil|Brasilien|ब्राज़ील|บราซิล|Brezilya|Brasile|برزیل|ברזיל|Бразилія|Brazylia|Brazilië","BS":"巴哈马|巴哈馬|Багамы|جزر البهاما|バハマ|바하마|बहामास|บาฮามาส|Bahamalar|Bahama|باهاما|איי בהאמה|Багамські Острови|Bahamy|Bahama’s","BT":"不丹|Бутан|بوتان|ブータン|부탄|Bután|Bhoutan|Butão|भूटान|ภูฏาน|Butan|בהוטן","BV":"布韦岛|布威島|о-в Буве|جزيرة بوفيه|ブーベ島|부베섬|Isla Bouvet|Île Bouvet|Bouvetinsel|Ilha Bouvet|बोवेत द्वीप|เกาะบูเว|Đảo Bouvet|Bouvet Adası|Isola Bouvet|Pulau Bouvet|جزیرهٔ بووه|האי בובה|Острів Буве|Wyspa Bouveta|Bouveteiland","BW":"博茨瓦纳|波札那|Ботсвана|بوتسوانا|ボツワナ|보츠와나|Botsuana|बोत्स्वाना|บอตสวานา|Botsvana|בוטסואנה","BY":"白俄罗斯|白俄羅斯|Беларусь|بيلاروس|ベラルーシ|벨라루스|Bielorrusia|Biélorussie|Bielorrússia|बेलारूस|เบลารุส|Bielorussia|بلاروس|בלארוס|Білорусь|Białoruś","BZ":"伯利兹|貝里斯|Белиз|بليز|ベリーズ|벨리즈|Belice|बेलीज़|เบลีซ|بلیز|בליז|Беліз","CA":"加拿大|Канада|كندا|カナダ|캐나다|Canadá|Kanada|कनाडा|แคนาดา|کانادا|קנדה","CC":"科科斯（基林）群岛|科克斯（基靈）群島|Кокосовые о-ва|جزر كوكوس (كيلينغ)|ココス(キーリング)諸島|코코스 제도|Islas Cocos|Îles Cocos|Kokosinseln|Ilhas Cocos (Keeling)|कोकोस (कीलिंग) द्वीपसमूह|หมู่เกาะโคโคส (คีลิง)|Quần đảo Cocos (Keeling)|Cocos (Keeling) Adaları|Isole Cocos (Keeling)|Kepulauan Cocos (Keeling)|جزایر کوکوس|איי קוקוס (קילינג)|Кокосові (Кілінг) Острови|Wyspy Kokosowe|Cocoseilanden","CD":"刚果（金）|剛果（金夏沙）|Конго - Киншаса|الكونغو - كينشاسا|コンゴ民主共和国(キンシャサ)|콩고-킨샤사|República Democrática del Congo|Congo-Kinshasa|Kongo-Kinshasa|कांगो - किंशासा|คองโก - กินชาซา|Kongo - Kinşasa|Kongo - Kinshasa|کنگو - کینشاسا|קונגו - קינשאסה|Конго – Кіншаса|Demokratyczna Republika Konga","CF":"中非共和国|中非共和國|Центрально-Африканская Республика|جمهورية أفريقيا الوسطى|中央アフリカ共和国|중앙 아프리카 공화국|República Centroafricana|République centrafricaine|Zentralafrikanische Republik|República Centro-Africana|मध्य अफ़्रीकी गणराज्य|สาธารณรัฐแอฟริกากลาง|Cộng hòa Trung Phi|Orta Afrika Cumhuriyeti|Repubblica Centrafricana|Republik Afrika Tengah|جمهوری افریقای مرکزی|הרפובליקה המרכז-אפריקאית|Центральноафриканська Республіка|Republika Środkowoafrykańska|Centraal-Afrikaanse Republiek","CG":"刚果（布）|剛果（布拉薩）|Конго - Браззавиль|الكونغو - برازافيل|コンゴ共和国(ブラザビル)|콩고-브라자빌|Congo|Congo-Brazzaville|Kongo-Brazzaville|República do Congo|कांगो – ब्राज़ाविल|คองโก - บราซซาวิล|Kongo - Brazavil|Kongo - Brazzaville|کنگو - برازویل|קונגו - ברזאויל|Конго – Браззавіль|Kongo","CH":"瑞士|Швейцария|سويسرا|スイス|스위스|Suiza|Suisse|Schweiz|Suíça|स्विट्ज़रलैंड|สวิตเซอร์แลนด์|Thụy Sĩ|İsviçre|Svizzera|Swiss|سوئیس|שווייץ|Швейцарія|Szwajcaria|Zwitserland","CI":"科特迪瓦|象牙海岸|Кот-д’Ивуар|ساحل العاج|コートジボワール|코트디부아르|Costa do Marfim|कोत दिवुआर|โกตดิวัวร์|Costa d’Avorio|ساحل عاج|חוף השנהב|Кот-дʼІвуар|Ivoorkust","CK":"库克群岛|庫克群島|о-ва Кука|جزر كوك|クック諸島|쿡 제도|Islas Cook|Îles Cook|Cookinseln|Ilhas Cook|कुक द्वीपसमूह|หมู่เกาะคุก|Quần đảo Cook|Cook Adaları|Isole Cook|Kepulauan Cook|جزایر کوک|איי קוק|Острови Кука|Wyspy Cooka|Cookeilanden","CL":"智利|Чили|تشيلي|チリ|칠레|Chili|चिली|ชิลี|Şili|Cile|شیلی|צ׳ילה|Чилі","CM":"喀麦隆|喀麥隆|Камерун|الكاميرون|カメルーン|카메룬|Camerún|Cameroun|Kamerun|Camarões|कैमरून|แคเมอรูน|Camerun|کامرون|קמרון|Kameroen","CN":"中国|中國|Китай|الصين|중국|Chine|चीन|จีน|Trung Quốc|Çin|Cina|Tiongkok|چین|סין|Chiny","CO":"哥伦比亚|哥倫比亞|Колумбия|كولومبيا|コロンビア|콜롬비아|Colombie|Kolumbien|Colômbia|कोलंबिया|โคลอมเบีย|Kolombiya|Kolombia|کلمبیا|קולומביה|Колумбія|Kolumbia","CP":"克利珀顿岛|克里派頓島|о-в Клиппертон|جزيرة كليبيرتون|クリッパートン島|클리퍼턴섬|Isla Clipperton|Île Clipperton|Clipperton-Insel|Ilha de Clipperton|क्लिपर्टन द्वीप|เกาะคลิปเปอร์ตัน|Đảo Clipperton|Clipperton Adası|Isola di Clipperton|Pulau Clipperton|جزایر کلیپرتون|האי קליפרטון|Острів Кліппертон|Wyspa Clippertona|Clipperton","CR":"哥斯达黎加|哥斯大黎加|Коста-Рика|كوستاريكا|コスタリカ|코스타리카|कोस्टारिका|คอสตาริกา|Kosta Rika|کاستاریکا|קוסטה ריקה|Kostaryka","CU":"古巴|Куба|كوبا|キューバ|쿠바|Kuba|क्यूबा|คิวบา|Küba|کوبا|קובה","CV":"佛得角|維德角|Кабо-Верде|الرأس الأخضر|カーボベルデ|카보베르데|Cabo Verde|Cap-Vert|केप वर्ड|เคปเวิร์ด|Capo Verde|Tanjung Verde|کیپ‌ورد|כף ורדה|Republika Zielonego Przylądka|Kaapverdië","CW":"库拉索|庫拉索|Кюрасао|كوراساو|キュラソー|퀴라소|Curazao|कुरासाओ|คูราเซา|کوراسائو|קוראסאו","CX":"圣诞岛|聖誕島|о-в Рождества|جزيرة كريسماس|クリスマス島|크리스마스섬|Isla de Navidad|Île Christmas|Weihnachtsinsel|Ilha Christmas|क्रिसमस द्वीप|เกาะคริสต์มาส|Đảo Giáng Sinh|Christmas Adası|Isola Christmas|Pulau Natal|جزیرهٔ کریسمس|אי חג המולד|Острів Різдва|Wyspa Bożego Narodzenia|Christmaseiland","CY":"塞浦路斯|賽普勒斯|Кипр|قبرص|キプロス|키프로스|Chipre|Chypre|Zypern|साइप्रस|ไซปรัส|Síp|Kıbrıs|Cipro|Siprus|قبرس|קפריסין|Кіпр|Cypr","CZ":"捷克|Чехия|التشيك|チェコ|체코|Chequia|Tchéquie|Tschechien|Tchéquia|चेकिया|เช็ก|Séc|Çekya|Cechia|Ceko|چک|צ׳כיה|Чехія|Czechy|Tsjechië","DE":"德国|德國|Германия|ألمانيا|ドイツ|독일|Alemania|Allemagne|Deutschland|Alemanha|जर्मनी|เยอรมนี|Đức|Almanya|Germania|Jerman|آلمان|גרמניה|Німеччина|Niemcy|Duitsland","DG":"迪戈加西亚岛|迪亞哥加西亞島|Диего-Гарсия|دييغو غارسيا|ディエゴガルシア島|디에고 가르시아|Diego García|डिएगो गार्सिया|ดิเอโกการ์เซีย|دیه‌گو گارسیا|דייגו גרסיה|Дієго-Гарсія","DJ":"吉布提|吉布地|Джибути|جيبوتي|ジブチ|지부티|Yibuti|Dschibuti|Djibuti|जिबूती|จิบูตี|Cibuti|Gibuti|Jibuti|جیبوتی|ג׳יבוטי|Джибуті|Dżibuti","DK":"丹麦|丹麥|Дания|الدانمرك|デンマーク|덴마크|Dinamarca|Danemark|Dänemark|डेनमार्क|เดนมาร์ก|Đan Mạch|Danimarka|Danimarca|دانمارک|דנמרק|Данія|Dania|Denemarken","DM":"多米尼克|Доминика|دومينيكا|ドミニカ国|도미니카|Dominique|डोमिनिका|โดมินิกา|Dominika|دومینیکا|דומיניקה|Домініка","DO":"多米尼加共和国|多明尼加共和國|Доминиканская Республика|جمهورية الدومينيكان|ドミニカ共和国|도미니카 공화국|República Dominicana|République dominicaine|Dominikanische Republik|डोमिनिकन गणराज्य|สาธารณรัฐโดมินิกัน|Cộng hòa Dominica|Dominik Cumhuriyeti|Repubblica Dominicana|Republik Dominika|جمهوری دومینیکن|הרפובליקה הדומיניקנית|Домініканська Республіка|Dominikana|Dominicaanse Republiek","DZ":"阿尔及利亚|阿爾及利亞|Алжир|الجزائر|アルジェリア|알제리|Argelia|Algérie|Algerien|Argélia|अल्जीरिया|แอลจีเรีย|Cezayir|Aljazair|الجزایر|אלג׳יריה|Algieria|Algerije","EA":"休达及梅利利亚|休達與梅利利亞|Сеута и Мелилья|سيوتا وميليلا|セウタ・メリリャ|세우타 및 멜리야|Ceuta y Melilla|Ceuta et Melilla|Ceuta und Melilla|Ceuta e Melilla|सेउटा और मेलिला|เซวตาและเมลียา|Ceuta và Melilla|Ceuta ve Melilla|Ceuta dan Melilla|سبته و ملیله|סאוטה ומלייה|Сеута і Мелілья|Ceuta i Melilla|Ceuta en Melilla","EC":"厄瓜多尔|厄瓜多|Эквадор|الإكوادور|エクアドル|에콰도르|Équateur|Equador|इक्वाडोर|เอกวาดอร์|Ekvador|Ekuador|اکوادور|אקוודור|Еквадор|Ekwador","EE":"爱沙尼亚|愛沙尼亞|Эстония|إستونيا|エストニア|에스토니아|Estonie|Estland|Estônia|एस्टोनिया|เอสโตเนีย|Estonya|استونی|אסטוניה|Естонія","EG":"埃及|Египет|مصر|エジプト|이집트|Egipto|Égypte|Ägypten|Egito|मिस्र|อียิปต์|Ai Cập|Mısır|Egitto|Mesir|מצרים|Єгипет|Egipt|Egypte","EH":"西撒哈拉|Западная Сахара|الصحراء الغربية|西サハラ|서사하라|Sáhara Occidental|Sahara occidental|Westsahara|Saara Ocidental|पश्चिमी सहारा|ซาฮาราตะวันตก|Tây Sahara|Batı Sahra|Sahara Occidentale|Sahara Barat|صحرای غربی|סהרה המערבית|Західна Сахара|Sahara Zachodnia|Westelijke Sahara","ER":"厄立特里亚|厄利垂亞|Эритрея|إريتريا|エリトリア|에리트리아|Érythrée|Eritreia|इरिट्रिया|เอริเทรีย|Eritre|اریتره|אריתריאה|Еритрея|Erytrea","ES":"西班牙|Испания|إسبانيا|スペイン|스페인|España|Espagne|Spanien|Espanha|स्पेन|สเปน|Tây Ban Nha|İspanya|Spagna|Spanyol|اسپانیا|ספרד|Іспанія|Hiszpania|Spanje","ET":"埃塞俄比亚|衣索比亞|Эфиопия|إثيوبيا|エチオピア|에티오피아|Etiopía|Éthiopie|Äthiopien|Etiópia|इथियोपिया|เอธิโอเปีย|Etiyopya|Etiopia|اتیوپی|אתיופיה|Ефіопія|Ethiopië","FI":"芬兰|芬蘭|Финляндия|فنلندا|フィンランド|핀란드|Finlandia|Finlande|Finnland|Finlândia|फ़िनलैंड|ฟินแลนด์|Phần Lan|Finlandiya|فنلاند|פינלנד|Фінляндія","FJ":"斐济|斐濟|Фиджи|فيجي|フィジー|피지|Fiyi|Fidji|Fidschi|फ़िजी|ฟิจิ|Figi|فیجی|פיג׳י|Фіджі|Fidżi","FK":"福克兰群岛|福克蘭群島|Фолклендские о-ва|جزر فوكلاند|フォークランド諸島|포클랜드 제도|Islas Malvinas|Îles Malouines|Falklandinseln|Ilhas Malvinas|फ़ॉकलैंड द्वीपसमूह|หมู่เกาะฟอล์กแลนด์|Quần đảo Falkland|Falkland Adaları|Isole Falkland|Kepulauan Falkland|جزایر فالکلند|איי פוקלנד|Фолклендські Острови|Falklandy|Falklandeilanden","FM":"密克罗尼西亚|密克羅尼西亞|Федеративные Штаты Микронезии|ميكرونيزيا|ミクロネシア連邦|미크로네시아|Micronésie|Mikronesien|Micronésia|माइक्रोनेशिया|ไมโครนีเซีย|Mikronezya|Mikronesia|میکرونزی|מיקרונזיה|Мікронезія|Mikronezja","FO":"法罗群岛|法羅群島|Фарерские о-ва|جزر فارو|フェロー諸島|페로 제도|Islas Feroe|Îles Féroé|Färöer|Ilhas Faroé|फ़ेरो द्वीपसमूह|หมู่เกาะแฟโร|Quần đảo Faroe|Faroe Adaları|Isole Fær Øer|Kepulauan Faroe|جزایر فارو|איי פארו|Фарерські Острови|Wyspy Owcze|Faeröer","FR":"法国|法國|Франция|فرنسا|フランス|프랑스|Francia|Frankreich|França|फ़्रांस|ฝรั่งเศส|Pháp|Fransa|Prancis|فرانسه|צרפת|Франція|Francja|Frankrijk","GA":"加蓬|加彭|Габон|الغابون|ガボン|가봉|Gabón|Gabun|Gabão|गैबॉन|กาบอง|گابن|גבון","GB":"英国|英國|Великобритания|المملكة المتحدة|イギリス|영국|Reino Unido|Royaume-Uni|Vereinigtes Königreich|यूनाइटेड किंगडम|สหราชอาณาจักร|Vương quốc Anh|Birleşik Krallık|Regno Unito|Inggris Raya|بریتانیا|בריטניה|Велика Британія|Wielka Brytania|Verenigd Koninkrijk","GD":"格林纳达|格瑞那達|Гренада|غرينادا|グレナダ|그레나다|Granada|Grenade|ग्रेनाडा|เกรเนดา|گرنادا|גרנדה","GE":"格鲁吉亚|喬治亞|Грузия|جورجيا|ジョージア|조지아|Géorgie|Georgien|Geórgia|जॉर्जिया|จอร์เจีย|Gürcistan|گرجستان|גאורגיה|Грузія|Gruzja|Georgië","GF":"法属圭亚那|法屬圭亞那|Французская Гвиана|غويانا الفرنسية|仏領ギアナ|프랑스령 기아나|Guayana Francesa|Guyane française|Französisch-Guayana|Guiana Francesa|फ़्रेंच गुयाना|เฟรนช์เกียนา|Guiana thuộc Pháp|Fransız Guyanası|Guyana Francese|Guyana Prancis|گویان فرانسه|גיאנה הצרפתית|Французька Гвіана|Gujana Francuska|Frans-Guyana","GG":"根西岛|根息|Гернси|غيرنزي|ガーンジー|건지|Guernesey|गर्नसी|เกิร์นซีย์|گرنزی|גרנזי|Гернсі","GH":"加纳|迦納|Гана|غانا|ガーナ|가나|Gana|घाना|กานา|غنا|גאנה","GI":"直布罗陀|直布羅陀|Гибралтар|جبل طارق|ジブラルタル|지브롤터|जिब्राल्टर|ยิบรอลตาร์|Cebelitarık|Gibilterra|جبل‌الطارق|גיברלטר|Гібралтар","GL":"格陵兰|格陵蘭|Гренландия|غرينلاند|グリーンランド|그린란드|Groenlandia|Groenland|Grönland|Groenlândia|ग्रीनलैंड|กรีนแลนด์|گرینلند|גרינלנד|Гренландія|Grenlandia","GM":"冈比亚|甘比亞|Гамбия|غامبيا|ガンビア|감비아|Gambie|Gâmbia|गाम्बिया|แกมเบีย|Gambiya|گامبیا|גמביה|Гамбія","GN":"几内亚|幾內亞|Гвинея|غينيا|ギニア|기니|Guinée|Guiné|गिनी|กินี|Gine|گینه|גינאה|Гвінея|Gwinea|Guinee","GP":"瓜德罗普|瓜地洛普|Гваделупа|غوادلوب|グアドループ|과들루프|Guadalupe|ग्वाडेलूप|กวาเดอลูป|Guadalupa|گوادلوپ|גוואדלופ|Gwadelupa","GQ":"赤道几内亚|赤道幾內亞|Экваториальная Гвинея|غينيا الاستوائية|赤道ギニア|적도 기니|Guinea Ecuatorial|Guinée équatoriale|Äquatorialguinea|Guiné Equatorial|इक्वेटोरियल गिनी|อิเควทอเรียลกินี|Guinea Xích Đạo|Ekvator Ginesi|Guinea Equatoriale|Guinea Ekuatorial|گینهٔ استوایی|גינאה המשוונית|Екваторіальна Гвінея|Gwinea Równikowa|Equatoriaal-Guinea","GR":"希腊|希臘|Греция|اليونان|ギリシャ|그리스|Grecia|Grèce|Griechenland|Grécia|यूनान|กรีซ|Hy Lạp|Yunanistan|Yunani|یونان|יוון|Греція|Grecja|Griekenland","GS":"南乔治亚和南桑威奇群岛|南喬治亞與南三明治群島|Южная Георгия и Южные Сандвичевы о-ва|جورجيا الجنوبية وجزر ساندويتش الجنوبية|サウスジョージア・サウスサンドウィッチ諸島|사우스조지아 사우스샌드위치 제도|Islas Georgia del Sur y Sandwich del Sur|Géorgie du Sud-et-les Îles Sandwich du Sud|Südgeorgien und die Südlichen Sandwichinseln|Ilhas Geórgia do Sul e Sandwich do Sul|दक्षिण जॉर्जिया और दक्षिण सैंडविच द्वीपसमूह|เกาะเซาท์จอร์เจียและหมู่เกาะเซาท์แซนด์วิช|Nam Georgia & Quần đảo Nam Sandwich|Güney Georgia ve Güney Sandwich Adaları|Georgia del Sud e Sandwich Australi|Georgia Selatan & Kep. Sandwich Selatan|جورجیای جنوبی و جزایر ساندویچ جنوبی|ג׳ורג׳יה הדרומית ואיי סנדוויץ׳ הדרומיים|Південна Джорджія та Південні Сандвічеві Острови|Georgia Południowa i Sandwich Południowy|Zuid-Georgia en Zuidelijke Sandwicheilanden","GT":"危地马拉|瓜地馬拉|Гватемала|غواتيمالا|グアテマラ|과테말라|ग्वाटेमाला|กัวเตมาลา|گواتمالا|גואטמלה|Gwatemala","GU":"关岛|關島|Гуам|غوام|グアム|괌|गुआम|กวม|گوام|גואם","GW":"几内亚比绍|幾內亞比索|Гвинея-Бисау|غينيا بيساو|ギニアビサウ|기니비사우|Guinea-Bisáu|Guinée-Bissau|Guiné-Bissau|गिनी-बिसाउ|กินี-บิสเซา|Gine-Bissau|گینهٔ بیسائو|גינאה-ביסאו|Гвінея-Бісау|Gwinea Bissau|Guinee-Bissau","GY":"圭亚那|蓋亞那|Гайана|غيانا|ガイアナ|가이아나|Guiana|गुयाना|กายอานา|گویان|גיאנה|Гаяна|Gujana","HK":"中国香港特别行政区|中國香港特別行政區|Гонконг (САР)|هونغ كونغ الصينية (منطقة إدارية خاصة)|中華人民共和国香港特別行政区|홍콩(중국 특별행정구)|RAE de Hong Kong (China)|R.A.S. chinoise de Hong Kong|Sonderverwaltungsregion Hongkong|Hong Kong, RAE da China|हाँग काँग (चीन विशेष प्रशासनिक क्षेत्र)|เขตปกครองพิเศษฮ่องกงแห่งสาธารณรัฐประชาชนจีน|Đặc khu Hành chính Hồng Kông, Trung Quốc|Çin Hong Kong ÖİB|RAS di Hong Kong|Hong Kong DAK Tiongkok|هنگ‌کنگ، منطقهٔ ویژهٔ اداری چین|הונג קונג (אזור מנהלי מיוחד של סין)|Гонконг, ОАР Китаю|SRA Hongkong (Chiny)|Hongkong SAR van China|中国香港|香港","HM":"赫德岛和麦克唐纳群岛|赫德島及麥唐納群島|о-ва Херд и Макдональд|جزيرة هيرد وجزر ماكدونالد|ハード島・マクドナルド諸島|허드 맥도널드 제도|Islas Heard y McDonald|Îles Heard-et-MacDonald|Heard und McDonaldinseln|Ilhas Heard e McDonald|हर्ड द्वीप और मैकडोनॉल्ड द्वीपसमूह|เกาะเฮิร์ดและหมู่เกาะแมกดอนัลด์|Quần đảo Heard và McDonald|Heard Adası ve McDonald Adaları|Isole Heard e McDonald|Pulau Heard dan Kepulauan McDonald|هرد و جزایر مک‌دونالد|איי הרד ומקדונלד|Острови Герд і Макдоналд|Wyspy Heard i McDonalda|Heard en McDonaldeilanden","HN":"洪都拉斯|宏都拉斯|Гондурас|هندوراس|ホンジュラス|온두라스|होंडूरास|ฮอนดูรัส|הונדורס","HR":"克罗地亚|克羅埃西亞|Хорватия|كرواتيا|クロアチア|크로아티아|Croacia|Croatie|Kroatien|Croácia|क्रोएशिया|โครเอเชีย|Hırvatistan|Croazia|Kroasia|کرواسی|קרואטיה|Хорватія|Chorwacja|Kroatië","HT":"海地|Гаити|هايتي|ハイチ|아이티|Haití|Haïti|हैती|เฮติ|هائیتی|האיטי|Гаїті","HU":"匈牙利|Венгрия|هنغاريا|ハンガリー|헝가리|Hungría|Hongrie|Ungarn|Hungria|हंगरी|ฮังการี|Macaristan|Ungheria|Hungaria|مجارستان|הונגריה|Угорщина|Węgry|Hongarije","IC":"加纳利群岛|加那利群島|Канарские о-ва|جزر الكناري|カナリア諸島|카나리아 제도|Canarias|Îles Canaries|Kanarische Inseln|Ilhas Canárias|कैनेरी द्वीपसमूह|หมู่เกาะคานารี|Quần đảo Canary|Kanarya Adaları|Isole Canarie|Kepulauan Canaria|جزایر قناری|האיים הקנריים|Канарські Острови|Wyspy Kanaryjskie|Canarische Eilanden","ID":"印度尼西亚|印尼|Индонезия|إندونيسيا|インドネシア|인도네시아|Indonésie|Indonesien|Indonésia|इंडोनेशिया|อินโดนีเซีย|Endonezya|اندونزی|אינדונזיה|Індонезія|Indonezja|Indonesië","IE":"爱尔兰|愛爾蘭|Ирландия|أيرلندا|アイルランド|아일랜드|Irlanda|Irlande|Irland|आयरलैंड|ไอร์แลนด์|İrlanda|Irlandia|ایرلند|אירלנד|Ірландія|Ierland","IL":"以色列|Израиль|إسرائيل|イスラエル|이스라엘|Israël|इज़राइल|อิสราเอล|İsrail|Israele|اسرائیل|ישראל|Ізраїль|Izrael","IM":"马恩岛|曼島|о-в Мэн|جزيرة مان|マン島|맨섬|Isla de Man|Île de Man|Ilha de Man|आइल ऑफ़ मैन|เกาะแมน|Đảo Man|Man Adası|Isola di Man|Pulau Man|جزیرهٔ من|האי מאן|Острів Мен|Wyspa Man","IN":"印度|Индия|الهند|インド|인도|Inde|Indien|Índia|भारत|อินเดีย|Ấn Độ|Hindistan|هند|הודו|Індія|Indie","IO":"英属印度洋领地|英屬印度洋領地|Британская территория в Индийском океане|الإقليم البريطاني في المحيط الهندي|英領インド洋地域|영국령 인도양 지역|Territorio Británico del Océano Índico|Territoire britannique de l’océan Indien|Britisches Territorium im Indischen Ozean|Território Britânico do Oceano Índico|ब्रिटिश हिंद महासागरीय क्षेत्र|บริติชอินเดียนโอเชียนเทร์ริทอรี|Lãnh thổ Ấn Độ Dương thuộc Anh|Britanya Hint Okyanusu Toprakları|Territorio Britannico dell’Oceano Indiano|Wilayah Inggris di Samudra Hindia|قلمرو بریتانیا در اقیانوس هند|הטריטוריה הבריטית באוקיינוס ההודי|Британська територія в Індійському океані|Brytyjskie Terytorium Oceanu Indyjskiego|Brits Indische Oceaanterritorium","IQ":"伊拉克|Ирак|العراق|イラク|이라크|Irak|Iraque|इराक|อิรัก|عراق|עיראק|Ірак","IR":"伊朗|Иран|إيران|イラン|이란|Irán|Irã|ईरान|อิหร่าน|İran|ایران|איראן|Іран","IS":"冰岛|冰島|Исландия|آيسلندا|アイスランド|아이슬란드|Islandia|Islande|Island|Islândia|आइसलैंड|ไอซ์แลนด์|İzlanda|Islanda|ایسلند|איסלנד|Ісландія|IJsland","IT":"意大利|義大利|Италия|إيطاليا|イタリア|이탈리아|Italia|Italie|Italien|Itália|इटली|อิตาลี|İtalya|ایتالیا|איטליה|Італія|Włochy|Italië","JE":"泽西岛|澤西島|Джерси|جيرسي|ジャージー|저지|जर्सी|เจอร์ซีย์|جرزی|ג׳רזי|Джерсі","JM":"牙买加|牙買加|Ямайка|جامايكا|ジャマイカ|자메이카|Jamaïque|Jamaika|जमैका|จาเมกา|Giamaica|جامائیکا|ג׳מייקה|Jamajka","JO":"约旦|約旦|Иордания|الأردن|ヨルダン|요르단|Jordania|Jordanie|Jordanien|Jordânia|जॉर्डन|จอร์แดน|Ürdün|Giordania|Yordania|اردن|ירדן|Йорданія|Jordanië","JP":"日本|Япония|اليابان|일본|Japón|Japon|Japão|जापान|ญี่ปุ่น|Nhật Bản|Japonya|Giappone|Jepang|ژاپن|יפן|Японія|Japonia","KE":"肯尼亚|肯亞|Кения|كينيا|ケニア|케냐|Kenia|Quênia|केन्या|เคนยา|کنیا|קניה|Кенія","KG":"吉尔吉斯斯坦|吉爾吉斯|Киргизия|قيرغيزستان|キルギス|키르기스스탄|Kirguistán|Kirghizstan|Kirgisistan|Quirguistão|किर्गिज़स्तान|คีร์กีซสถาน|Kırgızistan|Kirghizistan|Kirgizstan|قرقیزستان|קירגיזסטן|Киргизстан|Kirgistan|Kirgizië","KH":"柬埔寨|Камбоджа|كمبوديا|カンボジア|캄보디아|Camboya|Cambodge|Kambodscha|Camboja|कंबोडिया|กัมพูชา|Campuchia|Kamboçya|Cambogia|Kamboja|کامبوج|קמבודיה|Kambodża|Cambodja","KI":"基里巴斯|吉里巴斯|Кирибати|كيريباتي|キリバス|키리바시|Quiribati|किरिबाती|คิริบาส|کیریباتی|קיריבאטי|Кірибаті","KM":"科摩罗|葛摩|Коморы|جزر القمر|コモロ|코모로|Comoras|Comores|Komoren|कोमोरोस|คอโมโรส|Komorlar|Comore|Komoro|کومور|קומורו|Комори|Komory|Comoren","KN":"圣基茨和尼维斯|聖克里斯多福及尼維斯|Сент-Китс и Невис|سانت كيتس ونيفيس|セントクリストファー・ネーヴィス|세인트키츠 네비스|San Cristóbal y Nieves|Saint-Christophe-et-Niévès|St. Kitts und Nevis|São Cristóvão e Névis|सेंट किट्स और नेविस|เซนต์คิตส์และเนวิส|St. Kitts và Nevis|Saint Kitts ve Nevis|Saint Kitts e Nevis|Saint Kitts dan Nevis|سنت کیتس و نویس|סנט קיטס ונוויס|Сент-Кітс і Невіс|Saint Kitts i Nevis|Saint Kitts en Nevis","KP":"朝鲜|北韓|КНДР|كوريا الشمالية|北朝鮮|북한|Corea del Norte|Corée du Nord|Nordkorea|Coreia do Norte|उत्तर कोरिया|เกาหลีเหนือ|Triều Tiên|Kuzey Kore|Corea del Nord|Korea Utara|کرهٔ شمالی|קוריאה הצפונית|Північна Корея|Korea Północna|Noord-Korea","KR":"韩国|南韓|Республика Корея|كوريا الجنوبية|韓国|대한민국|Corea del Sur|Corée du Sud|Südkorea|Coreia do Sul|दक्षिण कोरिया|เกาหลีใต้|Hàn Quốc|Güney Kore|Corea del Sud|Korea Selatan|کرهٔ جنوبی|קוריאה הדרומית|Південна Корея|Korea Południowa|Zuid-Korea","KW":"科威特|Кувейт|الكويت|クウェート|쿠웨이트|Koweït|कुवैत|คูเวต|Kuveyt|کویت|כווית|Kuwejt|Koeweit","KY":"开曼群岛|開曼群島|о-ва Кайман|جزر كايمان|ケイマン諸島|케이맨 제도|Islas Caimán|Îles Caïmans|Kaimaninseln|Ilhas Cayman|कैमेन द्वीपसमूह|หมู่เกาะเคย์แมน|Quần đảo Cayman|Cayman Adaları|Isole Cayman|Kepulauan Cayman|جزایر کِیمن|איי קיימן|Кайманові Острови|Kajmany|Kaaimaneilanden","KZ":"哈萨克斯坦|哈薩克|Казахстан|كازاخستان|カザフスタン|카자흐스탄|Kazajistán|Kasachstan|Cazaquistão|कज़ाखस्तान|คาซัคสถาน|Kazakistan|قزاقستان|קזחסטן|Kazachstan","LA":"老挝|寮國|Лаос|لاوس|ラオス|라오스|लाओस|ลาว|Lào|لائوس|לאוס","LB":"黎巴嫩|Ливан|لبنان|レバノン|레바논|Líbano|Liban|Libanon|लेबनान|เลบานอน|Li-băng|Lübnan|Libano|לבנון|Ліван","LC":"圣卢西亚|聖露西亞|Сент-Люсия|سانت لوسيا|セントルシア|세인트루시아|Santa Lucía|Sainte-Lucie|Santa Lúcia|सेंट लूसिया|เซนต์ลูเซีย|Saint Lucia|سنت لوسیا|סנט לוסיה|Сент-Люсія","LI":"列支敦士登|列支敦斯登|Лихтенштейн|ليختنشتاين|リヒテンシュタイン|리히텐슈타인|लिचेंस्टीन|ลิกเตนสไตน์|لیختن‌اشتاین|ליכטנשטיין|Ліхтенштейн","LK":"斯里兰卡|斯里蘭卡|Шри-Ланка|سريلانكا|スリランカ|스리랑카|श्रीलंका|ศรีลังกา|سری‌لانکا|סרי לנקה|Шрі-Ланка","LR":"利比里亚|賴比瑞亞|Либерия|ليبيريا|リベリア|라이베리아|Libéria|लाइबेरिया|ไลบีเรีย|Liberya|لیبریا|ליבריה|Ліберія","LS":"莱索托|賴索托|Лесото|ليسوتو|レソト|레소토|Lesoto|लेसोथो|เลโซโท|لسوتو|לסוטו","LT":"立陶宛|Литва|ليتوانيا|リトアニア|리투아니아|Lituania|Lituanie|Litauen|Lituânia|लिथुआनिया|ลิทัวเนีย|Litva|Litvanya|لیتوانی|ליטא|Litwa|Litouwen","LU":"卢森堡|盧森堡|Люксембург|لوكسمبورغ|ルクセンブルク|룩셈부르크|Luxemburgo|Luxemburg|लग्ज़मबर्ग|ลักเซมเบิร์ก|Lüksemburg|Lussemburgo|Luksemburg|لوکزامبورگ|לוקסמבורג","LV":"拉脱维亚|拉脫維亞|Латвия|لاتفيا|ラトビア|라트비아|Letonia|Lettonie|Lettland|Letônia|लातविया|ลัตเวีย|Letonya|Lettonia|لتونی|לטביה|Латвія|Łotwa|Letland","LY":"利比亚|利比亞|Ливия|ليبيا|リビア|리비아|Libia|Libye|Libyen|Líbia|लीबिया|ลิเบีย|لیبی|לוב|Лівія|Libië","MA":"摩洛哥|Марокко|المغرب|モロッコ|모로코|Marruecos|Maroc|Marokko|Marrocos|मोरक्को|โมร็อกโก|Ma-rốc|Fas|Marocco|Maroko|مراکش|מרוקו","MC":"摩纳哥|摩納哥|Монако|موناكو|モナコ|모나코|Mónaco|Mônaco|मोनाको|โมนาโก|Monako|موناکو|מונקו","MD":"摩尔多瓦|摩爾多瓦|Молдова|مولدوفا|モルドバ|몰도바|Moldavia|Moldavie|Republik Moldau|Moldávia|मॉल्डोवा|มอลโดวา|مولداوی|מולדובה|Mołdawia|Moldavië","ME":"黑山|蒙特內哥羅|Черногория|الجبل الأسود|モンテネグロ|몬테네그로|Monténégro|मोंटेनेग्रो|มอนเตเนโกร|Karadağ|مونته‌نگرو|מונטנגרו|Чорногорія|Czarnogóra","MF":"法属圣马丁|法屬聖馬丁|Сен-Мартен|سان مارتن|サン・マルタン|생마르탱|San Martín|Saint-Martin|São Martinho|सेंट मार्टिन|เซนต์มาร์ติน|Saint Martin|سنت مارتین|סן מרטן","MG":"马达加斯加|馬達加斯加|Мадагаскар|مدغشقر|マダガスカル|마다가스카르|Madagaskar|मेडागास्कर|มาดากัสการ์|ماداگاسکار|מדגסקר","MH":"马绍尔群岛|馬紹爾群島|Маршалловы о-ва|جزر مارشال|マーシャル諸島|마셜 제도|Islas Marshall|Îles Marshall|Marshallinseln|Ilhas Marshall|मार्शल द्वीपसमूह|หมู่เกาะมาร์แชลล์|Quần đảo Marshall|Marshall Adaları|Isole Marshall|Kepulauan Marshall|جزایر مارشال|איי מרשל|Маршаллові Острови|Wyspy Marshalla|Marshalleilanden","MK":"北马其顿|北馬其頓|Северная Македония|مقدونيا الشمالية|北マケドニア|북마케도니아|Macedonia del Norte|Macédoine du Nord|Nordmazedonien|Macedônia do Norte|उत्तरी मकदूनिया|มาซิโดเนียเหนือ|Bắc Macedonia|Kuzey Makedonya|Macedonia del Nord|Makedonia Utara|مقدونیهٔ شمالی|מקדוניה הצפונית|Північна Македонія|Macedonia Północna|Noord-Macedonië","ML":"马里|馬利|Мали|مالي|マリ|말리|माली|มาลี|مالی|מאלי|Малі","MM":"缅甸|緬甸|Мьянма (Бирма)|ميانمار (بورما)|ミャンマー (ビルマ)|미얀마|Myanmar (Birmania)|Myanmar (Birmanie)|Myanmar|Mianmar (Birmânia)|म्यांमार (बर्मा)|เมียนมา (พม่า)|Myanmar (Miến Điện)|میانمار (برمه)|מיאנמר (בורמה)|Мʼянма (Бірма)|Mjanma (Birma)|Myanmar (Birma)","MN":"蒙古|Монголия|منغوليا|モンゴル|몽골|Mongolie|Mongolei|Mongólia|मंगोलिया|มองโกเลีย|Mông Cổ|Moğolistan|مغولستان|מונגוליה|Монголія|Mongolië","MO":"中国澳门特别行政区|中國澳門特別行政區|Макао (САР)|منطقة ماكاو الإدارية الخاصة|中華人民共和国マカオ特別行政区|마카오(중국 특별행정구)|RAE de Macao (China)|R.A.S. chinoise de Macao|Sonderverwaltungsregion Macau|Macau, RAE da China|मकाऊ (विशेष प्रशासनिक क्षेत्र चीन)|เขตปกครองพิเศษมาเก๊าแห่งสาธารณรัฐประชาชนจีน|Đặc khu Hành chính Macao, Trung Quốc|Çin Makao ÖİB|RAS di Macao|Makau DAK Tiongkok|ماکائو، منطقهٔ ویژهٔ اداری چین|מקאו (אזור מנהלי מיוחד של סין)|Макао, ОАР Китаю|SRA Makau (Chiny)|Macau SAR van China|中国澳门|澳门","MP":"北马里亚纳群岛|北馬利安納群島|Северные Марианские о-ва|جزر ماريانا الشمالية|北マリアナ諸島|북마리아나제도|Islas Marianas del Norte|Îles Mariannes du Nord|Nördliche Marianen|Ilhas Marianas do Norte|उत्तरी मारियाना द्वीपसमूह|หมู่เกาะนอร์เทิร์นมาเรียนา|Quần đảo Bắc Mariana|Kuzey Mariana Adaları|Isole Marianne Settentrionali|Kepulauan Mariana Utara|جزایر ماریانای شمالی|איי מריאנה הצפוניים|Північні Маріанські Острови|Mariany Północne|Noordelijke Marianen","MQ":"马提尼克|馬丁尼克|Мартиника|جزر المارتينيك|マルティニーク|마르티니크|Martinica|मार्टीनिक|มาร์ตินีก|Martinik|مارتینیک|מרטיניק|Мартиніка|Martynika","MR":"毛里塔尼亚|茅利塔尼亞|Мавритания|موريتانيا|モーリタニア|모리타니|Mauritanie|Mauretanien|Mauritânia|मॉरिटानिया|มอริเตเนีย|Moritanya|موریتانی|מאוריטניה|Мавританія|Mauretania|Mauritanië","MS":"蒙特塞拉特|蒙哲臘|Монтсеррат|مونتسرات|モントセラト|몬트세라트|मोंटसेरात|มอนต์เซอร์รัต|مونت‌سرات|מונסראט","MT":"马耳他|馬爾他|Мальта|مالطا|マルタ|몰타|Malte|माल्टा|มอลตา|مالت|מלטה","MU":"毛里求斯|模里西斯|Маврикий|موريشيوس|モーリシャス|모리셔스|Mauricio|Maurice|Maurício|मॉरीशस|มอริเชียส|موریس|מאוריציוס|Маврикій","MV":"马尔代夫|馬爾地夫|Мальдивы|جزر المالديف|モルディブ|몰디브|Maldivas|Malediven|मालदीव|มัลดีฟส์|Maldivler|Maldive|Maladewa|مالدیو|האיים המלדיביים|Мальдіви|Malediwy|Maldiven","MW":"马拉维|馬拉威|Малави|ملاوي|マラウイ|말라위|Malaui|मलावी|มาลาวี|Malavi|مالاوی|מלאווי|Малаві","MX":"墨西哥|Мексика|المكسيك|メキシコ|멕시코|México|Mexique|Mexiko|मैक्सिको|เม็กซิโก|Meksika|Messico|Meksiko|مکزیک|מקסיקו|Meksyk","MY":"马来西亚|馬來西亞|Малайзия|ماليزيا|マレーシア|말레이시아|Malasia|Malaisie|Malásia|मलेशिया|มาเลเซีย|Malezya|مالزی|מלזיה|Малайзія|Malezja|Maleisië","MZ":"莫桑比克|莫三比克|Мозамбик|موزمبيق|モザンビーク|모잠비크|Mosambik|Moçambique|मोज़ांबिक|โมซัมบิก|Mozambik|Mozambico|موزامبیک|מוזמביק|Мозамбік","NA":"纳米比亚|納米比亞|Намибия|ناميبيا|ナミビア|나미비아|Namibie|Namíbia|नामीबिया|นามิเบีย|Namibya|نامیبیا|נמיביה|Намібія|Namibië","NC":"新喀里多尼亚|新喀里多尼亞|Новая Каледония|كاليدونيا الجديدة|ニューカレドニア|뉴칼레도니아|Nueva Caledonia|Nouvelle-Calédonie|Neukaledonien|Nova Caledônia|न्यू कैलेडोनिया|นิวแคลิโดเนีย|Yeni Kaledonya|Nuova Caledonia|Kaledonia Baru|کالدونیای جدید|קלדוניה החדשה|Нова Каледонія|Nowa Kaledonia|Nieuw-Caledonië","NE":"尼日尔|尼日|Нигер|النيجر|ニジェール|니제르|Níger|नाइजर|ไนเจอร์|Nijer|نیجر|ניז׳ר|Нігер","NF":"诺福克岛|諾福克島|о-в Норфолк|جزيرة نورفولك|ノーフォーク島|노퍽섬|Isla Norfolk|Île Norfolk|Norfolkinsel|Ilha Norfolk|नॉरफ़ॉक द्वीप|เกาะนอร์ฟอล์ก|Đảo Norfolk|Norfolk Adası|Isola Norfolk|Kepulauan Norfolk|جزیرهٔ نورفولک|האי נורפוק|Острів Норфолк|Norfolk","NG":"尼日利亚|奈及利亞|Нигерия|نيجيريا|ナイジェリア|나이지리아|Nigéria|नाइजीरिया|ไนจีเรีย|Nijerya|نیجریه|ניגריה|Нігерія","NI":"尼加拉瓜|Никарагуа|نيكاراغوا|ニカラグア|니카라과|Nicarágua|निकारागुआ|นิการากัว|Nikaragua|نیکاراگوئه|ניקרגואה|Нікарагуа","NL":"荷兰|荷蘭|Нидерланды|هولندا|オランダ|네덜란드|Países Bajos|Pays-Bas|Niederlande|Países Baixos|नीदरलैंड|เนเธอร์แลนด์|Hà Lan|Hollanda|Paesi Bassi|Belanda|هلند|הולנד|Нідерланди|Holandia|Nederland","NO":"挪威|Норвегия|النرويج|ノルウェー|노르웨이|Noruega|Norvège|Norwegen|नॉर्वे|นอร์เวย์|Na Uy|Norveç|Norvegia|Norwegia|نروژ|נורווגיה|Норвегія|Noorwegen","NP":"尼泊尔|尼泊爾|Непал|نيبال|ネパール|네팔|Népal|नेपाल|เนปาล|نپال|נפאל","NR":"瑙鲁|諾魯|Науру|ناورو|ナウル|나우루|नाउरु|นาอูรู|نائورو|נאורו","NU":"纽埃|紐埃島|Ниуэ|نيوي|ニウエ|니우에|नीयू|นีอูเอ|نیوئه|ניווה|Ніуе","NZ":"新西兰|紐西蘭|Новая Зеландия|نيوزيلندا|ニュージーランド|뉴질랜드|Nueva Zelanda|Nouvelle-Zélande|Neuseeland|Nova Zelândia|न्यूज़ीलैंड|นิวซีแลนด์|Yeni Zelanda|Nuova Zelanda|Selandia Baru|نیوزیلند|ניו זילנד|Нова Зеландія|Nowa Zelandia|Nieuw-Zeeland","OM":"阿曼|Оман|عُمان|オマーン|오만|Omán|Omã|ओमान|โอมาน|Umman|عمان|עומאן","PA":"巴拿马|巴拿馬|Панама|بنما|パナマ|파나마|Panamá|पनामा|ปานามา|پاناما|פנמה","PE":"秘鲁|秘魯|Перу|بيرو|ペルー|페루|Perú|Pérou|पेरू|เปรู|Perù|پرو|פרו","PF":"法属波利尼西亚|法屬玻里尼西亞|Французская Полинезия|بولينيزيا الفرنسية|仏領ポリネシア|프랑스령 폴리네시아|Polinesia Francesa|Polynésie française|Französisch-Polynesien|Polinésia Francesa|फ़्रेंच पोलिनेशिया|เฟรนช์โปลินีเซีย|Polynesia thuộc Pháp|Fransız Polinezyası|Polinesia Francese|Polinesia Prancis|پلی‌نزی فرانسه|פולינזיה הצרפתית|Французька Полінезія|Polinezja Francuska|Frans-Polynesië","PG":"巴布亚新几内亚|巴布亞紐幾內亞|Папуа — Новая Гвинея|بابوا غينيا الجديدة|パプアニューギニア|파푸아뉴기니|Papúa Nueva Guinea|Papouasie-Nouvelle-Guinée|Papua-Neuguinea|Papua-Nova Guiné|पापुआ न्यू गिनी|ปาปัวนิวกินี|Papua Yeni Gine|Papua Nuova Guinea|Papua Nugini|پاپوا گینهٔ نو|פפואה גינאה החדשה|Папуа-Нова Гвінея|Papua-Nowa Gwinea|Papoea-Nieuw-Guinea","PH":"菲律宾|菲律賓|Филиппины|الفلبين|フィリピン|필리핀|Filipinas|Philippinen|फ़िलिपींस|ฟิลิปปินส์|Filipinler|Filippine|Filipina|فیلیپین|הפיליפינים|Філіппіни|Filipiny|Filipijnen","PK":"巴基斯坦|Пакистан|باكستان|パキスタン|파키스탄|Pakistán|Paquistão|पाकिस्तान|ปากีสถาน|پاکستان|פקיסטן","PL":"波兰|波蘭|Польша|بولندا|ポーランド|폴란드|Polonia|Pologne|Polen|Polônia|पोलैंड|โปแลนด์|Ba Lan|Polonya|Polandia|لهستان|פולין|Польща|Polska","PM":"圣皮埃尔和密克隆群岛|聖皮埃與密克隆群島|Сен-Пьер и Микелон|سان بيير ومكويلون|サンピエール島・ミクロン島|생피에르 미클롱|San Pedro y Miquelón|Saint-Pierre-et-Miquelon|St. Pierre und Miquelon|São Pedro e Miquelão|सेंट पिएरे और मिक्वेलान|แซงปีแยร์และมีเกอลง|Saint Pierre và Miquelon|Saint Pierre ve Miquelon|Saint-Pierre e Miquelon|Saint Pierre dan Miquelon|سن پیر و میکلن|סנט פייר ומיקלון|Сен-Пʼєр і Мікелон|Saint-Pierre i Miquelon|Saint-Pierre en Miquelon","PN":"皮特凯恩群岛|皮特肯群島|о-ва Питкэрн|جزر بيتكيرن|ピトケアン諸島|핏케언 제도|Islas Pitcairn|Îles Pitcairn|Pitcairninseln|Ilhas Pitcairn|पिटकैर्न द्वीपसमूह|หมู่เกาะพิตแคร์น|Quần đảo Pitcairn|Pitcairn Adaları|Isole Pitcairn|Kepulauan Pitcairn|جزایر پیت‌کرن|איי פיטקרן|Острови Піткерн|Pitcairn|Pitcairneilanden","PR":"波多黎各|Пуэрто-Рико|بورتوريكو|プエルトリコ|푸에르토리코|Porto Rico|पोर्टो रिको|เปอร์โตริโก|Porto Riko|Portorico|Puerto Riko|پورتوریکو|פוארטו ריקו|Пуерто-Рико|Portoryko","PS":"巴勒斯坦领土|巴勒斯坦自治區|Палестинские территории|الأراضي الفلسطينية|パレスチナ自治区|팔레스타인 지구|Territorios Palestinos|Territoires palestiniens|Palästinensische Autonomiegebiete|Territórios palestinos|फ़िलिस्तीनी क्षेत्र|ดินแดนปาเลสไตน์|Lãnh thổ Palestine|Filistin Bölgeleri|Territori Palestinesi|Wilayah Palestina|سرزمین‌های فلسطینی|השטחים הפלסטיניים|Палестинські території|Terytoria Palestyńskie|Palestijnse gebieden","PT":"葡萄牙|Португалия|البرتغال|ポルトガル|포르투갈|पुर्तगाल|โปรตุเกส|Bồ Đào Nha|Portekiz|Portogallo|پرتغال|פורטוגל|Португалія|Portugalia","PW":"帕劳|帛琉|Палау|بالاو|パラオ|팔라우|Palaos|पलाऊ|ปาเลา|پالائو|פלאו","PY":"巴拉圭|Парагвай|باراغواي|パラグアイ|파라과이|Paraguai|पराग्वे|ปารากวัย|پاراگوئه|פרגוואי|Paragwaj","QA":"卡塔尔|卡達|Катар|قطر|カタール|카타르|Catar|Katar|क़तर|กาตาร์|קטאר","RE":"留尼汪|留尼旺|Реюньон|روينيون|レユニオン|레위니옹|Reunión|La Réunion|Reunião|रियूनियन|เรอูนียง|Reunion|Riunione|رئونیون|ראוניון|Реюньйон","RO":"罗马尼亚|羅馬尼亞|Румыния|رومانيا|ルーマニア|루마니아|Rumanía|Roumanie|Rumänien|Romênia|रोमानिया|โรมาเนีย|Romanya|Rumania|رومانی|רומניה|Румунія|Rumunia|Roemenië","RS":"塞尔维亚|塞爾維亞|Сербия|صربيا|セルビア|세르비아|Serbie|Serbien|Sérvia|सर्बिया|เซอร์เบีย|Sırbistan|صربستان|סרביה|Сербія|Servië","RU":"俄罗斯|俄羅斯|Россия|روسيا|ロシア|러시아|Rusia|Russie|Russland|Rússia|रूस|รัสเซีย|Nga|Rusya|روسیه|רוסיה|Росія|Rosja|Rusland","RW":"卢旺达|盧安達|Руанда|رواندا|ルワンダ|르완다|Ruanda|रवांडा|รวันดา|רואנדה","SA":"沙特阿拉伯|沙烏地阿拉伯|Саудовская Аравия|المملكة العربية السعودية|サウジアラビア|사우디아라비아|Arabia Saudí|Arabie saoudite|Saudi-Arabien|Arábia Saudita|सऊदी अरब|ซาอุดีอาระเบีย|Ả Rập Xê-út|Suudi Arabistan|Arabia Saudita|Arab Saudi|عربستان سعودی|ערב הסעודית|Саудівська Аравія|Arabia Saudyjska|Saoedi-Arabië","SB":"所罗门群岛|索羅門群島|Соломоновы о-ва|جزر سليمان|ソロモン諸島|솔로몬 제도|Islas Salomón|Îles Salomon|Salomonen|Ilhas Salomão|सोलोमन द्वीपसमूह|หมู่เกาะโซโลมอน|Quần đảo Solomon|Solomon Adaları|Isole Salomone|Kepulauan Solomon|جزایر سلیمان|איי שלמה|Соломонові Острови|Wyspy Salomona|Salomonseilanden","SC":"塞舌尔|塞席爾|Сейшельские о-ва|سيشل|セーシェル|세이셸|Seychellen|Seicheles|सेशेल्स|เซเชลส์|Seyşeller|سیشل|איי סיישל|Сейшельські Острови|Seszele","SD":"苏丹|蘇丹|Судан|السودان|スーダン|수단|Sudán|Soudan|Sudão|सूडान|ซูดาน|سودان|סודן|Soedan","SE":"瑞典|Швеция|السويد|スウェーデン|스웨덴|Suecia|Suède|Schweden|Suécia|स्वीडन|สวีเดน|Thụy Điển|İsveç|Svezia|Swedia|سوئد|שוודיה|Швеція|Szwecja|Zweden","SG":"新加坡|Сингапур|سنغافورة|シンガポール|싱가포르|Singapur|Singapour|Singapura|सिंगापुर|สิงคโปร์|سنگاپور|סינגפור|Сінгапур","SH":"圣赫勒拿|聖赫勒拿島|о-в Св. Елены|سانت هيلينا|セントヘレナ|세인트헬레나|Santa Elena|Sainte-Hélène|Santa Helena|सेंट हेलेना|เซนต์เฮเลนา|Saint Helena|Sant’Elena|سنت هلن|סנט הלנה|Острів Святої Єлени|Wyspa Świętej Heleny|Sint-Helena","SI":"斯洛文尼亚|斯洛維尼亞|Словения|سلوفينيا|スロベニア|슬로베니아|Eslovenia|Slovénie|Slowenien|Eslovênia|स्लोवेनिया|สโลวีเนีย|Slovenya|اسلوونی|סלובניה|Словенія|Słowenia|Slovenië","SJ":"斯瓦尔巴和扬马延|挪威屬斯瓦巴及尖棉|Шпицберген и Ян-Майен|سفالبارد وجان ماين|スバールバル諸島・ヤンマイエン島|스발바르제도-얀마웬섬|Svalbard y Jan Mayen|Svalbard et Jan Mayen|Spitzbergen und Jan Mayen|Svalbard e Jan Mayen|स्वालबार्ड और जान मायेन|สฟาลบาร์และยานไมเอน|Svalbard và Jan Mayen|Svalbard ve Jan Mayen|Kepulauan Svalbard dan Jan Mayen|سوالبارد و یان ماین|סבאלברד ויאן מאיין|Шпіцберген та Ян-Маєн|Svalbard i Jan Mayen|Spitsbergen en Jan Mayen","SK":"斯洛伐克|Словакия|سلوفاكيا|スロバキア|슬로바키아|Eslovaquia|Slovaquie|Slowakei|Eslováquia|स्लोवाकिया|สโลวะเกีย|Slovakya|Slovacchia|اسلواکی|סלובקיה|Словаччина|Słowacja|Slowakije","SL":"塞拉利昂|獅子山|Сьерра-Леоне|سيراليون|シエラレオネ|시에라리온|Sierra Leona|Serra Leoa|सिएरा लियोन|เซียร์ราลีโอน|سیرالئون|סיירה לאון|Сьєрра-Леоне","SM":"圣马力诺|聖馬利諾|Сан-Марино|سان مارينو|サンマリノ|산마리노|Saint-Marin|सैन मेरीनो|ซานมาริโน|سان‌مارینو|סן מרינו","SN":"塞内加尔|塞內加爾|Сенегал|السنغال|セネガル|세네갈|Sénégal|सेनेगल|เซเนกัล|سنگال|סנגל","SO":"索马里|索馬利亞|Сомали|الصومال|ソマリア|소말리아|Somalie|Somália|सोमालिया|โซมาเลีย|Somali|سومالی|סומליה|Сомалі|Somalië","SR":"苏里南|蘇利南|Суринам|سورينام|スリナム|수리남|Surinam|सूरीनाम|ซูรินาเม|سورینام|סורינאם","SS":"南苏丹|南蘇丹|Южный Судан|جنوب السودان|南スーダン|남수단|Sudán del Sur|Soudan du Sud|Südsudan|Sudão do Sul|दक्षिण सूडान|ซูดานใต้|Nam Sudan|Güney Sudan|Sud Sudan|Sudan Selatan|سودان جنوبی|דרום סודן|Південний Судан|Sudan Południowy|Zuid-Soedan","ST":"圣多美和普林西比|聖多美普林西比|Сан-Томе и Принсипи|ساو تومي وبرينسيبي|サントメ・プリンシペ|상투메 프린시페|Santo Tomé y Príncipe|Sao Tomé-et-Principe|São Tomé und Príncipe|São Tomé e Príncipe|साओ टोम और प्रिंसिपे|เซาตูเมและปรินซิปี|São Tomé và Príncipe|Sao Tome ve Principe|Sao Tome dan Principe|سائوتومه و پرینسیپ|סאו טומה ופרינסיפה|Сан-Томе і Принсіпі|Wyspy Świętego Tomasza i Książęca|Sao Tomé en Principe","SV":"萨尔瓦多|薩爾瓦多|Сальвадор|السلفادور|エルサルバドル|엘살바도르|Salvador|अल सल्वाडोर|เอลซัลวาดอร์|السالوادور|אל סלבדור|Salwador","SX":"荷属圣马丁|荷屬聖馬丁|Синт-Мартен|سانت مارتن|シント・マールテン|신트마르턴|Saint-Martin (partie néerlandaise)|सिंट मार्टिन|ซินต์มาร์เทน|سنت مارتن|סנט מארטן|Сінт-Мартен|Sint-Maarten","SY":"叙利亚|敘利亞|Сирия|سوريا|シリア|시리아|Siria|Syrie|Syrien|Síria|सीरिया|ซีเรีย|Suriye|Suriah|سوریه|סוריה|Сирія|Syrië","SZ":"斯威士兰|史瓦帝尼|Эсватини|إسواتيني|エスワティニ|에스와티니|Esuatini|Essuatíni|एस्वाटिनी|เอสวาตีนี|Esvatini|eSwatini|اسواتینی|אסוואטיני|Есватіні","TA":"特里斯坦-达库尼亚群岛|特里斯坦達庫尼亞群島|Тристан-да-Кунья|تريستان دا كونا|トリスタン・ダ・クーニャ|트리스탄다쿠나|Tristán de Acuña|Tristão da Cunha|ट्रिस्टन दा कुना|ทริสตันดาคูนา|تریستان دا کونا|טריסטן דה קונה|Трістан-да-Кунья","TC":"特克斯和凯科斯群岛|土克斯及開科斯群島|Тёркс и Кайкос|جزر توركس وكايكوس|タークス・カイコス諸島|터크스 케이커스 제도|Islas Turcas y Caicos|Îles Turques-et-Caïques|Turks- und Caicosinseln|Ilhas Turcas e Caicos|तुर्क और कैकोज़ द्वीपसमूह|หมู่เกาะเติกส์และหมู่เกาะเคคอส|Quần đảo Turks và Caicos|Turks ve Caicos Adaları|Isole Turks e Caicos|Kepulauan Turks dan Caicos|جزایر تورکس و کایکوس|איי טרקס וקייקוס|Острови Теркс і Кайкос|Turks i Caicos|Turks- en Caicoseilanden","TD":"乍得|查德|Чад|تشاد|チャド|차드|Tchad|Tschad|Chade|चाड|ชาด|Çad|Ciad|چاد|צ׳אד|Czad|Tsjaad","TF":"法属南部领地|法屬南部屬地|Французские Южные территории|الأقاليم الجنوبية الفرنسية|仏領極南諸島|프랑스령 남방 지역|Territorios Australes Franceses|Terres australes françaises|Französische Süd- und Antarktisgebiete|Territórios Franceses do Sul|फ़्रांसीसी दक्षिणी क्षेत्र|เฟรนช์เซาเทิร์นเทร์ริทอรีส์|Lãnh thổ phía Nam Thuộc Pháp|Fransız Güney Toprakları|Terre Australi Francesi|Wilayah Selatan Prancis|سرزمین‌های جنوبی فرانسه|הטריטוריות הדרומיות של צרפת|Французькі Південні Території|Francuskie Terytoria Południowe i Antarktyczne|Franse Gebieden in de zuidelijke Indische Oceaan","TG":"多哥|Того|توغو|トーゴ|토고|टोगो|โตโก|توگو|טוגו","TH":"泰国|泰國|Таиланд|تايلاند|タイ|태국|Tailandia|Thaïlande|Tailândia|थाईलैंड|ไทย|Thái Lan|Tayland|Thailandia|تایلند|תאילנד|Таїланд|Tajlandia","TJ":"塔吉克斯坦|塔吉克|Таджикистан|طاجيكستان|タジキスタン|타지키스탄|Tayikistán|Tadjikistan|Tadschikistan|Tadjiquistão|ताजिकिस्तान|ทาจิกิสถาน|Tacikistan|Tagikistan|تاجیکستان|טג׳יקיסטן|Tadżykistan|Tadzjikistan","TK":"托克劳|托克勞群島|Токелау|توكيلاو|トケラウ|토켈라우|तोकेलाउ|โตเกเลา|توکلائو|טוקלאו","TL":"东帝汶|東帝汶|Восточный Тимор|تيمور - ليشتي|東ティモール|동티모르|Timor oriental|तिमोर-लेस्त|ติมอร์-เลสเต|Timor Est|Timor Leste|تیمور-لسته|טימור-לסטה|Тимор-Лешті|Timor Wschodni|Oost-Timor","TM":"土库曼斯坦|土庫曼|Туркменистан|تركمانستان|トルクメニスタン|투르크메니스탄|Turkmenistán|Turkménistan|Turcomenistão|तुर्कमेनिस्तान|เติร์กเมนิสถาน|Türkmenistan|ترکمنستان|טורקמניסטן|Туркменістан","TN":"突尼斯|突尼西亞|Тунис|تونس|チュニジア|튀니지|Túnez|Tunisie|Tunesien|Tunísia|ट्यूनीशिया|ตูนิเซีย|Tunus|תוניסיה|Туніс|Tunezja|Tunesië","TO":"汤加|東加|Тонга|تونغا|トンガ|통가|टोंगा|ตองกา|تونگا|טונגה","TR":"土耳其|Турция|تركيا|トルコ|튀르키예|Turquía|Turquie|Türkei|Turquia|तुर्किये|ตุรกี|Thổ Nhĩ Kỳ|Turchia|Turki|ترکیه|טורקיה|Туреччина|Turcja|Turkije","TT":"特立尼达和多巴哥|千里達及托巴哥|Тринидад и Тобаго|ترينيداد وتوباغو|トリニダード・トバゴ|트리니다드 토바고|Trinidad y Tobago|Trinité-et-Tobago|Trinidad und Tobago|Trinidad e Tobago|त्रिनिदाद और टोबैगो|ตรินิแดดและโตเบโก|Trinidad và Tobago|Trinidad ve Tobago|Trinidad dan Tobago|ترینیداد و توباگو|טרינידד וטובגו|Тринідад і Тобаго|Trynidad i Tobago|Trinidad en Tobago","TV":"图瓦卢|吐瓦魯|Тувалу|توفالو|ツバル|투발루|तुवालू|ตูวาลู|تووالو|טובאלו","TW":"台湾|台灣|Тайвань|تايوان|대만|Taiwán|Taïwan|ताइवान|ไต้หวัน|Đài Loan|Tayvan|تایوان|טייוואן|Tajwan|中国台湾","TZ":"坦桑尼亚|坦尚尼亞|Танзания|تنزانيا|タンザニア|탄자니아|Tanzanie|Tansania|Tanzânia|तंज़ानिया|แทนซาเนีย|Tanzanya|تانزانیا|טנזניה|Танзанія","UA":"乌克兰|烏克蘭|Украина|أوكرانيا|ウクライナ|우크라이나|Ucrania|Ucrânia|यूक्रेन|ยูเครน|Ukraina|Ukrayna|Ucraina|اوکراین|אוקראינה|Україна|Oekraïne","UG":"乌干达|烏干達|Уганда|أوغندا|ウガンダ|우간다|Ouganda|युगांडा|ยูกันดา|اوگاندا|אוגנדה|Oeganda","UM":"美国本土外小岛屿|美國本土外小島嶼|Внешние малые о-ва (США)|جزر الولايات المتحدة النائية|合衆国領有小離島|미국령 해외 제도|Islas menores alejadas de EE. UU.|Îles mineures éloignées des États-Unis|Amerikanische Überseeinseln|Ilhas Menores Distantes dos EUA|यू॰एस॰ आउटलाइंग द्वीपसमूह|หมู่เกาะรอบนอกของสหรัฐอเมริกา|Các tiểu đảo xa của Hoa Kỳ|ABD Küçük Harici Adaları|Isole Minori Esterne degli Stati Uniti|Kepulauan Terluar AS|جزایر دورافتادهٔ ایالات متحده|האיים המרוחקים הקטנים של ארה״ב|Віддалені острови США|Dalekie Wyspy Mniejsze Stanów Zjednoczonych|Kleine afgelegen eilanden van de Verenigde Staten","US":"美国|美國|Соединенные Штаты|الولايات المتحدة|アメリカ合衆国|미국|Estados Unidos|États-Unis|Vereinigte Staaten|संयुक्त राज्य|สหรัฐอเมริกา|Hoa Kỳ|Amerika Birleşik Devletleri|Stati Uniti|Amerika Serikat|ایالات متحده|ארצות הברית|Сполучені Штати|Stany Zjednoczone|Verenigde Staten","UY":"乌拉圭|烏拉圭|Уругвай|أورغواي|ウルグアイ|우루과이|Uruguai|उरूग्वे|อุรุกวัย|اروگوئه|אורוגוואי|Urugwaj","UZ":"乌兹别克斯坦|烏茲別克|Узбекистан|أوزبكستان|ウズベキスタン|우즈베키스탄|Uzbekistán|Ouzbékistan|Usbekistan|Uzbequistão|उज़्बेकिस्तान|อุซเบกิสถาน|Özbekistan|ازبکستان|אוזבקיסטן|Oezbekistan","VA":"梵蒂冈|梵蒂岡|Ватикан|الفاتيكان|バチカン市国|바티칸 시국|Ciudad del Vaticano|État de la Cité du Vatican|Vatikanstadt|Cidade do Vaticano|वेटिकन सिटी|นครวาติกัน|Thành Vatican|Vatikan|Città del Vaticano|واتیکان|הוותיקן|Watykan|Vaticaanstad","VC":"圣文森特和格林纳丁斯|聖文森及格瑞那丁|Сент-Винсент и Гренадины|سانت فنسنت وجزر غرينادين|セントビンセント及びグレナディーン諸島|세인트빈센트그레나딘|San Vicente y las Granadinas|Saint-Vincent-et-les Grenadines|St. Vincent und die Grenadinen|São Vicente e Granadinas|सेंट विंसेंट और ग्रेनाडाइंस|เซนต์วินเซนต์และเกรนาดีนส์|St. Vincent và Grenadines|Saint Vincent ve Grenadinler|Saint Vincent e Grenadine|Saint Vincent dan Grenadine|سنت وینسنت و گرنادین|סנט וינסנט והגרנדינים|Сент-Вінсент і Гренадіни|Saint Vincent i Grenadyny|Saint Vincent en de Grenadines","VE":"委内瑞拉|委內瑞拉|Венесуэла|فنزويلا|ベネズエラ|베네수엘라|वेनेज़ुएला|เวเนซุเอลา|ونزوئلا|ונצואלה|Венесуела|Wenezuela","VG":"英属维尔京群岛|英屬維京群島|Виргинские о-ва (Великобритания)|جزر فيرجن البريطانية|英領ヴァージン諸島|영국령 버진아일랜드|Islas Vírgenes Británicas|Îles Vierges britanniques|Britische Jungferninseln|Ilhas Virgens Britânicas|ब्रिटिश वर्जिन द्वीपसमूह|หมู่เกาะบริติชเวอร์จิน|Quần đảo Virgin thuộc Anh|Britanya Virjin Adaları|Isole Vergini Britanniche|Kepulauan Virgin Britania Raya|جزایر ویرجین بریتانیا|איי הבתולה הבריטיים|Британські Віргінські острови|Brytyjskie Wyspy Dziewicze|Britse Maagdeneilanden","VI":"美属维尔京群岛|美屬維京群島|Виргинские о-ва (США)|جزر فيرجن الأمريكية|米領ヴァージン諸島|미국령 버진아일랜드|Islas Vírgenes de EE. UU.|Îles Vierges des États-Unis|Amerikanische Jungferninseln|Ilhas Virgens Americanas|यू॰एस॰ वर्जिन द्वीपसमूह|หมู่เกาะเวอร์จินของสหรัฐอเมริกา|Quần đảo Virgin thuộc Hoa Kỳ|ABD Virjin Adaları|Isole Vergini Americane|Kepulauan Virgin Amerika Serikat|جزایر ویرجین ایالات متحده|איי הבתולה של ארצות הברית|Віргінські Острови (США)|Wyspy Dziewicze Stanów Zjednoczonych|Amerikaanse Maagdeneilanden","VN":"越南|Вьетнам|فيتنام|ベトナム|베트남|Viêt Nam|Vietnã|वियतनाम|เวียดนาม|Việt Nam|ویتنام|וייטנאם|Вʼєтнам|Wietnam","VU":"瓦努阿图|萬那杜|Вануату|فانواتو|バヌアツ|바누아투|वनुआतू|วานูอาตู|وانواتو|ונואטו","WF":"瓦利斯和富图纳|瓦利斯群島和富圖那群島|Уоллис и Футуна|جزر والس وفوتونا|ウォリス・フツナ|왈리스-푸투나 제도|Wallis y Futuna|Wallis-et-Futuna|Wallis und Futuna|Wallis e Futuna|वालिस और फ़्यूचूना|วาลลิสและฟุตูนา|Wallis và Futuna|Wallis ve Futuna|Kepulauan Wallis dan Futuna|والیس و فوتونا|איי ווליס ופוטונה|Уолліс і Футуна|Wallis i Futuna|Wallis en Futuna","WS":"萨摩亚|薩摩亞|Самоа|ساموا|サモア|사모아|समोआ|ซามัว|ساموآ|סמואה","XK":"科索沃|Косово|كوسوفو|コソボ|코소보|कोसोवो|โคโซโว|Kosova|کوزوو|קוסובו|Kosowo","YE":"也门|葉門|Йемен|اليمن|イエメン|예멘|Yémen|Jemen|Iêmen|यमन|เยเมน|Yaman|یمن|תימן|Ємен","YT":"马约特|馬約特島|Майотта|مايوت|マヨット|마요트|मायोते|มายอต|مایوت|מאיוט|Majotta","ZA":"南非|Южно-Африканская Республика|جنوب أفريقيا|南アフリカ|남아프리카|Sudáfrica|Afrique du Sud|Südafrika|África do Sul|दक्षिण अफ़्रीका|แอฟริกาใต้|Nam Phi|Güney Afrika|Sudafrica|Afrika Selatan|افریقای جنوبی|דרום אפריקה|Південно-Африканська Республіка|Republika Południowej Afryki|Zuid-Afrika","ZM":"赞比亚|尚比亞|Замбия|زامبيا|ザンビア|잠비아|Zambie|Sambia|Zâmbia|ज़ाम्बिया|แซมเบีย|Zambiya|زامبیا|זמביה|Замбія","ZW":"津巴布韦|辛巴威|Зимбабве|زيمبابوي|ジンバブエ|짐바브웨|Zimbabue|Simbabwe|Zimbábue|ज़िम्बाब्वे|ซิมบับเว|Zimbabve|زیمبابوه|זימבבואה|Зімбабве"};
  function regionIndex() {
    if (g.__ddgRegionIdx) return g.__ddgRegionIdx;
    var idx = {}, locs = [], seen = {};
    // v42: the built-in names of CURRENT countries go in first. They work where this WebView's Intl has no data for a language, and they win over
    // obsolete codes that Intl also knows ("越南" is VD = North Vietnam there, so Vietnam never matched a Chinese list)
    Object.keys(CTRY_I18N).forEach(function (code) { CTRY_I18N[code].split("|").forEach(function (nm) { var k = cnorm(nm); if (k && !idx[k]) idx[k] = code; }); idx["#" + code] = 1; });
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
  // v42: a long list with its own search box on a site in another language: type the country's name AS THE SITE WRITES IT (data stays English)
  async function searchLocalName(p, trigger) {
    try {
      var cc = countryOf(p.wanted);
      if (!cc || !CTRY_I18N[cc]) return null;
      var box = deepAll("input").filter(function (x) {
        if (x === trigger || !visible(x) || /^(hidden|checkbox|radio|tel|email|password)$/.test(lower(x.type))) return false;
        var hay = lower((x.getAttribute("placeholder") || "") + " " + (x.getAttribute("aria-label") || "") + " " + (x.type || ""));
        return /search|filter|find|country|region|搜索|搜尋|请输入国家|国家|地区|поиск|страна|buscar|pays|suche|検索|검색|بحث/.test(hay);
      })[0];
      if (!box) return null;
      var sample = String((document.body && document.body.innerText) || "").slice(0, 6000);
      var names = CTRY_I18N[cc].split("|");
      function first(rx) { return names.filter(function (n) { return rx.test(n); })[0]; }
      var count = function (rx) { return (sample.match(rx) || []).length; };
      var local = count(/[\u3040-\u30ff]/g) > 10 ? first(/[\u3040-\u30ff\u4e00-\u9fff]/) : count(/[\uac00-\ud7af]/g) > 10 ? first(/[\uac00-\ud7af]/) :
        count(/[\u4e00-\u9fff]/g) > 10 ? first(/[\u4e00-\u9fff]/) : count(/[\u0400-\u04ff]/g) > 10 ? first(/[\u0400-\u04ff]/) : count(/[\u0600-\u06ff]/g) > 10 ? first(/[\u0600-\u06ff]/) : String(p.wanted);
      if (!local) return null;
      var d = Object.getOwnPropertyDescriptor(box.ownerDocument.defaultView.HTMLInputElement.prototype, "value");
      try { box.focus({ preventScroll: true }); } catch (_) {}
      if (d && d.set) d.set.call(box, local); else box.value = local;
      dispatch(box, "input"); dispatch(box, "keyup"); dispatch(box, "change");
      await sleep(900);
      g.__ddgNeedSwipe = false;
      var hits = deepAll("li,[role=option],[role=listitem],div,span,a,button,p").filter(function (x) {
        if (x === box || x === trigger || x.contains(box) || !visible(x)) return false;
        var t = String(text(x) || "").trim();
        return t && t.length <= 60 && countryOf(t) === cc;
      });
      hits.sort(function (a, b) { var la = /^(li)$/i.test(a.tagName) || a.getAttribute("role") === "option" ? 0 : 1, lb = /^(li)$/i.test(b.tagName) || b.getAttribute("role") === "option" ? 0 : 1; return la - lb; });
      return hits[0] || null;
    } catch (_) { return null; }
  }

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
    if (sel.selectedIndex !== opt.index) { try { sel.selectedIndex = opt.index; opt.selected = true; } catch (_) {} }   // v42: values shared by several options, or a page that resets .value
    dispatch(sel, "input"); dispatch(sel, "change");
    if (sel.selectedIndex !== opt.index) { try { sel.selectedIndex = opt.index; opt.selected = true; } catch (_) {} dispatch(sel, "change"); }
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
    // v42: for a date / birth year the box itself must show the value: a list that merely closed (a tap on the backdrop closes it too) is not a pick
    if (/^(dob|date)/i.test(String(p.fieldType || ""))) return false;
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

  // v42: the recorded box of a chip multi-select is its SEARCH input: for every value, open the list, type the value, then CLICK the matching row
  // (only typing it left the raw text in the box and picked nothing)
  async function pickTypedValues(el, p, values) {
    var setter = Object.getOwnPropertyDescriptor(el.ownerDocument.defaultView.HTMLInputElement.prototype, "value");
    function put(v) { if (setter && setter.set) setter.set.call(el, v); else el.value = v; dispatch(el, "input"); try { el.dispatchEvent(new el.ownerDocument.defaultView.KeyboardEvent("keyup", { bubbles: true })); } catch (_) {} }
    function rowFor(v) {
      var vv = String(v).replace(/\s+/g, " ").trim().toLowerCase();
      var hits = deepAll("li,[role=option],[role=listitem],div,span,a,button,p").filter(function (x) {
        if (x === el || x.contains(el) || !visible(x) || x.children.length > 2) return false;
        if (String(text(x) || "").replace(/\s+/g, " ").trim().toLowerCase() !== vv) return false;
        return !/(chip|token|pill|multi-?value|selection__choice|search-choice)/i.test(String((x.parentElement && x.parentElement.getAttribute("class")) || "") + " " + String(x.getAttribute("class") || ""));
      });
      hits.sort(function (a, b) { var la = a.tagName === "LI" || a.getAttribute("role") === "option" ? 0 : 1, lb = b.tagName === "LI" || b.getAttribute("role") === "option" ? 0 : 1; return la - lb; });
      return hits[0] || null;
    }
    var missing = [];
    for (var i = 0; i < values.length; i++) {
      try { synthClick(el, true); el.focus({ preventScroll: true }); } catch (_) {}
      await sleep(250);
      put(String(values[i]));
      await sleep(600);
      var row = rowFor(values[i]);
      if (!row) { put(""); await sleep(300); row = rowFor(values[i]); }
      if (!row) { missing.push(values[i]); continue; }
      synthClick(row, true);
      await sleep(400);
    }
    if (el.value) put("");
    return missing.length ? { ok: false, err: "no row in the list for " + missing.join(", ") } : { ok: true, via: "multi pick" };
  }

  // v39: a value typed into a box that opens a list of matching rows (FydeOS "Birth year" -> a "2004" row) is only committed when that row
  // is clicked. Finds the row whose whole text is the value, just under the box, and clicks it. Returns true when it did.
  async function commitTypedPick(el, value, p) {
    try {
      var vv = String(value || "").trim().toLowerCase();
      if (!vv) return false;
      await sleep(300);
      var r0 = el.getBoundingClientRect();
      function rows() {
        return deepAll("li,[role=option],[role=listitem],div,span,a,button,p").filter(function (x) {
          if (x === el || x.contains(el) || el.contains(x) || !visible(x)) return false;
          if (String(text(x) || "").replace(/\s+/g, "").toLowerCase() !== vv.replace(/\s+/g, "")) return false;
          var r = x.getBoundingClientRect();
          return r.top >= r0.top - 4 && r.top <= r0.bottom + 700 && Math.abs((r.left + r.width / 2) - (r0.left + r0.width / 2)) <= Math.max(r0.width, 360);
        });
      }
      var cands = rows();
      if (!cands.length) {
        // the box opened a list WITH ITS OWN search box (FydeOS birth year): the value goes into that box, which brings the row up
        var si = deepAll("input").filter(function (x) {
          if (x === el || !visible(x)) return false;
          var hay = lower((x.getAttribute("placeholder") || "") + " " + (x.getAttribute("aria-label") || "") + " " + (x.type || ""));
          return /search|filter|find|搜索|поиск/.test(hay);
        })[0];
        if (si) {
          try { si.focus({ preventScroll: true }); } catch (_) {}
          var d2 = Object.getOwnPropertyDescriptor(si.ownerDocument.defaultView.HTMLInputElement.prototype, "value");
          if (d2 && d2.set) d2.set.call(si, String(value)); else si.value = String(value);
          dispatch(si, "input"); dispatch(si, "change");
          await sleep(500);
          cands = rows();
        }
      }
      if (!cands.length) return false;
      cands.sort(function (a, b) { var ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect(); return ra.width * ra.height - rb.width * rb.height; });
      var res = await clickOption(cands[0], el, Object.assign({}, p || {}, { wanted: String(value) }));
      if (res && res.ok) return { ok: true };
      return res || false;   // a real tap is needed: the engine taps the row and calls verify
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
    if (!found && opened && /^(country|countrycode)\d?$/i.test(String(p.fieldType || ""))) found = await searchLocalName(p, trigger);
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
    var mvals = parseMulti(p.wanted);
    if (String(p.wanted || "").trim().charAt(0) === "[" && mvals.length === 1) p = Object.assign({}, p, { wanted: mvals[0] });
    else if (mvals.length > 1 && lower(el.tagName) !== "select") {
      // v42: a chip / search style multi-select: each value on its own, as if it were a single choice (the whole JSON text used to be typed into the search box)
      var lastR = { ok: true };
      if (lower(el.tagName) === "input") return J(await pickTypedValues(el, p, mvals));
      for (var mi = 0; mi < mvals.length; mi++) {
        var rr = JSON.parse(await fill(Object.assign({}, p, { wanted: mvals[mi] })));
        if (!rr.ok) return J(rr.stage ? rr : { ok: false, err: "could not pick \"" + mvals[mi] + "\": " + (rr.err || "") });
        lastR = rr; await sleep(350);
      }
      return J(lastR);
    }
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
      if (/^(dob|date)/.test(p.fieldType || "") && !isNative && !datePart(p)) return J(await fillDateViaPopup(el, p));
      // v42: a "Date" / "Date & Time" box is typed into even when the page marks it as a popup (aria-haspopup, role=combobox, readonly): it is never a list of options
      var plainDateBox = isNative && /^date(time)?\d*$/.test(String(p.fieldType || "").toLowerCase());
      var isCustom = !plainDateBox && (!isNative || el.matches(CUSTOM_SEL) ||
        (tag === "input" && !/^(dob|date)/.test(p.fieldType || "") && (el.readOnly || /^(combobox|button)$/.test(lower(el.getAttribute("role"))) || el.hasAttribute("aria-haspopup"))));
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
        var typedPicked = false, tpr = null;
        try { tpr = await commitTypedPick(el, value, p); } catch (_) {}
        if (tpr && tpr.stage) return J(tpr);   // the page ignored the dispatched click: hand the row's position to the engine for a real tap
        typedPicked = !!(tpr && tpr.ok);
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

  // v42: while the engine is driving the page (a call in the last 5 s) no box may open the soft keyboard: every focused text box gets inputmode=none
  (function () {
    var w0 = run;
    run = async function () { g.__ddgLastExec = Date.now(); return w0.apply(this, arguments); };
    function noKb(e) {
      try {
        if (!g.__ddgLastExec || Date.now() - g.__ddgLastExec > 5000) return;
        var t = e.target;
        if (t && t.nodeType === 1 && (t.tagName === "INPUT" || t.tagName === "TEXTAREA" || t.isContentEditable)) { t.setAttribute("inputmode", "none"); }
      } catch (_) {}
    }
    document.addEventListener("focusin", noKb, true);
    document.addEventListener("pointerdown", noKb, true);
    document.addEventListener("touchstart", noKb, true);
  })();
  g.__ddgExec = { run: run, fill: fill, click: click, verify: verify, version: "e1" };
})();