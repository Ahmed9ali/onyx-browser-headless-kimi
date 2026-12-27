// Headless-browser test harness for the automation recorder + dropdown module.
// Real Chromium with touch taps; a tiny "engine simulator" plays the part of AutomationEngine.kt (one step per fid, Update ops,
// session store, acks). It models the Kotlin rules described in AutomationEngine.kt; it is NOT the Kotlin code itself.
const http = require("http"), fs = require("fs"), path = require("path");
const { chromium, devices } = require("playwright");
const ASSETS = path.join(__dirname, "../../app/src/main/assets/automation");
const FIX = path.join(__dirname, "fixtures");
const EXEC = ["automation_dropdown.js", "automation_executor.js"].map(f => fs.readFileSync(path.join(ASSETS, f), "utf8")).join("\n;\n");
const INJECT = (process.env.INJECT_FILES ? process.env.INJECT_FILES.split(",") : ["automation_dropdown.js", "automation_recorder.js"]).map(f => fs.readFileSync(path.join(ASSETS, f), "utf8")).join("\n;\n");

class EngineSim {
  constructor() { this.steps = []; this.pending = null; this.log = []; this.alias = {}; }
  reset() { this.steps = []; this.pending = null; this.log = []; this.alias = {}; }
  summary() { return this.steps.map(s => (s.kind === "ClickNext" ? "click" : s.type) + (s.value ? "=" + s.value : "")); }
  handle(o) {
    if (process.env.TRACE) console.log('   [engine]', o.kind, o.op || '', o.fid, o.type || o.looksLike || '', (o.url||'').slice(-14));
    if (o.fid && this.alias[o.fid]) o = { ...o, fid: this.alias[o.fid] };   // a capture dropped as "same dropdown" speaks for the step it duplicated
    if (o.kind === "Session") {
      if (o.op === "open") this.pending = { fid: o.fid, type: o.type, url: o.url, css: o.css, at: Date.now() };
      else if (this.pending && this.pending.fid === o.fid) this.pending = null;
      return [true, "pending session"];
    }
    if (o.kind === "Update") {
      const st = this.steps.find(s => s.fid === o.fid);
      if (!st) { this.log.push("update for unknown fid " + o.fid); return [false, "no step for this fid"]; }
      if (o.op === "choice") { st.kind = "Field"; st.type = "choice"; st.value = o.chosen; if (this.pending && this.pending.fid === o.fid) this.pending = null; }
      else if (o.op === "retype") { st.kind = "Field"; st.type = o.fieldType; (st.retypes = st.retypes || []).push(o.fieldType); }
      return [true, "updated"];
    }
    if (this.steps.some(s => s.fid === o.fid)) return [false, "same dropdown"];
    // the same dropdown again (e.g. on a fresh document): same type, same frame + selector -> it is that step, no new one
    const DD = /^(country|countryCode|state|city|currency)$/;
    const dup = o.kind === "Field" && DD.test(o.looksLike || "") && this.steps.find(s => s.css === o.cssSelector && s.frame === (o.frameHost || "") && s.type.replace(/\d+$/, "") === o.looksLike);
    if (dup) { this.alias[o.fid] = dup.fid; return [false, "same dropdown"]; }
    this.steps.push({ css: o.cssSelector, frame: o.frameHost || "", fid: o.fid, kind: o.kind, type: o.kind === "Field" ? (o.looksLike || "unknown") : "click", label: o.displayLabel, value: o.kind === "Field" && o.chosen ? o.chosen : "" });
    return [true, "recorded"];
  }
  pendingFor(url) {
    const p = this.pending;
    if (!p) return "";
    if (Date.now() - p.at > 45000) { this.pending = null; return ""; }
    if (p.url === url) { this.pending = null; return ""; }   // back on the opener page: the session is over
    return JSON.stringify(p);
  }
}

async function startServer(sim) {
  const server = http.createServer((req, res) => {
    const u = new URL(req.url, "http://x");
    if (u.pathname === "/__event") { let b = ""; req.on("data", d => b += d); req.on("end", () => { res.setHeader("Access-Control-Allow-Origin", "*"); res.end(JSON.stringify(sim.handle(JSON.parse(b)))); }); return; }
    // the app's bridge is one ordered queue: the answer comes after the page's last keepalive POST has been handled
    if (u.pathname === "/__pending") { res.setHeader("Access-Control-Allow-Origin", "*"); setTimeout(() => res.end(sim.pendingFor(u.searchParams.get("url") || "")), 150); return; }
    const f = path.join(FIX, u.pathname === "/" ? "index.html" : u.pathname.slice(1));
    if (!f.startsWith(FIX) || !fs.existsSync(f)) { res.statusCode = 404; res.end("nf"); return; }
    res.setHeader("Content-Type", f.endsWith(".js") ? "text/javascript" : "text/html"); res.end(fs.readFileSync(f, "utf8").replace(/PORTX/g, String(server.address().port)));
  });
  await new Promise(r => server.listen(0, "127.0.0.1", r));
  return { server, port: server.address().port };
}

async function open(browser, port, sim, name, opts = {}) {
  const ctx = await browser.newContext({ ...devices["Pixel 5"], ...(opts.ctx || {}) });
  const page = await ctx.newPage();
  const errors = []; page.on("pageerror", e => errors.push(String(e))); page.on("console", m => { if (m.type() === "error") errors.push(m.text()); if (opts.verbose || process.env.VERBOSE) console.log("   [page]", m.text().slice(0, 160)); });
  const origin = "http://127.0.0.1:" + port;
  await page.addInitScript(`window.AutomationBridge = { onElementRecorded: function (j) { try { fetch("${origin}/__event", { method: "POST", body: j, keepalive: true }); return true; } catch (e) { return false; } }, pendingSession: function (url) { try { var x = new XMLHttpRequest(); x.open("GET", "${origin}/__pending?url=" + encodeURIComponent(url), false); x.send(); return x.responseText || ""; } catch (e) { return ""; } } };`);
  if (!opts.plain) { const code = opts.exec ? EXEC : INJECT; await page.addInitScript(opts.topOnly ? "if (window.top === window) {" + code + "\n}" : code); }   // topOnly: like the app, where about:srcdoc frames get no document-start script
  // the app polls the recorder: drain the top page's outbox, run each event through the engine, ack it
  let polling = true;
  const poll = (async () => {
    while (polling) {
      try {
        const raw = await page.mainFrame().evaluate(() => window.__automationRecorderDrain && window.__automationRecorderDrain());
        if (raw) for (const ev of JSON.parse(raw)) {
          const [ok, msg] = sim.handle(ev);
          await page.mainFrame().evaluate(([s, o, m]) => window.__automationRecorderAck && window.__automationRecorderAck(s, o, m), [ev.seq, ok, msg]).catch(() => {});
        }
      } catch (_) {}
      await new Promise(r => setTimeout(r, 40));
    }
  })();
  await page.goto(origin + "/" + name);
  await page.waitForTimeout(250);
  const api = {
    page, errors, origin,
    async tap(target, frame) {
      const f = frame || page;
      const loc = typeof target === "string" ? f.locator(target).first() : target;
      await loc.scrollIntoViewIfNeeded().catch(() => {});
      const b = await loc.boundingBox();
      if (!b) throw new Error("no box for " + target);
      await page.touchscreen.tap(b.x + b.width / 2, b.y + b.height / 2);
      await page.waitForTimeout(opts.settle || 350);
    },
    async exec(kind, params) { return JSON.parse(await page.evaluate(([k, p]) => window.__ddgExec.run(k, p, ""), [kind, params])); },
    async wait(ms) { await page.waitForTimeout(ms); },
    async close() { polling = false; await poll; await ctx.close(); },
  };
  return api;
}

async function run(tests, filter) {
  const sim = new EngineSim();
  const { server, port } = await startServer(sim);
  const browser = await chromium.launch();
  let pass = 0, fail = 0; const failures = [];
  for (const t of tests) {
    if (filter && !t.name.includes(filter)) continue;
    sim.reset();
    let t0 = Date.now(), err = null;
    const env = { open: (name, o) => open(browser, port, sim, name, o), sim, port };
    try { await t.fn(env); } catch (e) { err = e; }
    const dt = Date.now() - t0;
    if (err) { fail++; failures.push(t.name); console.log("FAIL  " + t.name + "  (" + dt + " ms)\n      " + String(err.message).split("\n").join("\n      ") + "\n      steps: " + JSON.stringify(sim.summary())); }
    else { pass++; console.log("ok    " + t.name + "  (" + dt + " ms)  steps: " + JSON.stringify(sim.summary())); }
  }
  await browser.close(); server.close();
  console.log("\n" + pass + " passed, " + fail + " failed");
  process.exit(fail ? 1 : 0);
}
function expectSteps(sim, want, errors) {
  const got = sim.summary();
  const bad = got.length !== want.length || want.some((w, i) => !(w instanceof RegExp ? w.test(got[i]) : got[i] === w));
  if (bad) throw new Error("expected steps " + want.map(String).join(", ") + "\n      got      " + JSON.stringify(got));
  if (errors && errors.length) throw new Error("page errors: " + errors.join(" | "));
}
module.exports = { run, expectSteps };
