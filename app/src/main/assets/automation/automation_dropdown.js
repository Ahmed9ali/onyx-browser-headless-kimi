/*
 * automation_dropdown.js  -  ONE model of "dropdown", shared by the recorder and the executor.
 *
 *   control   a tap on a candidate control starts a Session {host, fid}; controlOf() resolves the flag, the "+355" text, the
 *             chevron or the inner input of a react-select to the SAME host element.
 *   effect    the tap is a dropdown only if a popup of values shows up (or the view navigates) within 1.5 s. Otherwise it was an
 *             ordinary click. Detection looks at what appeared, never at class-name guesses.
 *   popup     a floating layer (or a full page) holding a repeated group of short rows that are not links to other pages.
 *   short     10 values or fewer, ALL visible without scrolling, and no search box.  A tapped value turns the step into a CHOICE.
 *   long      11 or more values, or it scrolls, or it has a search box.  The step stays a FIELD of its type; every tap inside
 *             the popup (row, search box, A-Z index, close) adds nothing.
 *
 * The recorder and the replay both import this file, so they always agree on what a dropdown, a popup and a row are.
 * It must be loaded BEFORE automation_recorder.js and automation_executor.js (the Kotlin side prepends it).
 */
(function __ddgDropdownMain(g) {
  "use strict";
  try { if (!g.__ddgDDSrc) g.__ddgDDSrc = "(" + String(__ddgDropdownMain) + ")(window);"; } catch (_) {}
  if (g.__ddgDD) return;
  // v38: nothing below may run inside a bot-check frame. The attachShadow patch is a non-native function there, which Turnstile,
  // hCaptcha, reCAPTCHA and the like notice ("Verification failed"). The recorder and the executor skip these frames themselves.
  try { if (/challenges\.cloudflare\.com|turnstile|recaptcha|hcaptcha|datadome|perimeterx|kasada|geetest|arkose|funcaptcha/i.test((g.location && g.location.hostname || "") + " " + (g.location && g.location.href || ""))) return; } catch (_) {}
  // Shadow roots created from now on are OPEN: a closed root hides its inner fields from every script outside it, so a form built from
  // web components could be neither recorded nor filled. (Roots created before this ran stay as they are.)
  try {
    const proto = g.Element && g.Element.prototype, orig = proto && proto.attachShadow;
    if (orig && !orig.__ddgOpen) {
      const open = function (init) {
        try { if (init && init.mode === "closed") init = Object.assign({}, init, { mode: "open" }); } catch (_) {}
        return orig.call(this, init);
      };
      open.__ddgOpen = true;
      proto.attachShadow = open;
    }
  } catch (_) {}
const COUNTRY_NAMES = new Set("afghanistan,albania,algeria,andorra,angola,argentina,armenia,australia,austria,azerbaijan,bahamas,bahrain,bangladesh,barbados,belarus,belgium,belize,benin,bhutan,bolivia,bosnia and herzegovina,botswana,brazil,brunei,bulgaria,burkina faso,burundi,cambodia,cameroon,canada,cape verde,chad,chile,china,colombia,comoros,congo,costa rica,croatia,cuba,cyprus,czech republic,czechia,denmark,djibouti,dominican republic,ecuador,egypt,el salvador,estonia,eswatini,ethiopia,fiji,finland,france,gabon,gambia,georgia,germany,ghana,greece,guatemala,guinea,guyana,haiti,honduras,hong kong,hungary,iceland,india,indonesia,iran,iraq,ireland,israel,italy,ivory coast,jamaica,japan,jordan,kazakhstan,kenya,kosovo,kuwait,kyrgyzstan,laos,latvia,lebanon,lesotho,liberia,libya,liechtenstein,lithuania,luxembourg,macau,madagascar,malawi,malaysia,maldives,mali,malta,mauritania,mauritius,mexico,moldova,monaco,mongolia,montenegro,morocco,mozambique,myanmar,namibia,nepal,netherlands,new zealand,nicaragua,niger,nigeria,north macedonia,norway,oman,pakistan,palestine,panama,papua new guinea,paraguay,peru,philippines,poland,portugal,puerto rico,qatar,romania,russia,rwanda,saudi arabia,senegal,serbia,seychelles,sierra leone,singapore,slovakia,slovenia,somalia,south africa,south korea,korea,south sudan,spain,sri lanka,sudan,suriname,sweden,switzerland,syria,taiwan,tajikistan,tanzania,thailand,togo,trinidad and tobago,tunisia,turkey,turkiye,turkmenistan,uganda,ukraine,united arab emirates,uae,united kingdom,uk,united states,usa,us,uruguay,uzbekistan,venezuela,vietnam,viet nam,yemen,zambia,zimbabwe".split(","));
  const MAX_CHOICE = 10;   // a list of this many values or fewer (all visible, no search box) is a SHORT list
  const SESSION_ARM_MS = 1500;   // a tap must open a popup (or navigate) within this time, otherwise it was an ordinary click
  const SESSION_MAX_MS = 60000;
  const SEP = "\u2016";           // joins the values of a MULTI-pick choice: "JavaScript\u2016Python"  // a popup nobody touches is forgotten after this long

  // ------------------------------------------------------------------ small helpers (no state)
  function textOf(el) { try { return (el.innerText || el.textContent || "").replace(/\s+/g, " ").trim(); } catch (_) { return ""; } }
  // the text a person reads in a row: regional-indicator flags and spacing removed
  // a row's tick mark ("○ React" / "✓ React") says whether it is picked, it is not part of its name
  function rowText(el) { return textOf(el).replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").replace(/\s+/g, " ").trim().replace(/^[\u25CB\u25CF\u25EF\u25C9\u2713\u2714\u2610\u2611\u2612]\s*(?=\S)/, ""); }
  // text compared by the replay with the text recorded: case, flags, accents and spacing do not matter
  function norm(t) {
    let s = String(t || "").replace(/[\uD83C][\uDDE6-\uDDFF]/g, "").toLowerCase().replace(/^\s*trial\s+/, "");
    try { s = s.normalize("NFD").replace(/[̀-ͯ]/g, ""); } catch (_) {}
    return s.replace(/\s+/g, " ").trim();
  }
  function tokensOf(el) {
    try {
      const c = el.className && el.className.baseVal != null ? el.className.baseVal : el.className;
      return String(c || "").toLowerCase().split(/\s+/).filter(Boolean);
    } catch (_) { return []; }
  }
  function visible(n) {
    try {
      if (!n || n.nodeType !== 1 || !n.isConnected) return false;
      const r = n.getBoundingClientRect();
      if (r.width < 4 || r.height < 4) return false;
      const cs = getComputedStyle(n);
      return cs.display !== "none" && cs.visibility !== "hidden" && cs.opacity !== "0";
    } catch (_) { return false; }
  }
  const PLACEHOLDER_RX = /^(select|choose|pick|please|--+|—+|-)(\b|\s|$)/i;
  const MONTH_RX = /^(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*\.?$/i;
  function dateRow(t) { return /^(19|20)\d\d$/.test(t) || MONTH_RX.test(t) || /^([1-9]|[12]\d|3[01])$/.test(t); }
  function isRealLink(el) {
    try {
      const a = el.closest && el.closest("a[href]");
      return !!a && !/^(#|javascript:)/i.test(a.getAttribute("href") || "#");
    } catch (_) { return false; }
  }
  function isTextBox(el) {
    if (!el || !el.tagName) return false;
    if (el.tagName === "TEXTAREA") return true;
    if (el.tagName !== "INPUT") return !!el.isContentEditable;
    return !/^(checkbox|radio|submit|reset|button|image|file|range|color|hidden)$/i.test(el.type || "");
  }
  // a text-entry control that is part of a FORM (a phone box, an SMS-code box), not the search box of a list
  function textFields(root) {
    const out = [];
    try {
      const ins = root.querySelectorAll("input,textarea,[contenteditable=true]");
      for (let i = 0; i < ins.length; i++) { const x = ins[i]; if (isTextBox(x) && visible(x)) out.push(x); }
    } catch (_) {}
    return out;
  }
  const SEARCHY = /search|搜索|查找|find|filter|国家|地区|区号/i;

  // ------------------------------------------------------------------ identity: ONE host element per control
  // A token of a class list, never a substring: "form-control" is NOT a select, "css-1x9-control" / "select__control" are.
  function isSelectToken(tok) {
    return /^css-[a-z0-9]+-control$/.test(tok) || /__control$/.test(tok) || /^(select|dropdown|combobox|picker)([-_]|$)/.test(tok) || /[-_](select|combobox)$/.test(tok);
  }
  const INTERACTIVE = "button,a[href],select,summary,[role=button],[role=combobox],[role=listbox],[aria-haspopup],[tabindex]";
  // The smallest wrapper that holds the control's visible value and its open/close affordance. The flag, the "+355" text and the
  // chevron of a dial-code picker all resolve to the same host; so does the tiny input inside a react-select.
  // something inside `wrap`, apart from `host`, that the page gave its own click handler
  function clickableElsewhere(wrap, host) {
    try {
      const reg = window.__ddgClicky, all = wrap.querySelectorAll("*");
      for (let i = 0; i < all.length && i < 80; i++) {
        const n = all[i];
        if (n === host || n.contains(host) || host.contains(n)) continue;
        if (typeof n.onclick === "function" || (reg && reg.has(n))) return true;
        const keys = Object.keys(n);
        for (let k = 0; k < keys.length; k++) if (/^__react(Props|EventHandlers)\$/.test(keys[k]) && n[keys[k]] && typeof n[keys[k]].onClick === "function") return true;
      }
    } catch (_) {}
    return false;
  }
  function controlOf(node) {
    try {
      if (!node || node.nodeType !== 1) return node;
      // a select-like host (react-select, combobox, custom select): wins over everything inside it
      for (let q = node, d = 0; q && d < 6 && q !== document.body; d++, q = q.parentElement) {
        if (q.tagName === "SELECT") return q;
        if (q.getAttribute && q.getAttribute("role") === "combobox") return q;
        if (tokensOf(q).some(isSelectToken) && !(q.querySelector && q.querySelector("textarea,input[type=password],input[type=email]"))) return q;
      }
      if (node.tagName === "INPUT" || node.tagName === "TEXTAREA") return node;
      // otherwise: the nearest interactive element, widened while the wrapper stays one short value with no field and one control
      let host = (node.closest && node.closest(INTERACTIVE)) || node;
      for (let q = host.parentElement, d = 0; q && d < 4 && q !== document.body; d++, q = q.parentElement) {
        if (q.querySelector("input,textarea,select")) break;
        const tx = textOf(q);
        if (tx.length > 40) break;
        if (q.querySelectorAll(INTERACTIVE).length > 1) break;
        if (clickableElsewhere(q, host)) break;   // v47: the wrapper holds another thing with its own click (three shapes, two chips): not one control
        const r = q.getBoundingClientRect();
        if (r.width > 360 || r.height > 120) break;
        host = q;
      }
      return host;
    } catch (_) { return node; }
  }
  // May a tap on this element start a session (is it possibly a dropdown)? Text boxes and textareas never do, unless they are a
  // read-only / combobox / react-select style input. Hamburgers and navigation toggles never do. A real link only when it is typed
  // as a picker by the classifier (a country / dial-code link that opens a page of its own).
  const PICKER_TYPES = /^(countryCode|country|state|city|currency|choice)$/;
  const NAV_TOKEN = /(^|[-_])(nav|navbar|navigation|hamburger|burger|drawer|sidebar|offcanvas)([-_]|$)/;
  function isCandidate(el, hint) {
    try {
      if (!el || el.nodeType !== 1) return false;
      if (el.tagName === "SELECT") return true;
      if (el.ownerSVGElement) return false;   // v47: a shape drawn inside an <svg> is a button of its own, never a dropdown
      if (/^(checkbox|radio|submit|reset|image|file|range|color|password)$/i.test(el.type || "")) return false;
      // a switch, a tick box, a radio or a pressed / not pressed button flips itself: it opens nothing
      if (/^(switch|checkbox|radio)$/i.test(el.getAttribute("role") || "") || el.hasAttribute("aria-pressed")) return false;
      // a disclosure that holds tick boxes or further disclosures (a tree menu) is not a drop-down: every tap in it is its own step
      if (el.tagName === "SUMMARY" && el.parentElement && (el.parentElement.querySelector("details,input[type=checkbox],input[type=radio]") ||
        (el.parentElement.parentElement && el.parentElement.parentElement.closest("details")))) return false;
      const role = (el.getAttribute("role") || "").toLowerCase();
      // the "x" that removes a tag / chip is a button of its own, even inside a multi-select wrapper: it opens no list
      if ((el.tagName === "BUTTON" || role === "button") && !el.hasAttribute("aria-haspopup") && !el.hasAttribute("aria-expanded") &&
        (/^[\u00D7\u2715\u2716\u2A2Fx]$/i.test(textOf(el).trim()) || /^(remove|delete|dismiss)\b/i.test(el.getAttribute("aria-label") || ""))) return false;
      const hp = (el.getAttribute("aria-haspopup") || "").toLowerCase();
      const widget = role === "combobox" || role === "listbox" || hp === "listbox" || hp === "true";
      if (isTextBox(el)) {
        const host = controlOf(el);
        // v46: ...or an input that says it is a select: "Please select..." / "Choose..." as placeholder or value, or a select-like wrapper class
        let selLike = false;
        try {
          selLike = /^(please\s+)?(select|choose|pick)\b/i.test(String(el.placeholder || el.value || "").trim());
          if (!selLike) { let q = el; for (let k = 0; k < 3 && q && !selLike; k++, q = q.parentElement) selLike = /(^|[\s_-])(mbsc|select|dropdown|combobox|multiselect|picker)/i.test(tokensOf(q).join(" ")); }
        } catch (_) {}
        if (!(el.readOnly || widget || selLike || (host && host !== el) || /^(list|both)$/.test(el.getAttribute("aria-autocomplete") || "") || el.getAttribute("inputmode") === "none")) return false;
      }
      if (!widget) {
        const sig = [el, el.parentElement].filter(Boolean).map(function (n) { return tokensOf(n).join(" ") + " " + (n.getAttribute("aria-label") || ""); }).join(" ").toLowerCase();
        if (tokensOf(el).some(function (t) { return NAV_TOKEN.test(t); }) || /\b(menu|navigation|hamburger|navbar)\b/.test(sig) || /[☰≡]/.test(textOf(el))) return false;
      }
      if (isRealLink(el) && !widget && !(hint && PICKER_TYPES.test(String(hint)))) return false;
      return true;
    } catch (_) { return false; }
  }
  // what a native select shows now
  function valueOf(host) {
    try {
      if (host.tagName === "SELECT") { const o = host.options[host.selectedIndex]; return o ? String(o.text || o.label || o.value || "").replace(/\s+/g, " ").trim() : ""; }
      // a select box built from a read-only <input value="+86"> shows its value there, not as text
      const t = rowText(host);
      if (t) return t;
      const inp = host.tagName === "INPUT" ? host : host.querySelector && host.querySelector("input[readonly]:not([type=hidden])");
      return inp && inp.readOnly ? String(inp.value || "").replace(/\s+/g, " ").trim() : "";
    } catch (_) { return ""; }
  }

  // ------------------------------------------------------------------ rows and popups
  // the largest group of repeated, short, visible items inside root. Rows are counted across sections (an A-Z index is never the list)
  // a class token without its generated hash: "css-9gakcf-option" (the focused option) and "css-yt9ioa-option" are the same kind of row
  function kindOf(c) {
    const t = tokensOf(c)[0] || "";
    const m = /^css-[a-z0-9]+-(.+)$/.exec(t);
    return m ? m[1] : (/^css-[a-z0-9]+$/.test(t) ? "css" : t);
  }
  function rowsOf(root, exclude) {
    let best = [];
    try {
      const all = root.querySelectorAll("*"), groups = {};
      for (let i = 0; i < all.length && i < 6000; i++) {
        const c = all[i];
        if (/^(INPUT|TEXTAREA|SELECT|SCRIPT|STYLE|HR|BR|SVG|PATH|IMG|I|OPTION)$/i.test(c.tagName)) continue;
        if (exclude && (exclude === c || exclude.contains(c) || c.contains(exclude))) continue;
        if (c.children.length > 3) continue;
        const tx = textOf(c);
        if (!tx || tx.length > 90) continue;
        if (/^[A-Za-z#一-鿿]$/.test(tx)) continue;
        const key = c.tagName + "." + (c.getAttribute("role") || "") + "." + kindOf(c) + "." + (c.parentElement ? c.parentElement.tagName : "");
        (groups[key] = groups[key] || []).push(c);
      }
      for (const key in groups) {
        const arr = groups[key].filter(function (x) { return !groups[key].some(function (y) { return y !== x && y.contains(x); }); }).filter(visible);   // hidden pieces (an empty-state note) are not rows
        if (arr.length > best.length) best = arr;
        // a search that left ONE match: the row itself, not the box around it (several rows keep the old whole-row rule)
        else if (arr.length === 1 && best.length === 1 && best[0] !== arr[0] && best[0].contains(arr[0])) best = arr;
      }
      best = best.filter(visible);
      // the repeated item is the whole row (flag + name + "+355"), not the piece of it that happened to be grouped
      for (let lift = 0; lift < 2 && best.length >= 2; lift++) {
        const ps = best.map(function (x) { return x.parentElement; });
        const ok = ps.every(function (q, i) { return q && q !== root && q !== document.body && q.tagName === ps[0].tagName && ps.indexOf(q) === i && q.children.length <= 8 && textOf(q).length <= 90 && !(exclude && (q.contains(exclude) || exclude.contains(q))); });
        if (!ok) break;
        best = ps;
      }
    } catch (_) {}
    return best;
  }
  function floatingOf(el) {
    try {
      for (let q = el, d = 0; q && d < 5 && q !== document.body && q !== document.documentElement; d++, q = q.parentElement) {
        const p = getComputedStyle(q).position, role = (q.getAttribute("role") || "").toLowerCase();
        if (p === "fixed" || p === "absolute" || p === "sticky" || /^(dialog|listbox|alertdialog)$/.test(role) || q.getAttribute("aria-modal") === "true") return q;
      }
    } catch (_) {}
    return null;
  }
  function adjacentTo(host, root) {
    try {
      if (root.contains(host) || host.contains(root)) return false;
      if (host.nextElementSibling === root || root.previousElementSibling === host) return true;
      const hp = host.parentElement;
      // AFTER the opener: a box that sits above it (a standing multi-select, a tips box) is never the list it opened
      if (!(host.compareDocumentPosition(root) & Node.DOCUMENT_POSITION_FOLLOWING)) return false;
      if (hp && (hp.nextElementSibling === root || root.parentElement === hp)) return true;
      const hpp = hp && hp.parentElement;
      return !!(hpp && root.parentElement === hpp && hp.nextElementSibling === root);
    } catch (_) { return false; }
  }
  function covers(q) {
    try { const r = q.getBoundingClientRect(); return r.width * r.height >= 0.6 * innerWidth * innerHeight; } catch (_) { return false; }
  }
  function scrolls(root, rows) {
    try {
      let q = rows.length ? rows[0].parentElement : root;
      for (let d = 0; q && d < 9; d++, q = q.parentElement) {
        if (/(auto|scroll)/.test(getComputedStyle(q).overflowY) && q.scrollHeight > q.clientHeight + 6) return true;
        if (q === root) break;
      }
      if (rows.some(function (r) { const b = r.getBoundingClientRect(); return b.bottom > innerHeight + 4 || b.top < -4; })) return true;
      if (covers(root) && (document.documentElement.scrollHeight > innerHeight + 40 || document.body.scrollHeight > innerHeight + 40)) return true;
    } catch (_) {}
    return false;
  }
  function searchIn(root, host) {
    try {
      const ins = root.querySelectorAll("input:not([type=hidden]):not([type=checkbox]):not([type=radio]):not([type=password]):not([type=submit]):not([type=button]),[role=searchbox]");
      for (let i = 0; i < ins.length; i++) { const x = ins[i]; if (host && (host === x || host.contains(x))) continue; if (visible(x)) return ins[i]; }
    } catch (_) {}
    return null;
  }
  const COUNTRY_NAMES_SET = COUNTRY_NAMES;
  // what a list is made of: dial codes ("+355"), country names, currency codes
  const DIAL_ROW_ONE = /^[\p{L}][\p{L}\p{M} .,'\u2019()\/&-]{1,60}?\s*[(\[]?\s*\+\s?\d{1,4}\s*[)\]]?$/u;
  function listType(rows) {
    if (rows.length < 3) {
      // one or two rows: only an unmistakable "<country> +<code>" row counts
      return rows.length >= 1 && rows.every(function (r) { return DIAL_ROW_ONE.test(rowText(r)); }) ? "countryCode" : "";
    }
    let dial = 0, names = 0, cur = 0;
    rows.forEach(function (r) {
      const t = rowText(r);
      if (/\+\s?\d{1,4}(?!\d)/.test(t)) dial++;
      const low = t.replace(/\([^)]*\)/g, " ").replace(/\+\s*\d+/g, " ").replace(/[^\p{L}\s.'-]/gu, " ").replace(/\s+/g, " ").trim().toLowerCase();
      if (COUNTRY_NAMES_SET.has(low)) names++;
      if (/^[A-Z]{3}(\s|$|\W)/.test(t)) cur++;
    });
    if (dial >= rows.length * 0.6) return "countryCode";
    if (names >= Math.max(3, rows.length * 0.4)) return "country";
    if (cur >= rows.length * 0.8) return "currency";
    return "";
  }
  // The blocks of a message dialog (heading, message, button bar) are three siblings like the rows of a list, but they are not values:
  // exactly one of them is nothing but buttons, at least one is prose, and no other block holds a button. Its buttons are ordinary clicks.
  const BTN = "button,[role=button],a[href],input[type=button],input[type=submit]";
  function dialogBlocks(rows) {
    try {
      if (rows.length < 2 || rows.length > 6) return false;
      const squash = function (t) { return String(t || "").replace(/\s+/g, ""); };
      let bars = 0, prose = 0;
      for (let i = 0; i < rows.length; i++) {
        const r = rows[i];
        if (r.matches(BTN)) return false;
        const bs = Array.prototype.slice.call(r.querySelectorAll(BTN)).filter(function (b) { return visible(b) && squash(b.textContent).length > 1; });   // not the "×"
        if (bs.length) {
          if (squash(r.textContent) !== bs.map(function (b) { return squash(b.textContent); }).join("")) return false;
          bars++;
        } else if (r.matches("h1,h2,h3,h4,h5,h6,p") || r.querySelector("h1,h2,h3,h4,h5,h6,p") || rowText(r).length > 30) prose++;
      }
      return bars === 1 && prose >= 1;
    } catch (_) { return false; }
  }
  // options that stand in a <fieldset> in the page's flow are a question of the form, not the list of the box beside them
  function formGroup(rows) {
    try {
      const set = rows[0].closest("fieldset");
      if (!set || !set.querySelector("legend") || !rows.every(function (r) { return set.contains(r) && (r.matches("input[type=radio],input[type=checkbox]") || r.querySelector("input[type=radio],input[type=checkbox]")); })) return false;
      for (let q = set; q && q !== document.body; q = q.parentElement) if (/^(absolute|fixed)$/.test(getComputedStyle(q).position)) return false;
      return true;
    } catch (_) { return false; }
  }
  // Is root a popup of values? Every rejection says why in the log. ctx: { host, pickerType, log, page }
  function popupInfo(root, ctx) {
    ctx = ctx || {};
    const why = function (m) { if (ctx.log && !ctx.quiet) ctx.log("POPUP rejected (" + m + "): <" + String(root.tagName || "").toLowerCase() + " class=" + String(root.className && root.className.baseVal != null ? root.className.baseVal : root.className || "").slice(0, 40) + ">"); return null; };
    try {
      if (!visible(root)) return why("not visible");
      const host = ctx.host;
      if (host && (root === host || (root.contains(host) && visible(host)))) return why("contains the opener");
      if ((root.getAttribute("role") || "") === "menu" || root.closest("[role=menu],nav")) return why("a menu, not a list of values");
      const pickerPage = !!ctx.page && !!ctx.pickerType && PICKER_TYPES.test(String(ctx.pickerType));
      if (root.querySelector(pickerPage ? "input[type=password],input[type=email],input[type=tel],input[type=number],textarea,select" : "input[type=password],input[type=email],input[type=tel],input[type=number],textarea,select,form")) return why("has form fields");
      // a view that merely REPLACED the content (a "Next" button that moved on to the next screen of a form) is a page, not a list. Only a
      // control that is a picker (a typed country / code / state, a select-like widget) can open a list page that is not a floating layer.
      let real = floatingOf(root);
      // a list that opens IN the page flow right after its trigger (it pushes the content below it down; React / div selects): the same layer
      // as a floating one when it sits next to the opener and holds several short rows
      if (!real && host && !ctx.page && adjacentTo(host, root)) real = root;
      const floating = ctx.page || real || covers(root);
      if (!floating) return why("not a floating layer");
      if (!ctx.page && !real && textFields(root).length >= 2) return why("a form view (several text fields), not a list");
      // a list drawn INSIDE the control's own wrapper (<div class=relative> holding the box and the list): its rows are not "the control"
      let rows = rowsOf(root, host && root !== host && host.contains && host.contains(root) ? null : host);
      // v45: a list with group headings splits into small groups of rows (xqa.io: 2 + 2 + 1): the options by role / class are the rows
      try { if (rows.length < 6) { const op = optionsOf(root); if (op.length > rows.length && op.length >= 3) rows = op; } } catch (_) {}
      // a country-code picker that offers ONE country (+27 only) is still a list of values: one row is accepted when the opener is a
      // picker and the row itself reads as a country / dial code
      const lone = rows.length === 1 && !!ctx.pickerType && PICKER_TYPES.test(String(ctx.pickerType)) && PICKER_TYPES.test(listType(rows) || "");
      if (rows.length < 2 && !lone) return why("fewer than 2 rows (" + rows.length + ")");
      if (rows.length === 2 && !(ctx.pickerType && PICKER_TYPES.test(String(ctx.pickerType))) && !(host && openerLooksLikeSelect(host))) return why("2 rows but the opener is not a drop-down");
      if (rows.length === 2 && rows.every(function (r) { return r.tagName === "BUTTON"; })) return why("2 buttons (a dialog)");
      if (rows.some(function (r) { return (r.getAttribute("role") || "") === "menuitem"; })) return why("menu items");
      if (dialogBlocks(rows)) return why("a message with its buttons (a dialog)");
      if (formGroup(rows)) return why("a form's own radio / tick-box group");
      let tl = 0; rows.forEach(function (r) { tl += rowText(r).length; });
      if (tl / rows.length > 60) return why("rows are long text (" + Math.round(tl / rows.length) + ")");
      if (!pickerPage && rows.filter(isRealLink).length / rows.length >= 0.5) return why("rows are links to other pages");
      if (rows.every(function (r) { return dateRow(rowText(r)); })) return why("rows are dates");
      // every option, offscreen ones too: siblings of the rows
      let count = rows.length;
      try { const par = rows[0].parentElement; if (par) { const sib = Array.prototype.filter.call(par.children, function (c) { return c.tagName === rows[0].tagName && !!(c.textContent || "").trim(); }).length; if (sib > count) count = sib;
        // the row that is already chosen is often drawn differently (a check mark, another tag): it is still a value of the list
        const kids = Array.prototype.filter.call(par.children, function (c) { const t = (c.textContent || "").trim(); return t && t.length <= 60 && !c.querySelector("input,textarea,select") && c.tagName !== "INPUT" && !/^(H[1-6]|HEADER|LABEL)$/.test(c.tagName); }).length;
        if (kids > count && kids <= rows.length + 2) count = kids; } } catch (_) {}
      const info = { root: root, rows: rows, count: count, scroll: scrolls(root, rows), search: searchIn(root, host), type: listType(rows) };
      // not a floating layer: the view was REPLACED. That is a list page only when a picker opened it (its type, or what its rows are made of:
      // countries, dial codes, currencies); a "Next" that moved on to a screen of pills / links is just a click
      if (!ctx.page && !real && !pickerLike(host, ctx.pickerType) && !PICKER_TYPES.test(info.type || "")) return why("the view was replaced by ordinary content, not a list of values");
      info.short = isShort(info, ctx.pickerType);
      try { info.sheet = sheetRootOf(root, host); } catch (_) {}
      return info;
    } catch (e) { return why("error " + e); }
  }
  // A SHORT list is a choice (the pick is remembered); a LONG list is a field (its value comes from My Data).
  //  - 10 values or fewer that are all in the page: short, even with a search box or a scroll bar (a select2 of 10 countries)
  //  - 11..GENERIC_MAX values that are NOT data (not countries / codes / states / cities / currencies): short too - "How did you hear
  //    about us?" with 14 answers has no field in My Data to come from. A search box means the page itself treats it as long.
  //  - a list of data (countries...) with more than 10 values, or a virtual list that holds more rows than it has drawn: long
  const GENERIC_MAX = 40;
  function isShort(info, pickerType) {
    // "Select" / "Choose..." heading rows are not values
    const named = info.rows.filter(function (r) { try { return PLACEHOLDER_RX.test(rowText(r)); } catch (_) { return false; } }).length;
    const blank = info.rows.filter(function (r) { try { return !String(rowText(r) || "").trim(); } catch (_) { return false; } }).length;
    // a blank row (the empty first <option> of a select2) is never a value: 10 countries + a blank row are still a list of 10
    // (info.count already leaves blank rows out)
    const n = Math.max(info.rows.length - blank, info.count || 0) - named;
    if (n < 2 && !(n === 1 && info.rows.length === 1 && PICKER_TYPES.test(String(info.type || "")))) return false;
    try {
      const r0 = info.rows[0], set = r0 && r0.getAttribute && parseInt(r0.getAttribute("aria-setsize") || "0", 10);
      if (set && set > n) return false;
    } catch (_) {}
    if (n <= MAX_CHOICE) return true;
    const typed = !!info.type || /^(country|countryCode|state|city|currency)$/.test(String(pickerType || ""));
    return !typed && n <= GENERIC_MAX && !info.search;
  }
  // the smallest qualifying popup that contains el (a tap that arrives before the observer has looked)
  function popupContaining(el, ctx) {
    for (let q = el, d = 0; q && d < 10 && q !== document.body && q !== document.documentElement; d++, q = q.parentElement) {
      const inf = popupInfo(q, Object.assign({}, ctx, { quiet: true }));
      if (inf) return inf;
    }
    return null;
  }

  // v45: the options of a list, by role / class, leaf boxes only
  function optionsOf(root) {
    const out = [];
    const all = root.querySelectorAll('[role=option],[role=menuitemradio],[class*="option" i],[class*="select-item" i],[class*="dropdown-item" i]');
    for (let i = 0; i < all.length && i < 400; i++) {
      const n = all[i];
      if (n.querySelector('[role=option],[class*="option" i]')) continue;
      const t = rowText(n);
      if (!t || t.length > 60 || !visible(n)) continue;
      if (n.querySelector("input[type=text],input[type=search],textarea,select")) continue;
      out.push(n);
    }
    return out;
  }
  // v45: a control that looks like a select: a "Select ..." text, a caret, aria-haspopup / aria-expanded
  function openerLooksLikeSelect(host) {
    try {
      if (host.getAttribute("aria-haspopup") || host.hasAttribute("aria-expanded") || /^(combobox|listbox|button)$/i.test(host.getAttribute("role") || "")) return true;
      if (PLACEHOLDER_RX.test(rowText(host))) return true;
      return !!host.querySelector("svg,i,[class*=caret i],[class*=arrow i],[class*=chevron i]");
    } catch (_) { return false; }
  }
  // v45: picker sheets with a Cancel / Set header (Mobiscroll, Framework7, iOS style drums): the rows are drum items the row finder rejects
  const SHEET_ACTION = /^(cancel|set|done|ok|apply|close|clear|confirm|save)$/i;
  // v46: the layer around a list that also holds its Cancel / Set / Done buttons (the drum is only a part of the sheet)
  function sheetRootOf(root, host) {
    let q = root.parentElement;
    for (let k = 0; k < 8 && q && q !== document.body && q !== document.documentElement; k++, q = q.parentElement) {
      if (host && q.contains(host)) return null;
      const acts = new Set();
      Array.prototype.forEach.call(q.querySelectorAll("button,a,[role=button],span,div"), function (b) { if (b.children.length > 1) return; const t = rowText(b); if (t && t.length <= 8 && SHEET_ACTION.test(t)) acts.add(t.toLowerCase()); });
      if (acts.size >= 2) return q;
    }
    return null;
  }
  function sheetInfo(root, ctx) {
    try {
      const rr = root.getBoundingClientRect();
      if (rr.height < 100 || rr.width < (window.innerWidth || 360) * 0.6) return null;
      const acts = new Set();
      Array.prototype.forEach.call(root.querySelectorAll("button,a,[role=button],span,div,li"), function (b) {
        if (b.children.length > 1) return;
        const t = rowText(b); if (t && t.length <= 8 && SHEET_ACTION.test(t)) acts.add(t.toLowerCase());
      });
      if (acts.size < 2) return null;
      const groups = new Map();
      const leaves = root.querySelectorAll("*");
      for (let i = 0; i < leaves.length && i < 3000; i++) {
        const n = leaves[i];
        if (n.children.length > 2) continue;
        const t = rowText(n);
        if (!t || t.length > 60 || SHEET_ACTION.test(t)) continue;
        let q = n;
        for (let k = 0; k < 4 && q.parentElement && q.parentElement !== root && q.parentElement.children.length < 3; k++) q = q.parentElement;
        const par = q.parentElement; if (!par) continue;
        if (!groups.has(par)) groups.set(par, new Set());
        groups.get(par).add(q);
      }
      let best = null;
      groups.forEach(function (set) { if (!best || set.size > best.size) best = set; });
      if (!best || best.size < 3) return null;
      const rows = Array.from(best).filter(function (q) { return !!rowText(q) && !SHEET_ACTION.test(rowText(q)); });
      if (rows.length < 3 || dialogBlocks(rows)) return null;
      const info = { root: root, rows: rows, count: rows.length, scroll: true, search: null, type: listType(rows) };
      info.short = isShort(info, ctx && ctx.pickerType);
      if (ctx && ctx.log) ctx.log("POPUP via picker-sheet fallback (" + Array.from(acts).join("/") + "): rows=" + rows.length + " short=" + info.short);
      return info;
    } catch (_) { return null; }
  }
  // popups on screen now: floating layers (fixed / absolute / dialog / listbox) that qualify, best first
  function gapTo(host, root) {
    try { const h = host.getBoundingClientRect(), r = root.getBoundingClientRect(); return Math.max(0, r.top - h.bottom, h.top - r.bottom); } catch (_) { return 0; }
  }
  function scanPopups(ctx) {
    const found = [];
    try {
      const all = document.body.querySelectorAll("*");
      const seen = new Set();
      for (let i = 0; i < all.length && i < 6000; i++) {
        const el = all[i];
        if (ctx.host && (el === ctx.host || el.contains(ctx.host) && visible(ctx.host))) continue;
        const cs = getComputedStyle(el), p = cs.position, role = (el.getAttribute("role") || "").toLowerCase();
        if (!(p === "fixed" || p === "absolute" || p === "sticky" || /^(dialog|listbox|alertdialog)$/.test(role) || el.getAttribute("aria-modal") === "true")) continue;
        if (el.children.length < 1 || !visible(el)) continue;
        const inf = popupInfo(el, Object.assign({}, ctx, { quiet: true }));
        if (inf && !seen.has(inf.root)) { seen.add(inf.root); found.push(inf); }
      }
    } catch (_) {}
    if (!found.length && ctx.host) {
      // v47: start from the few Cancel / Set / Done buttons and climb to the layer that holds them (the old scan asked the style of every
      // element on the page, again and again while a run waited for a list: a freeze on big pages). At most once per 400 ms.
      try {
        const nowT = Date.now();
        if (!(window.__ddgSheetAt && nowT - window.__ddgSheetAt < 400)) {
          window.__ddgSheetAt = nowT;
          const btns = document.body.querySelectorAll("button,a,[role=button]");
          const seen = new Set();
          for (let i = 0; i < btns.length && i < 400 && !found.length; i++) {
            const b = btns[i];
            const t = b.children.length > 1 ? "" : rowText(b);
            if (!t || t.length > 8 || !SHEET_ACTION.test(t)) continue;
            let q = b.parentElement;
            for (let k = 0; k < 8 && q && q !== document.body; k++, q = q.parentElement) {
              if (seen.has(q)) break; seen.add(q);
              if (q === ctx.host || q.contains(ctx.host)) break;
              const p2 = getComputedStyle(q).position;
              if ((p2 === "fixed" || p2 === "absolute") && visible(q)) { const si = sheetInfo(q, ctx); if (si) { found.push(si); } break; }
            }
          }
        }
      } catch (_) {}
    }
    // a list opens next to the control that opened it (or covers the screen); a banner of links somewhere else never wins by row count
    const hr = (function () { try { return ctx.host && ctx.host.isConnected && visible(ctx.host) ? ctx.host.getBoundingClientRect() : null; } catch (_) { return null; } })();
    const gap = function (inf) {
      if (!hr) return 0;
      try {
        if (covers(inf.root)) return 0;
        const r = inf.root.getBoundingClientRect();
        return Math.max(0, r.top - hr.bottom, hr.top - r.bottom);
      } catch (_) { return 0; }
    };
    found.forEach(function (inf) { inf.near = gap(inf) <= 80; });
    found.sort(function (a, b) { return (b.near ? 1 : 0) - (a.near ? 1 : 0) || b.rows.length - a.rows.length; });
    return found;
  }

  // v45: for the log: why each floating layer on screen was NOT taken as the popup (the scan itself is quiet)
  function explainPopups(ctx) {
    try {
      let n = 0;
      const all = document.body.querySelectorAll("*");
      for (let i = 0; i < all.length && i < 2500 && n < 12; i++) {
        const el = all[i];
        if (ctx.host && (el === ctx.host || (el.contains(ctx.host) && visible(ctx.host)))) continue;
        const p = getComputedStyle(el).position;
        if (!(p === "fixed" || p === "absolute" || p === "sticky") || el.children.length < 2 || !visible(el)) continue;
        n++; popupInfo(el, Object.assign({}, ctx, { quiet: false }));
      }
      if (!n && ctx.log) ctx.log("POPUP explain: no visible fixed / absolute layer with 2+ children on the page");
    } catch (_) {}
  }

  function pickerLike(host, type) {
    try {
      if (type && PICKER_TYPES.test(String(type))) return true;
      if (!host || !host.getAttribute) return false;
      const role = (host.getAttribute("role") || "").toLowerCase(), hp = (host.getAttribute("aria-haspopup") || "").toLowerCase();
      return host.tagName === "SELECT" || role === "combobox" || role === "listbox" || hp === "listbox" || hp === "true" || tokensOf(host).some(isSelectToken);
    } catch (_) { return false; }
  }
  // A tap on a row of a list that belongs to a control, found from the tap alone (no popup scan involved): the row has visible siblings of
  // its own kind and sits in a floating layer next to the control, or in the page the control navigated to. Used when the scan has not
  // adopted the popup (a late scan, a banner that looked more like a list): a value of a list is NEVER an ordinary tap.
  function listAround(el, host, o) {
    try {
      o = o || {};
      let row = null, rows = [];
      for (let q = el, d = 0; q && d < 8 && q !== document.body && q !== document.documentElement; d++, q = q.parentElement) {
        const par = q.parentElement; if (!par) break;
        const sibs = Array.prototype.filter.call(par.children, function (c) {
          if (c.tagName !== q.tagName || !visible(c)) return false;
          const t = rowText(c); if (!t || t.length > 90) return false;
          return !c.querySelector("input:not([type=checkbox]):not([type=radio]),textarea,select");
        });
        if (sibs.length >= (pickerLike(host, o.type) ? 2 : 3) && sibs.indexOf(q) >= 0) {
          // the name and the code INSIDE a row are two siblings too: keep climbing for the group of real rows (3 or more)
          if (!row) { row = q; rows = sibs; }
          if (sibs.length >= 3) { row = q; rows = sibs; break; }
        }
      }
      if (!row) return null;
      const par = row.parentElement;
      const floating = floatingOf(par) || floatingOf(row);
      const hostLive = !!(host && host.isConnected && visible(host));
      const pageList = !!host && pickerLike(host, o.type) && (!hostLive || (o.startHref && location.href !== o.startHref));
      // a screen-wide block of fields is never a list: only a floating layer or the list page of a picker is
      // ... or a list of what the control picks: rows that are countries / dial codes / currencies for a control of that very type
      const lt = listType(rows), typedList = !!lt && !!o.type && lt === o.type && rows.length >= 5 && hostLive;
      if (!(floating || pageList || typedList)) return null;
      if (floating && host && (floating === host || floating.contains(host)) && hostLive) return null;
      if (floating && floating.closest("[role=menu],nav")) return null;
      if (rows.some(function (r) { return (r.getAttribute("role") || "") === "menuitem"; })) return null;
      if (dialogBlocks(rows) || formGroup(rows)) return null;
      if (rows.every(function (r) { return dateRow(rowText(r)); })) return null;
      if (!pageList && rows.filter(isRealLink).length / rows.length >= 0.5) return null;
      // ticks, radios and boxes of a form are controls, not rows (a floating multi-select menu keeps its tick rows)
      if (!floating && rows.some(function (r) { return !!(r.querySelector && r.querySelector("input,textarea,select,[role=checkbox],[role=radio]")); })) return null;
      if (!floating && el.closest && el.closest("input,textarea,select,[role=checkbox],[role=radio],[role=switch]")) return null;
      if (floating && textFields(floating).length >= 2) return null;
      if (hostLive && floating && !covers(floating)) {
        const hr = host.getBoundingClientRect(), r = floating.getBoundingClientRect();
        if (Math.max(0, r.top - hr.bottom, hr.top - r.bottom) > 200) return null;
      }
      const root = floating || par;
      const info = { root: root, rows: rows, count: rows.length, scroll: scrolls(root, rows), search: searchIn(root, host), type: listType(rows) };
      info.short = isShort(info, o.type);
      return info;
    } catch (_) { return null; }
  }
  // A tap on one value of a long list of DATA (8 or more rows that are countries, dial codes or currencies, none of them a link to another
  // page, none holding a field): a value of a list, never a step of its own - even when the session that opened the list was lost
  // (a page that reloaded, a list that came very late). Returns the rows, or null.
  // A row that is "<country> +<dial code>" (Zomato: "Algeria  +213", NerdWallet: "Andorra (+376)") with at least four more like it that
  // look the same (same tag and classes) somewhere around it. Judged by the text and the look of the rows only, so a list that is built
  // in a different shape (rows wrapped in boxes, a virtual list that draws six rows at a time, links, buttons) is still recognised.
  const DIAL_ROW = /^[\p{L}][\p{L}\p{M} .,'\u2019()\/&-]{0,60}?\s*[(\[]?\s*\+\s?\d{1,4}\s*[)\]]?$/u;
  function sigOf(n) { try { return n.tagName + "|" + (n.className && n.className.baseVal != null ? n.className.baseVal : n.className); } catch (_) { return ""; } }
  function dialRowOf(el) {
    try {
      let q = el, row = null;
      for (let d = 0; q && d < 6 && q !== document.body && q !== document.documentElement; d++, q = q.parentElement) {
        const t = rowText(q);
        if (t.length > 70) break;
        if (DIAL_ROW.test(t)) row = q; else if (row) break;
      }
      if (!row) return null;
      const sig = sigOf(row);
      for (let a = row.parentElement, d = 0; a && d < 6 && a !== document.documentElement; a = a.parentElement, d++) {
        const cand = a.querySelectorAll(row.tagName);
        let n = 0;
        for (let i = 0; i < cand.length && i < 500; i++) {
          if (sigOf(cand[i]) !== sig) continue;
          if (DIAL_ROW.test(rowText(cand[i])) && ++n >= 5) return [row];
        }
      }
    } catch (_) {}
    return null;
  }
  function dataListRow(el, afterPicker) {
    try {
      const dr = dialRowOf(el); if (dr) return dr;
      for (let q = el, d = 0; q && d < 8 && q !== document.body && q !== document.documentElement; d++, q = q.parentElement) {
        const par = q.parentElement; if (!par) break;
        const sibs = Array.prototype.filter.call(par.children, function (c) {
          if (c.tagName !== q.tagName || !visible(c)) return false;
          const t = rowText(c); if (!t || t.length > 90) return false;
          return !c.querySelector("input:not([type=checkbox]):not([type=radio]),textarea,select");
        });
        if (sibs.length < 3 || sibs.indexOf(q) < 0) continue;
        let n = Math.max(sibs.length, 0);
        try { const cnt = Array.prototype.filter.call(par.children, function (c) { return c.tagName === q.tagName; }).length; if (cnt > n) n = cnt; } catch (_) {}
        if (n < 8) continue;
        // A country / code / currency / state picker was tapped a moment ago in this tab: what follows is THAT control's list (NerdWallet
        // opens it as a page of its own, Zomato inside the login frame), whatever the rows look like to a classifier, and whether the
        // rows are buttons, links or plain boxes. Without that, only a list that reads as countries / codes / currencies counts, and
        // rows that are links are the menu of a site.
        if (afterPicker) return sibs;
        const t = listType(sibs);
        if (t !== "country" && t !== "countryCode" && t !== "currency") continue;
        if (sibs.filter(isRealLink).length / sibs.length >= 0.5) return null;
        return sibs;
      }
    } catch (_) {}
    return null;
  }
  // Does the control hold SEVERAL values at once (tags / ticks) rather than the last one? Looked at after a second, different pick.
  function multiEvidence(info, host, prev, cur) {
    try {
      const root = info && info.root;
      const msel = function (n) { return !!(n && n.getAttribute && n.getAttribute("aria-multiselectable") === "true"); };
      if (msel(root) || msel(host) || (host && host.closest && msel(host.closest("[aria-multiselectable]")))) return true;
      // v38: the evidence also lives INSIDE the popup (select2's results list is aria-multiselectable) and in the control's own
      // structure (a multi-select box, the real <select multiple> next to it): the FIRST pick is already a multi-choice.
      if (root && root.querySelector && root.querySelector('[aria-multiselectable="true"]')) return true;
      if (host && host.querySelector && host.querySelector(".select2-selection--multiple")) return true;
      const mbox = host && host.closest && host.closest('.select2-container,[class*="multiselect" i],[class*="multi-select" i]');
      if (mbox) {
        // a search box inside a "multi-select" component picks several
        if (host.tagName === "INPUT" && !host.readOnly && /multi[\s_-]?select/i.test(String(mbox.className))) return true;
        if (mbox.querySelector(".select2-selection--multiple,.select2-selection__choice")) return true;
        const sib = mbox.previousElementSibling;
        if (sib && sib.tagName === "SELECT" && sib.multiple) return true;
      }
      if (host && host.tagName === "SELECT") return !!host.multiple;
      try { if (host && /multi[\s_-]?select/i.test(String(host.className && host.className.baseVal != null ? host.className.baseVal : host.className || "") + " " + (host.innerText || "").slice(0, 60))) return true; } catch (_) {}
      const rows = (info && info.rows) || [];
      if (rows.some(function (r) { return !!(r.querySelector && r.querySelector("input[type=checkbox],[role=checkbox]")) || r.getAttribute("role") === "menuitemcheckbox"; })) return true;
      const on = rows.filter(function (r) { return r.getAttribute("aria-selected") === "true" || r.getAttribute("aria-checked") === "true"; });
      if (on.length >= 2) return true;
      const ht = norm(rowText(host) || valueOf(host));
      if (ht && prev && cur && ht.indexOf(norm(prev)) >= 0 && ht.indexOf(norm(cur)) >= 0) return true;
    } catch (_) {}
    return false;
  }

  // ------------------------------------------------------------------ the session: one state machine per tapped control
  // arming  -> a tap on a candidate control; within SESSION_ARM_MS a popup shows up (or the view navigates), else it was a plain click
  // open    -> every tap inside the popup is consumed; a row tap resolves; closing / an outside tap ends the session
  // done
  // callbacks: onOpen(info) once when the popup is confirmed, onResolve({mode, value, info}) per pick, onEnd(reason)
  function Session(o) {
    this.o = o; this.host = o.host; this.state = "arming"; this.info = null; this.picks = []; this.sel = []; this.multi = false; this.last = ""; this.startedAt = Date.now();
    this.startHref = location.href; this.timers = []; this.obs = null; this.dead = false;
    const self = this;
    this.anchor = null;
    try { if (o.host.parentElement) this.anchor = { parent: o.host.parentElement, index: Array.prototype.indexOf.call(o.host.parentElement.children, o.host), sig: sigOf(o.host) }; } catch (_) {}
    const ctx = this.ctx = { host: o.host, pickerType: o.type, log: o.log, page: !!o.page };
    // v49: what was already on screen when the control was tapped. The first scan runs at once, BEFORE the page's click handler opened the list,
    // and adopted a box that was there all along (xqa.io: a 4-line tips box): every tap on the real list then counted as "the control again".
    this.base = new Set();
    try { if (!o.page && !o.info && !o.native) scanPopups(Object.assign({}, this.ctx)).forEach(function (i) { self.base.add(i.root); }); } catch (_) {}
    if (o.native) { this.state = "open"; this.info = nativeInfo(o.host, o.type); this._native(); return; }
    this._probe = function () { if (!self.dead) self.probe(); };
    try { this.obs = new MutationObserver(function () { clearTimeout(self._deb); self._deb = setTimeout(self._probe, 60); }); this.obs.observe(document.documentElement || document, { childList: true, subtree: true, attributes: true, attributeFilter: ["style", "class", "hidden", "aria-hidden", "aria-expanded", "open"] }); } catch (_) {}
    [0, 120, 450, 1100].forEach(function (ms) { self.timers.push(setTimeout(self._probe, ms)); });
    this.timers.push(setTimeout(function () { if (!self.dead && self.state === "arming") { explainPopups(self.ctx); self.end("no popup opened: an ordinary click"); } }, o.page ? 2600 : SESSION_ARM_MS));
    this.timers.push(setTimeout(function () { if (!self.dead) self.end("timeout"); }, SESSION_MAX_MS));
    if (o.info) this._adopt(o.info);   // revived from a tap on a list the scan never adopted
  }
  Session.prototype.log = function (m) { if (this.o.log) this.o.log(m); };
  Session.prototype._adopt = function (info) {
    this.info = info; this.state = "open";
    this.log("POPUP detected: rows=" + info.rows.length + " count=" + info.count + " scroll=" + info.scroll + " search=" + !!info.search + " type=" + (info.type || "-") + " short=" + info.short);
    if (this.o.onOpen) this.o.onOpen(info);
  };
  Session.prototype.probe = function () {
    if (this.dead || !document.body) return;   // a page that is still loading has nothing to look at yet
    this._follow();
    if (this.state === "arming") {
      let inf = null;
      if (this.o.page) inf = popupInfo(document.body, this.ctx);
      else {
        const self2 = this;
        // an old box far from the control is not what the tap opened; one right next to it may be (a list that opens on pointer-down)
        // a box that was on screen before the list could open is only a last resort (a list that opens on pointer-down): new boxes first
        const list = scanPopups(this.ctx);
        const fresh = list.filter(function (i) { return !(self2.base && self2.base.has(i.root)); });
        const late = Date.now() - this.startedAt > 1000;
        inf = fresh.length ? fresh[0] : (late ? list.filter(function (i) { return gapTo(self2.host, i.root) <= 120; })[0] || null : null);
        // the view navigated inside the app (a full page list): the whole page is the popup
        // only a control that is a picker (typed country / code / state..., a select-like widget) can open a LIST PAGE: a "Next" button that
        // navigates to a page of links is not a dropdown
        if (!inf && pickerLike(this.host, this.o.type) && (location.href !== this.startHref || !visible(this.host))) inf = popupInfo(document.body, Object.assign({}, this.ctx, { page: true }));
      }
      if (inf) this._adopt(inf);
    } else if (this.state === "open" && this.info && !this.o.native) {
      // adopted a box that was there all along, and now the real list shows up: that one is the popup
      if (!this.o.page && this.base && this.base.has(this.info.root) && !this.picks.length) {
        const base = this.base, newer = scanPopups(this.ctx).filter(function (i) { return !base.has(i.root); })[0];
        if (newer) { this._adopt(newer); return; }
      }
      const r = this.info.root, closed = !r.isConnected || !visible(r) || (this.o.page ? false : (r === document.body && visible(this.host)));
      if (closed) { if (!this._rerendered()) this.end("the popup closed"); }
      else if (this.o.page && this.o.openerUrl && location.href === this.o.openerUrl) this.end("back on the opener page");
    }
  };
  // Some pages throw the list's container away and build a new one while it is scrolled (lazy flags, virtual lists): that is the SAME list,
  // not a closed one. A popup of values next to the control (or covering the screen) that shows up in its place is adopted.
  Session.prototype._rerendered = function () {
    try {
      if (this.o.page || this.o.native) return false;
      const gone = !this.info.root.isConnected;
      const list = scanPopups(this.ctx);
      // never a box that was standing there before the control was tapped: the list that closed is closed
      const base = this.base;
      const inf = list.find(function (x) { return !(base && base.has(x.root)) && (x.near || covers(x.root)); });
      if (!inf || (!gone && inf.root === this.info.root)) return false;
      // a value was picked and what shows up now is one or two BUTTONS that were never rows of the list: the page is asking to confirm the
      // pick ("Use BOTSWANA" / "Use BOSNIA"). That is not the list drawn again; its buttons are steps of their own
      const isAction = function (row) { return !!(row.matches("a,button,[role=button]") || row.querySelector("a,button,[role=button]")); };
      if (this.picks.length && !this.multi && inf.rows.length <= 3 && inf.rows.every(isAction) && this.info.count > inf.rows.length) return false;
      this.info = inf; this.log("the list was re-rendered by the page: still the same session (rows=" + inf.rows.length + ")");
      return true;
    } catch (_) { return false; }
  };
  // native <select>: its list is the system's own dialog; the value is read when it closes
  Session.prototype._native = function () {
    const self = this, sel = this.host; let lastSent = "";
    const read = function () {
      if (self.dead) return;
      if (sel.multiple) {
        // a select that holds SEVERAL values: all of them are the choice (a single-value select is handled below, unchanged)
        const vals = Array.prototype.filter.call(sel.options || [], function (op) { return op.selected; }).map(function (op) { return String(op.text || op.label || op.value || "").replace(/\s+/g, " ").trim(); })
          .filter(function (t, i, a) { return t && !PLACEHOLDER_RX.test(t) && a.indexOf(t) === i; });
        if (!vals.length) return;
        const joined = vals.join(SEP);
        if (joined === lastSent) return; lastSent = joined; self.picks.push(joined);
        const infoM = nativeInfo(sel, self.o.type);
        if (infoM.short) self.o.onResolve({ mode: "choice", value: joined, values: vals, info: infoM });
        return;
      }
      const o = sel.options && sel.options[sel.selectedIndex];
      if (!o) return;
      const t = String(o.text || o.label || o.value || "").replace(/\s+/g, " ").trim();
      if (!t || o.value === "" || PLACEHOLDER_RX.test(t)) return;
      if (t === lastSent) return; lastSent = t; self.picks.push(t);
      const info = nativeInfo(sel, self.o.type);
      if (info.short) self.o.onResolve({ mode: "choice", value: t, info: info });
    };
    const onWin = function () { setTimeout(read, 250); };
    sel.addEventListener("change", read); sel.addEventListener("input", read); sel.addEventListener("blur", read); window.addEventListener("focus", onWin);
    this._nativeOff = function () { document.removeEventListener("visibilitychange", onWin); sel.removeEventListener("change", read); sel.removeEventListener("input", read); sel.removeEventListener("blur", read); window.removeEventListener("focus", onWin); };
    this.timers.push(setTimeout(function () { self.end("timeout"); }, 120000));
    if (this.o.onOpen) this.o.onOpen(this.info);
    this.log("POPUP detected: native select options=" + this.info.count + " short=" + this.info.short);
    // a select with ONE value: opening it can only mean choosing that value (the system dialog fires no change when the same value is
    // picked again, so nothing else would ever tell us)
    if (this.info.count === 1 && this.info.short) setTimeout(read, 0);
    // the dialog closing is a signal too: the page becomes visible / focused again, or the next touch lands on the page
    document.addEventListener("visibilitychange", onWin);
  };
  // who does this tap belong to? "popup" (inside the open list), "host" (the control again), or null (outside: not ours)
  Session.prototype.listClosed = function (path) {
    try {
      if (this.state !== "open" || !this.info || this.multi || this.o.native || !this.picks.length || !this.info.rows.length) return false;
      const host = this.host, rows = this.info.rows;
      if (path.some(function (n) { return n === host || rows.indexOf(n) >= 0; })) return false;   // the control again, or a row
      const showing = function (r) {
        if (!r.isConnected || !visible(r)) return false;
        for (let q = r; q && q.nodeType === 1; q = q.parentElement) if (getComputedStyle(q).opacity === "0") return false;
        const b = r.getBoundingClientRect(), x = b.left + b.width / 2, y = b.top + b.height / 2;
        if (b.width < 2 || b.height < 2 || x < 0 || y < 0 || x > window.innerWidth || y > window.innerHeight) return false;
        const hit = r.ownerDocument.elementFromPoint(x, y);
        // the row itself (or its list box, when the row takes no pointer). NOT any ancestor: behind a list that went invisible lies the page
        return !!hit && (hit === r || r.contains(hit) || hit === r.parentElement);
      };
      if (rows.some(showing)) return false;
      // a list that redraws its rows (search, index letter) is still open: rows that LOOK like the old ones are showing. Other things that
      // the wrapper holds (the buttons of a login box) are not rows of this list, whatever was taken for the list's root
      const first = rows[0], rowSig = sigOf(first), boxSig = sigOf(first.parentElement || first);
      const again = first.ownerDocument.querySelectorAll(first.tagName.toLowerCase());
      for (let i = 0; i < again.length && i < 3000; i++) {
        const c = again[i];
        if (sigOf(c) === rowSig && c.parentElement && sigOf(c.parentElement) === boxSig && rowText(c) && showing(c)) return false;
      }
      // a search that matched nothing: its own search box is still up (a phone / number box is never that)
      const q = this.info.search;
      if (q && q.isConnected && !/^(tel|number)$/i.test(q.type || "") && showing(q)) return false;
      return true;
    } catch (_) { return false; }
  };
  // the page redraws the control when it opens or after a pick (React): it is still the same control, in the same place
  Session.prototype._follow = function () {
    try {
      const h = this.host, a = this.anchor;
      if (!a || this.o.native || h.isConnected || !a.parent.isConnected) return;
      const n = a.parent.children[a.index];
      if (n && sigOf(n) === a.sig) { this.host = n; this.ctx.host = n; }
    } catch (_) {}
  };
  Session.prototype.owner = function (path) {
    if (this.dead) return null;
    this._follow();
    // v48: a value was picked and the list is GONE (hidden, emptied, scrolled away, or the page redrew the control): the dropdown is over, so
    // the phone box and the button after it are ordinary steps, whatever wrapper (or whole page) had been taken for the list (zomato)
    if (this.listClosed(path)) { this.end("the list has closed"); return null; }
    // v46: the list is drawn INSIDE the control's own wrapper (<div class=relative> holding the box and the list): a tap on a row is a tap in the
    // popup, not on "the dropdown control again". The popup root (and the sheet around a Cancel / Set picker) wins over the host.
    let inPopup = false;
    try {
      if (this.state === "open" && this.info && !this.o.page) {
        const roots = [this.info.root, this.info.sheet].filter(function (x) { return !!x && x.isConnected; });
        for (let i = 0; i < path.length && !inPopup; i++) for (let k = 0; k < roots.length; k++) if (path[i] === roots[k] || roots[k].contains(path[i])) { inPopup = !(roots[k].contains(this.host)); break; }
      }
    } catch (_) {}
    try {
      if (!inPopup && !this.o.native && !this.o.page && this.host.contains && path[0] !== this.host && this.host.contains(path[0])) {
        const inf = popupContaining(path[0], Object.assign({}, this.ctx, { quiet: true }));
        if (inf && inf.root !== this.host && this.host.contains(inf.root) && floatingOf(inf.root)) { this._adopt(inf); inPopup = true; }
      }
    } catch (_) {}
    if (!inPopup) for (let i = 0; i < path.length; i++) {
      const n = path[i];
      if (n === this.host || (this.host.contains && this.host.contains(n)) || controlOf(n) === this.host) return "host";
    }
    if (inPopup) return "popup";
    if (this.o.native) return null;
    if (this.state === "arming") {
      // the popup may have opened since the last look
      const inf = popupContaining(path[0], this.ctx);
      if (inf) { this._adopt(inf); }
    }
    if (this.state === "open" && this.info && !this.o.page && !this.info.root.isConnected) this._rerendered();
    if (this.state === "open" && this.info) {
      // the screen moved on (a "Next" view with phone / code boxes): the popup is gone, whatever it was
      if (!this.o.page && textFields(this.info.root).length >= 2 && !floatingOf(this.info.root)) { this.end("the view became a form"); return null; }
      // a text box inside the popup is its search box or it is a field of its own; only the search box belongs to the list
      const fld = path[0] && path[0].closest && path[0].closest("input,textarea,[contenteditable=true]");
      const isField = !!fld && isTextBox(fld) && fld !== searchIn(this.info.root, this.host);
      if (this.o.page) return isField && textFields(document.body).length >= 2 ? null : "popup";
      for (let i = 0; i < path.length; i++) if (path[i] === this.info.root || this.info.root.contains(path[i])) { if (isField && textFields(this.info.root).length >= 2) return null; return "popup"; }
    }
    // the tap is on a row of a list next to / replacing the control that the scan did not (or wrongly) adopt: still a value of its list
    if (this.state === "arming" || this.state === "open") {
      const inf = listAround(path[0], this.host, { startHref: this.startHref, type: this.o.type });
      if (inf) {
        this.log("POPUP found from the tapped row: rows=" + inf.rows.length + " short=" + inf.short);
        if (this.state === "arming") this._adopt(inf); else this.info = inf;
        return "popup";
      }
    }
    return null;
  };
  // a tap inside the popup: a row picks, anything else (search box, index letter, close) is consumed and adds nothing
  Session.prototype.tap = function (path) {
    const info = popupInfo(this.info.root, Object.assign({}, this.ctx, { quiet: true, page: this.o.page })) || this.info;
    this.info = info;
    let row = null;
    for (let i = 0; i < path.length && !row; i++) row = info.rows.find(function (r) { return r === path[i] || r.contains(path[i]); }) || null;
    if (!row) {
      // the padding of a row whose text sits in an inner element
      for (let i = 0; i < path.length && !row; i++) { const n = path[i]; if (info.rows.length && n.tagName === info.rows[0].tagName && n.parentElement === info.rows[0].parentElement && n !== info.root && rowText(n)) row = n; }
    }
    if (!row) return { row: null };
    const t = rowText(row);
    if (!t || PLACEHOLDER_RX.test(t)) return { row: row, value: "" };
    // one physical tap arrives as pointerup, touchend and click: it is ONE pick
    const now = Date.now();
    if (this.lastPick === t && now - this.lastPickAt < 800) return { row: row, value: t };
    this.lastPick = t; this.lastPickAt = now;
    this.picks.push(t);
    // a short list: the pick is the choice. A list that takes SEVERAL values (tags / ticks / aria-multiselectable) is a multi-choice however
    // long it is. A single-pick long list: the step stays a field and the pick adds nothing
    if (info.short || this.multi || multiEvidence(info, this.host, "", "")) this._pick(t, info, row);
    else {
      this.log("long list: pick \"" + t + "\" adds nothing (rows=" + Math.max(info.rows.length, info.count) + " scroll=" + info.scroll + " search=" + !!info.search + ")");
      this._longPick(t, info);
    }
    return { row: row, value: t };
  };
  // ONE pick. A single-pick control keeps only the last value (a new pick REPLACES it). A multi-pick control (tags, ticks, aria-multiselectable)
  // keeps every value: a new pick is ADDED, and picking a value again takes it away. Never a new step, whatever the kind.
  // What one control has been given so far, across sessions: a list that CLOSES after every pick (select2 multiple) starts a new session
  // for each pick, so "the control now shows both values" has to be judged against the picks of the earlier sessions.
  const HOSTMEMO = new WeakMap();
  Session.prototype._memo = function () {
    let e = HOSTMEMO.get(this.host);
    if (!e) { e = { picks: [], multi: false }; try { HOSTMEMO.set(this.host, e); } catch (_) {} }
    return e;
  };
  Session.prototype._pick = function (t, info, row) {
    const self = this, E = this._memo(), emit = function (list) { E.picks = list.slice(); self.o.onResolve({ mode: "choice", value: list.join(SEP), values: list.slice(), info: info }); };
    const prev = this.last || (E.picks.length ? E.picks[E.picks.length - 1] : ""); this.last = t;
    const has = function (list, v) { return list.some(function (x) { return norm(x) === norm(v); }); };
    if (E.multi && !this.multi) { this.multi = true; this.sel = E.picks.slice(); }
    if (this.multi) {
      if (has(this.sel, t)) this.sel = this.sel.filter(function (x) { return norm(x) !== norm(t); });
      else this.sel.push(t);
      if (this.sel.length) emit(this.sel);
      return;
    }
    // what was picked before this one, in the order it was picked (the control may only now show that it takes several)
    const mine = this.picks, before = E.picks.filter(function (x) { return !has(mine, x); }).concat(mine)
      .filter(function (x, i, a) { return a.indexOf(x) === i && norm(x) !== norm(t); });
    const structural = multiEvidence(info, this.host, "", "");
    this.sel = structural ? before.concat([t]) : [t];
    emit(this.sel);
    if (structural) { this.multi = true; E.multi = true; return; }
    if (prev && norm(prev) !== norm(t)) {
      // not tied to this session: the list may close the moment the pick is made
      setTimeout(function () {
        if (self.multi || E.multi) return;
        if (multiEvidence(self.info || info, self.host, prev, t)) { self.multi = true; E.multi = true; self.sel = before.concat([t]); emit(self.sel); self.log("multi-pick control: values " + self.sel.join(" + ")); }
      }, 300);
    }
  };
  // a long list: nothing is recorded for ONE pick. If a SECOND, different pick leaves BOTH values in the control (tags, "Alabama, Alaska"),
  // the control takes several values: from then on it is a multi-choice that holds all the picks.
  Session.prototype._longPick = function (t, info) {
    const self = this, E = this._memo();
    const has = function (v) { return E.picks.some(function (x) { return norm(x) === norm(v); }); };
    const prev = E.picks.length ? E.picks[E.picks.length - 1] : ""; this.lastLong = t;
    if (!has(t)) E.picks.push(t);
    const emitAll = function () { self.o.onResolve({ mode: "choice", value: E.picks.join(SEP), values: E.picks.slice(), info: self.info || info }); };
    if (E.multi) { this.multi = true; this.sel = E.picks.slice(); emitAll(); return; }
    if (!prev || norm(prev) === norm(t)) return;
    setTimeout(function () {
      if (E.multi) return;
      if (multiEvidence(self.info || info, self.host, prev, t)) {
        E.multi = true; self.multi = true; self.sel = E.picks.slice();
        self.log("multi-pick control (long list): values " + self.sel.join(" + "));
        emitAll();
      }
    }, 350);
  };
  Session.prototype.end = function (reason) {
    if (this.dead) return; this.dead = true;
    try { if (this.obs) this.obs.disconnect(); } catch (_) {}
    this.timers.forEach(clearTimeout);
    if (this._nativeOff) this._nativeOff();
    this.log("session end (" + reason + ") picks=" + this.picks.length);
    if (this.o.onEnd) this.o.onEnd(reason, this.state === "open" || this.picks.length > 0);
  };
  function nativeInfo(sel, pickerType) {
    const opts = Array.prototype.filter.call(sel.options || [], function (o) { const t = String(o.text || o.label || "").trim(); return t && o.value !== "" && !PLACEHOLDER_RX.test(t); });
    const info = { root: sel, rows: opts, count: opts.length, scroll: false, search: null, type: "" };
    info.type = listType(opts);
    info.short = opts.length >= 1 && (opts.length <= MAX_CHOICE || isShort(info, pickerType));
    return info;
  }

  // ------------------------------------------------------------------ replay: the same model, used by the executor
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  // after the control was tapped: wait for the popup the recorder would have detected
  async function waitPopup(host, o, timeoutMs) {
    o = o || {}; const ctx = { host: host, pickerType: o.type, log: o.log, quiet: true };
    const end = Date.now() + (timeoutMs || 2500);
    while (Date.now() < end) {
      const list = scanPopups(ctx);
      if (list.length) return list[0];
      if (location.href !== o.startHref || !visible(host)) { const inf = popupInfo(document.body, Object.assign({}, ctx, { page: true })); if (inf) return inf; }
      await sleep(120);
    }
    return null;
  }
  // the row whose normalized text equals the wanted value; failing that the best containing match
  function findRow(info, wanted) {
    const w = norm(wanted); if (!w) return null;
    const rows = info.rows;
    let hit = rows.find(function (r) { return norm(rowText(r)) === w; });
    if (!hit) hit = rows.find(function (r) { const t = norm(rowText(r)); return t.indexOf(w) === 0 || t.indexOf(" " + w) >= 0 || w.indexOf(t) === 0 && t.length > 2; });
    return hit || null;
  }

  g.__ddgDD = {
    MAX_CHOICE: MAX_CHOICE, dataListRow: dataListRow, textOf: textOf, rowText: rowText, norm: norm, visible: visible, tokensOf: tokensOf, dateRow: dateRow, isRealLink: isRealLink, isTextBox: isTextBox,
    PLACEHOLDER_RX: PLACEHOLDER_RX, SEARCHY: SEARCHY, controlOf: controlOf, isCandidate: isCandidate, valueOf: valueOf, rowsOf: rowsOf, listType: listType,
    popupInfo: popupInfo, isShort: isShort, scanPopups: scanPopups, popupContaining: popupContaining, nativeInfo: nativeInfo,
    Session: Session, SEP: SEP, listAround: listAround, multiEvidence: multiEvidence, waitPopup: waitPopup, findRow: findRow, searchIn: searchIn, COUNTRY_NAMES: COUNTRY_NAMES_SET,
  };
})(typeof window !== "undefined" ? window : globalThis);
