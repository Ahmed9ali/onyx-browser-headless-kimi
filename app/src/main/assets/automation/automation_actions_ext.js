/*
 * Onyx Automation Actions Extension v1
 * ------------------------------------------------------------
 * Adds Scrapling-style generic actions to the existing executor.
 * Injected AFTER automation_executor.js. Unknown executor kinds are
 * delegated here by a 3-line patch in local() (see INTEGRATION_GUIDE.md).
 *
 *   window.__onyxExt.run(kind, params) -> Promise<JSON string>
 *       kind = ExtractText | ExtractAll | ExtractAttribute | EvalJs |
 *              WaitForSelector | WaitForText | ScrollTo | ScrollBottom
 */
(function () {
  "use strict";
  var g = globalThis;
  if (g.__onyxExt) return;

  function J(o) { return JSON.stringify(o); }
  function safe(fn, fb) { try { return fn(); } catch (e) { return fb; } }

  function byCss(sel, many) {
    return safe(function () {
      if (many) return Array.prototype.slice.call(document.querySelectorAll(sel));
      var el = document.querySelector(sel);
      return el ? [el] : [];
    }, []);
  }
  function byXp(xp, many) {
    return safe(function () {
      var out = [];
      if (many) {
        var it = document.evaluate(xp, document, null, XPathResult.ORDERED_NODE_ITERATOR_TYPE, null);
        var r; while ((r = it.iterateNext())) out.push(r);
      } else {
        var n = document.evaluate(xp, document, null, XPathResult.FIRST_ORDERED_NODE_TYPE, null).singleNodeValue;
        if (n) out.push(n);
      }
      return out;
    }, []);
  }
  function resolve(p) {
    var sel = p.selector || p.css || "";
    if (!sel) return [];
    return (p.selectorKind === "xpath") ? byXp(sel, !!p.many) : byCss(sel, !!p.many);
  }
  function visible(el) {
    if (!el || !el.getBoundingClientRect) return false;
    var r = el.getBoundingClientRect();
    if (r.width === 0 && r.height === 0) return false;
    var st = safe(function () { return getComputedStyle(el); }, null);
    if (st && (st.display === "none" || st.visibility === "hidden")) return false;
    return r.bottom >= 0 && r.right >= 0 && r.top <= (window.innerHeight || 800) && r.left <= (window.innerWidth || 400);
  }
  function fieldOf(el, f) {
    if (!el) return null;
    if (f.attribute) return el.getAttribute(f.attribute);
    var v = safe(function () { return el.innerText; }, "");
    if (!v || !String(v).trim()) v = safe(function () { return el.value; }, "");
    return String(v == null ? "" : v).trim();
  }

  var K = {};

  K.WaitForSelector = function (p) {
    return new Promise(function (res) {
      var t0 = Date.now(), to = p.timeoutMs || 10000;
      (function tick() {
        var els = resolve(p).filter(visible);
        if (els.length) return res(J({ ok: true, count: els.length }));
        if (Date.now() - t0 > to) return res(J({ ok: false, err: "timeout waiting for " + (p.selector || "") }));
        setTimeout(tick, 120);
      })();
    });
  };

  K.WaitForText = function (p) {
    return new Promise(function (res) {
      var t0 = Date.now(), to = p.timeoutMs || 10000, needle = String(p.text || "");
      (function tick() {
        var hay = safe(function () { return document.body ? document.body.innerText : ""; }, "");
        if (hay.indexOf(needle) >= 0) return res(J({ ok: true }));
        if (Date.now() - t0 > to) return res(J({ ok: false, err: "timeout waiting for text: " + needle }));
        setTimeout(tick, 150);
      })();
    });
  };

  K.ExtractAll = K.ExtractText = function (p) {
    var q = Object.assign({}, p, { many: true });
    var els = resolve(q);
    if (p.visibleOnly !== false) els = els.filter(visible);
    if (!els.length) return Promise.resolve(J({ ok: false, err: "no match for " + (p.selector || ""), selector: p.selector || "" }));
    var items = els.map(function (el, i) {
      var o = { index: i, text: safe(function () { return el.innerText; }, "").trim() };
      if (p.attribute || p.attr) o.attribute = el.getAttribute(p.attribute || p.attr);
      if (p.includeHtml) o.html = el.outerHTML;
      if (p.fields) {
        o.fields = {};
        for (var k in p.fields) {
          var f = p.fields[k] || {};
          var fe = safe(function () {
            return (f.selectorKind === "xpath") ? byXp(f.selector, false)[0] : byCss(f.selector, false)[0];
          }, null);
          o.fields[k] = fieldOf(fe, f);
        }
      }
      return o;
    });
    return Promise.resolve(J({ ok: true, count: items.length, items: items }));
  };

  K.ExtractAttribute = function (p) {
    p = Object.assign({}, p, { many: false });
    var el = resolve(p)[0];
    if (!el) return Promise.resolve(J({ ok: false, err: "no match for " + (p.selector || "") }));
    return Promise.resolve(J({ ok: true, value: el.getAttribute(p.attribute || p.attr || "") }));
  };

  K.EvalJs = function (p) {
    return new Promise(function (res) {
      var done = false, to = setTimeout(function () {
        if (!done) { done = true; res(J({ ok: false, err: "EvalJs timeout" })); }
      }, p.timeoutMs || 5000);
      Promise.resolve().then(function () {
        return (new Function('"use strict"; return (' + String(p.js || "null") + ');'))();
      }).then(function (v) {
        if (done) return; done = true; clearTimeout(to);
        var s; try { s = (typeof v === "string") ? v : JSON.stringify(v); } catch (e) { s = String(v); }
        res(J({ ok: true, value: s }));
      }, function (e) {
        if (done) return; done = true; clearTimeout(to);
        res(J({ ok: false, err: "EvalJs error: " + (e && e.message ? e.message : e) }));
      });
    });
  };

  K.ScrollTo = function (p) {
    return new Promise(function (res) {
      var el = resolve(Object.assign({}, p, { many: false }))[0];
      if (el) safe(function () { el.scrollIntoView({ block: "center" }); });
      setTimeout(function () { res(J({ ok: !!el })); }, 60);
    });
  };

  K.ScrollBottom = function (p) {
    return new Promise(function (res) {
      var times = p.times || 1, i = 0;
      (function step() {
        safe(function () { window.scrollTo(0, document.body.scrollHeight); });
        if (++i >= times) return res(J({ ok: true }));
        setTimeout(step, p.pauseMs || 400);
      })();
    });
  };

  g.__onyxExt = {
    version: "o1",
    handles: function (kind) { return Object.prototype.hasOwnProperty.call(K, kind); },
    run: function (kind, p) {
      if (!K[kind]) return Promise.resolve(J({ ok: false, err: "unknown ext kind " + kind }));
      return Promise.resolve(K[kind](p || {}));
    }
  };
})();
