// node run.js [filter]   - every case of the dropdown model, in a real Chromium with touch taps
const { run, expectSteps } = require("./harness");
const T = [];
const test = (name, fn) => T.push({ name, fn });
const fin = async (p, sim, want) => { await p.wait(900); expectSteps(sim, want, p.errors); await p.close(); };

// ---- native <select>: 10 values -> choice, 11 -> field
test("native select, 10 options: pick -> ONE choice; picking again updates it", async ({ open, sim }) => {
  const p = await open("select10.html");
  await p.tap("#c"); await p.page.selectOption("#c", "Country3"); await p.wait(500);
  await p.page.selectOption("#c", "Country7"); await p.wait(500);
  await fin(p, sim, ["choice=Country7"]);
});
test("native select, 10 options: the already-selected value picked again still counts", async ({ open, sim }) => {
  const p = await open("select10.html");
  await p.page.selectOption("#c", "Country2"); await p.tap("#c");   // selected before the recorder looked at it
  await p.page.evaluate(() => { const s = document.getElementById("c"); s.blur(); s.dispatchEvent(new Event("blur")); }); await p.wait(500);
  await fin(p, sim, ["choice=Country2"]);
});
test("native select, 11 options: stays a country field (nothing becomes a choice)", async ({ open, sim }) => {
  const p = await open("select11.html");
  await p.tap("#c"); await p.page.selectOption("#c", "Country4"); await p.wait(500);
  await fin(p, sim, ["country"]);
});
// ---- custom popups
test("custom popup that opens on mousedown (4 rows): choice; reopening + picking again = same step, last value", async ({ open, sim }) => {
  const p = await open("mousedown.html");
  await p.tap("#t"); await p.tap("text=Pro");
  await p.wait(1700); await p.tap("#t"); await p.tap("text=Team");
  await fin(p, sim, ["choice=Team"]);
});
test("short list opened and nothing picked: stays a field; the next tap elsewhere is NOT swallowed", async ({ open, sim }) => {
  const p = await open("mousedown.html");
  await p.tap("#t"); await p.tap("#next");
  await fin(p, sim, [/^(unknown|text|choice|click)/, "click"]);
});
test("batery: Country (5 values) = choice, Currency (2 values INR/BDT) = choice BDT", async ({ open, sim }) => {
  const p = await open("batery.html");
  await p.tap("#ctry"); await p.tap("text=Nepal");
  await p.tap("#cur"); await p.tap("text=BDT");
  await fin(p, sim, ["choice=Nepal", "choice=BDT"]);
});
test("demoqa react-select: State = choice, City = choice, Submit is a normal click", async ({ open, sim }) => {
  const p = await open("reactselect.html");
  await p.tap("#state"); await p.tap("text=Uttar Pradesh");
  await p.tap("#city"); await p.tap("text=Lucknow");
  await p.tap("#submit");
  await fin(p, sim, ["choice=Uttar Pradesh", "choice=Lucknow", "click"]);
});
test("demoqa (real react-select DOM: per-option class hashes, absolute menu, fixed ad links): State and City are choices", async ({ open, sim }) => {
  const p = await open("reactselect2.html");
  await p.tap("#state"); await p.tap("text=Haryana");
  await p.tap("#city"); await p.tap("text=Panipat");
  await p.tap("#submit");
  await fin(p, sim, ["choice=Haryana", "choice=Panipat", "click"]);
});
test("smshubs: select with ONE value (+60), opened, nothing to change: it is a CHOICE of +60, Phone follows", async ({ open, sim }) => {
  const p = await open("smshubs1.html");
  await p.tap("#cc"); await p.wait(700); await p.tap("#ph");
  await fin(p, sim, ["choice=+60", "phone"]);
});
test("vk: flag-only button, full-page list of flag+name+'+NN' rows with search: Country Code field + Phone", async ({ open, sim }) => {
  const p = await open("vk.html");
  await p.tap("#flag"); await p.wait(500); await p.tap("#q"); await p.tap("text=Chad"); await p.wait(500); await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("bigmodel: '+86' button away from the phone box, list rows are Chinese names without codes: Country Code + Phone", async ({ open, sim }) => {
  const p = await open("bigmodel2.html");
  await p.tap("#cc"); await p.wait(500); await p.tap("text=智利"); await p.wait(500); await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("nerdwallet variant: list rows are real links inside a <form>: still ONE Country Code + Phone", async ({ open, sim }) => {
  const p = await open("newdoc2.html");
  await p.tap("#cc"); await p.page.waitForURL("**/list2.html"); await p.wait(900);
  await p.tap("#q"); await p.tap("text=Chile"); await p.page.waitForURL("**/newdoc2.html"); await p.wait(900);
  await p.tap("#cc"); await p.page.waitForURL("**/list2.html"); await p.wait(900);
  await p.tap("text=Chad"); await p.page.waitForURL("**/newdoc2.html"); await p.wait(900);
  await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("bigmodel real shape: '+86' is a readonly input inside a select box, list of Chinese names", async ({ open, sim }) => {
  const p = await open("bigmodel3.html");
  await p.tap("#cc svg"); await p.wait(500); await p.tap("text=智利"); await p.wait(500); await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("demoqa with the REAL react-select 3 bundle: State and City picks are choices", async ({ open, sim }) => {
  const p = await open("reactselect3.html");
  await p.tap("#state"); await p.wait(400); await p.tap("text=Haryana"); await p.wait(500);
  await p.tap("#city"); await p.wait(400); await p.tap("text=Panipat"); await p.wait(500);
  await p.tap("#submit");
  await fin(p, sim, ["choice=Haryana", "choice=Panipat", "click"]);
});
test("demoqa order: fields above first, THEN State and City: picks never become dob2 / dob3 fields", async ({ open, sim }) => {
  const p = await open("reactselect4.html");
  await p.tap("#mob"); await p.wait(300); await p.tap("#dob"); await p.wait(500);
  await p.tap("#state"); await p.wait(400); await p.tap("text=Haryana"); await p.wait(500);
  await p.tap("#city"); await p.wait(400); await p.tap("text=Panipat"); await p.wait(500);
  await fin(p, sim, ["phone", "dob", "choice=Haryana", "choice=Panipat"]);
});

// ---- v25: picks never become steps, multi-pick, types
test("slow list (opens 2 s after the tap, 2 rows): the row tapped afterwards is still a value, not a step", async ({ open, sim }) => {
  const p = await open("slowlist.html");
  await p.tap("#c"); await p.wait(2600); await p.tap("text=Panipat"); await p.wait(500);
  await fin(p, sim, ["choice=Panipat"]);
});
test("list closes on pointerup, the late click lands under the finger: ONE choice, nothing else", async ({ open, sim }) => {
  const p = await open("closeonup.html");
  await p.tap("#s"); await p.wait(300); await p.tap("text=Haryana"); await p.wait(500);
  await fin(p, sim, ["choice=Haryana"]);
});
test("native <select multiple>: every selected value is ONE choice (not just the last)", async ({ open, sim }) => {
  const p = await open("multisel.html");
  await p.tap("#m"); await p.page.selectOption("#m", ["Python"]); await p.wait(400);
  await p.page.selectOption("#m", ["Python", "Java"]); await p.wait(400);
  await fin(p, sim, ["choice=Python\u2016Java"]);
});
test("custom multi-pick (values stay in the control): picks ADD to one choice; custom single-pick: a new pick REPLACES", async ({ open, sim }) => {
  const p = await open("custommulti.html");
  await p.tap("#mc"); await p.tap("text=Python"); await p.wait(400); await p.tap("text=Go"); await p.wait(600);
  await p.tap("#sc"); await p.tap("text=Pro"); await p.wait(600); await p.tap("#sc"); await p.tap("text=Team"); await p.wait(600);
  await fin(p, sim, ["choice=Python\u2016Go", "choice=Team"]);
});
test("a phone box elsewhere in a big form does not turn an ordinary dropdown into a country code", async ({ open, sim }) => {
  const p = await open("flyxo.html");
  await p.tap("#d1"); await p.tap("text=Aircraft Ownership"); await p.wait(500);
  if ((sim.steps[0].retypes || []).length) throw new Error("the dropdown was retyped as " + sim.steps[0].retypes.join(","));
  await fin(p, sim, ["choice=Aircraft Ownership"]);
});
test("label beats name attribute (Nickname), date placeholders / Start date are dates, a tick wrapper is the checkbox", async ({ open, sim }) => {
  const p = await open("forms2.html");
  await p.tap("#nn"); await p.tap("#dt"); await p.tap("#sd"); await p.tap("#dt"); await p.tap("#wrap"); await p.wait(500);
  await fin(p, sim, ["nickname", /^dob/, /^dob/, /checkbox/]);
});
// ---- long lists
test("sf-express bottom sheet with search: Country field + Country Code field + Phone, no extra steps", async ({ open, sim }) => {
  const p = await open("sheet.html");
  await p.tap("#country"); await p.tap("#q"); await p.tap("text=Brazil");
  await p.wait(600); await p.tap("#code"); await p.tap("#q"); await p.tap("text=Canada +");
  await p.wait(600); await p.tap("#ph");
  await fin(p, sim, ["country", "countryCode", "phone"]);
});
test("bigmodel full-page list with A-Z index: Country Code field + Phone", async ({ open, sim }) => {
  const p = await open("fullpage.html");
  await p.tap("#cc"); await p.tap("#idx div:nth-child(3)"); await p.tap("text=Chad");
  await p.wait(500); await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("bigmodel: opened and closed without picking, the +86 control is still Country Code", async ({ open, sim }) => {
  const p = await open("fullpage.html");
  await p.tap("#cc"); await p.wait(500);
  await fin(p, sim, ["countryCode"]);
});
test("huawei: list replaces the view (SPA), search + 250 rows: ONE country field", async ({ open, sim }) => {
  const p = await open("spa.html");
  await p.tap("#ctry"); await p.tap("#q"); await p.tap("text=Chile");
  await fin(p, sim, ["country"]);
});
test("nerdwallet: the list is a NEW document: Country Code field + Phone (reopening adds nothing)", async ({ open, sim }) => {
  const p = await open("newdoc.html");
  await p.tap("#cc"); await p.page.waitForURL("**/list.html"); await p.wait(900);
  await p.tap("#q"); await p.tap("text=Chile"); await p.page.waitForURL("**/newdoc.html"); await p.wait(900);
  await p.tap("#cc"); await p.page.waitForURL("**/list.html"); await p.wait(900);
  await p.tap("text=Chad"); await p.page.waitForURL("**/newdoc.html"); await p.wait(900);
  await p.tap("#ph");
  await fin(p, sim, ["countryCode", "phone"]);
});
test("zomato: list inside an iframe, flag then +355 text are ONE Country Code step; Phone", async ({ open, sim }) => {
  const p = await open("iframe.html");
  const f = p.page.frames().find(x => x.url().includes("dial.html"));
  await p.tap("#flag", f); await p.wait(1700); await p.tap("#code", f);
  await p.tap("text=Chile", f); await p.wait(700); await p.tap("#dial", f); await p.tap("text=Chad", f); await p.wait(500);
  await p.tap("#ph", f);
  await fin(p, sim, ["countryCode", "phone"]);
});
test("nested iframes (letcode: names in a frame, e-mail in a frame inside it): every field is recorded", async ({ open, sim }) => {
  const p = await open("nestedframes.html");
  await p.wait(800);
  const outer = p.page.frames().find(x => x.url().includes("nestedinner.html"));
  const leaf = p.page.frames().find(x => x.url().includes("nestedleaf.html"));
  need(outer && leaf, "frames not found: " + p.page.frames().map(x => x.url()).join());
  await p.tap("#fn", outer); await p.page.keyboard.type("Ann"); await p.tap("#ln", outer); await p.page.keyboard.type("Lee");
  await p.tap("#em", leaf); await p.page.keyboard.type("a@b.co"); await p.wait(600);
  await fin(p, sim, ["firstName", "lastName", "email"]);
});
test("replay: a field two frames deep (the frame in the middle has the same host) is filled; so is one in the first frame", async ({ open }) => {
  const p = await open("nestedframes.html", { exec: true });
  await p.wait(800);
  const run = (css, w, ft) => p.page.evaluate(([c, v, f]) => window.__ddgExec.run("fill", { id: "", css: c, fieldType: f, wanted: v, tag: "input", name: "" }, "localhost"), [css, w, ft]).then(JSON.parse);
  const a = await run("#fn", "Ann", "firstname"), b = await run("#em", "a@b.co", "email");
  need(a.ok && b.ok, JSON.stringify([a, b]));
  const outer = p.page.frames().find(x => x.url().includes("nestedinner.html")), leaf = p.page.frames().find(x => x.url().includes("nestedleaf.html"));
  const v = [await outer.evaluate(() => document.getElementById("fn").value), await leaf.evaluate(() => document.getElementById("em").value)].join();
  need(v === "Ann,a@b.co", "values: " + v);
  await p.close();
});
test("replay: an input and a native select far below the fold are scrolled into view before they are used (not only buttons)", async ({ open }) => {
  const p = await open("farbelow.html", { exec: true });
  const y0 = await p.page.evaluate(() => window.scrollY);
  const a = await p.exec("fill", { id: "em", css: "#em", fieldType: "email", wanted: "a@b.co", tag: "input", name: "" });
  const y1 = await p.page.evaluate(() => window.scrollY);
  need(a.ok && y1 > y0 + 500, "input: " + JSON.stringify(a) + " scrollY " + y0 + " -> " + y1);
  await p.page.evaluate(() => window.scrollTo(0, 0));
  const b = await p.exec("fill", { id: "pl", css: "#pl", fieldType: "choice", wanted: "C", tag: "select", name: "" });
  const y2 = await p.page.evaluate(() => window.scrollY);
  need(b.ok && y2 > 500, "select: " + JSON.stringify(b) + " scrollY " + y2);
  await p.close();
});
test("a text area labelled Address is an Address field (not Message); Message stays Message; Email address stays Email", async ({ open, sim }) => {
  const p = await open("addrform.html");
  await p.tap("#a"); await p.page.keyboard.type("1 Main St"); await p.tap("#m"); await p.page.keyboard.type("hi"); await p.tap("#e"); await p.page.keyboard.type("a@b.co"); await p.wait(500);
  await fin(p, sim, ["address", "message", "email"]);
});
test("a custom tick box (a span with role=checkbox) beside the words 'I agree to the Terms' is a Terms checkbox", async ({ open, sim }) => {
  const p = await open("agree.html");
  await p.tap("#c1"); await p.wait(500);
  await fin(p, sim, ["termscheckbox"]);
  need(sim.steps[0].label && /agree|terms/i.test(sim.steps[0].label), "label: " + sim.steps[0].label);
});
// ---- v27: the real select2 widget (testmuai): single with search, multiple with search, with disabled options
test("select2: single list of 10 countries with a search box is a CHOICE, not 'Country Input'", async ({ open, sim }) => {
  const p = await open("select2page.html");
  await p.tap("#country + .select2 .select2-selection"); await p.wait(400);
  await p.tap(".select2-results__option:has-text('Japan')"); await p.wait(500);
  const shown = await p.page.evaluate(() => document.getElementById("country").value);
  await fin(p, sim, ["choice=" + shown]);
});
test("select2: multiple list of 50 states: ONE multi-choice holding every pick (not a state field, not a replaced single choice)", async ({ open, sim }) => {
  const p = await open("select2page.html");
  await p.tap("#states + .select2 .select2-selection"); await p.wait(500);
  await p.tap(".select2-results__option:has-text('Washington')"); await p.wait(600);
  if (!(await p.page.locator(".select2-results__option").count())) await p.tap("#states + .select2 .select2-selection");
  await p.tap(".select2-results__option:has-text('West Virginia')"); await p.wait(600);
  if (!(await p.page.locator(".select2-results__option").count())) await p.tap("#states + .select2 .select2-selection");
  await p.tap(".select2-results__option:has-text('Wyoming')"); await p.wait(700);
  await fin(p, sim, ["choice=Washington\u2016West Virginia\u2016Wyoming"]);
});
test("select2: a list with disabled options is a CHOICE and is recorded", async ({ open, sim }) => {
  const p = await open("select2page.html");
  await p.tap("#dis + .select2 .select2-selection"); await p.wait(400);
  await p.tap(".select2-results__option:has-text('Palau')"); await p.wait(500);
  await fin(p, sim, ["choice=Palau"]);
});
test("zomato: country-code list inside an iframe (rows: flag + name + code): picking a row adds NOTHING (one countryCode step)", async ({ open, sim }) => {
  const p = await open("zomatoframe.html");
  await p.wait(700);
  const fr = p.page.frames().find(x => x.url().includes("zomatoinner.html"));
  await p.tap("#sel", fr); await p.wait(500);
  await p.tap(".row:has-text('Angola') .n", fr); await p.wait(700);
  await fin(p, sim, ["countryCode"]);
});
test("nerdwallet: a full-page list of 'Country (+code)' rows that replaces the form: the row tap adds NOTHING (one countryCode step, then the phone box)", async ({ open, sim }) => {
  const p = await open("nwpage.html");
  await p.tap("#op"); await p.wait(700);
  await p.tap("li:nth-child(7) button"); await p.wait(700);
  await p.tap("#ph"); await p.page.keyboard.type("5551234"); await p.wait(500);
  await fin(p, sim, ["countryCode", "phone"]);
});
test("nerdwallet with a client-side route change (URL changes, same document): still one countryCode step", async ({ open, sim }) => {
  const p = await open("nwpage.html?route=1");
  await p.tap("#op"); await p.wait(900);
  await p.tap("li:nth-child(7) button"); await p.wait(900);
  await p.tap("#ph"); await p.page.keyboard.type("5551234"); await p.wait(500);
  await fin(p, sim, ["countryCode", "phone"]);
});
test("flyxo: a custom drop-down of 14 answers (not countries / codes) is a CHOICE named by its question", async ({ open, sim }) => {
  const p = await open("flyxo14.html");
  await p.tap("#c"); await p.wait(500);
  await p.tap("#l div:has-text('Robb Report')"); await p.wait(600);
  await fin(p, sim, ["choice=Robb Report"]);
});
test("expandingtesting: a select of 10 / 20 / 50 / 100 (elements per page) is a choice, never a country code", async ({ open, sim }) => {
  const p = await open("perpage.html");
  await p.tap("#pp"); await p.page.selectOption("#pp", "20"); await p.wait(500);
  await fin(p, sim, ["choice=20"]);
});
test("letcode shadow DOM: an open root, with a CLOSED root inside it, with another CLOSED root inside that: all three fields are recorded", async ({ open, sim }) => {
  const p = await open("closedshadow.html");
  // a real finger at the position of each field (the roots are closed, so the page cannot be asked for them)
  const pos = await p.page.evaluate(() => { const out = []; const hosts = [document.getElementById("a")]; const walk = (h) => { const r = h.shadowRoot || window.__ddgShadow.map.get(h); if (!r) return; r.querySelectorAll("input").forEach((i) => { const b = i.getBoundingClientRect(); out.push([b.x + b.width / 2, b.y + b.height / 2]); }); const inner = r.getElementById("inner"); if (inner) walk(inner); }; walk(hosts[0]); return out; });
  need(pos.length === 3, "positions: " + JSON.stringify(pos));
  for (const [x, y] of pos) { await p.page.touchscreen.tap(x, y); await p.wait(500); await p.page.keyboard.type("ab"); await p.wait(400); }
  await fin(p, sim, ["firstName", "lastName", "email"]);
});
test("replay into a CLOSED shadow root (host chain ' >>> ')", async ({ open }) => {
  const p = await open("closedshadow.html", { exec: true });
  const r = await p.exec("fill", { cssSelector: "#a >>> #inner >>> #inner >>> #email", css: "#a >>> #inner >>> #inner >>> #email", fieldType: "email", wanted: "q@w.er", tag: "input", name: "email" });
  need(r.ok, JSON.stringify(r));
  const v = await p.page.evaluate(() => { const r1 = document.getElementById("a").shadowRoot, r2 = window.__ddgShadow.map.get(r1.getElementById("inner")), r3 = window.__ddgShadow.map.get(r2.getElementById("inner")); return r3.getElementById("email").value; });
  need(v === "q@w.er", "value: " + v);
  await p.close();
});
test("custom list: 10 and 14-ish plain answers = choice, 60 plain values = field, 5 values WITH a search box = choice (v27)", async ({ open, sim }) => {
  let p = await open("list10.html"); await p.tap("#t"); await p.tap("text=Option4"); await p.wait(800); const a = sim.summary(); await p.close(); sim.reset();
  p = await open("list11.html"); await p.tap("#t"); await p.tap("text=Option4"); await p.wait(800); const b = sim.summary(); await p.close(); sim.reset();
  p = await open("list60.html"); await p.tap("#t"); await p.tap("text=Option4"); await p.wait(800); const d = sim.summary(); await p.close(); sim.reset();
  p = await open("searchlist.html"); await p.tap("#t"); await p.tap("text=Option2"); await p.wait(800); const c = sim.summary(); await p.close();
  if (a.join() !== "choice=Option4" || b.join() !== "choice=Option4" || d.join() === "choice=Option4" || c.join() !== "choice=Option2") throw new Error("10 -> " + a + " | 11 -> " + b + " | 60 -> " + d + " | search -> " + c);
});
// ---- things that are NOT dropdowns
test("smshubs: hamburger menu with links: click the menu, click Sign up", async ({ open, sim }) => {
  const p = await open("menu.html");
  await p.tap("#burger"); await p.tap("#signup");
  await fin(p, sim, ["click", "click"]);
});
test("Bootstrap form-control inputs + textarea record normally; Country select (10) = choice", async ({ open, sim }) => {
  const p = await open("bootstrap.html");
  for (const id of ["#name", "#email", "#phone", "#addr"]) { await p.tap(id); await p.wait(1700); }
  await p.tap("#c"); await p.page.selectOption("#c", "Japan"); await p.wait(500);
  await fin(p, sim, [/./, "email", "phone", /./, "choice=Japan"]);
});
test("verification code split over 6 boxes: ONE step", async ({ open, sim }) => {
  const p = await open("otp.html");
  const boxes = p.page.locator(".ob");
  await p.tap(boxes.nth(2)); await p.wait(1700); await p.tap(boxes.nth(4));
  await fin(p, sim, ["otp"]);
});
// ---- replay: the executor uses the same module to open the control, find the popup and click the row
const need = (ok, msg) => { if (!ok) throw new Error(msg); };
test("replay: 2-row currency list -> BDT is clicked and the control shows it", async ({ open }) => {
  const p = await open("batery.html", { exec: true });
  const r = await p.exec("fill", { cssSelector: "#cur", xpath: "//*[@id='cur']", fieldType: "currency", wanted: "BDT", tag: "div" });
  await p.wait(500);
  need(r.ok, "executor said " + JSON.stringify(r)); need((await p.page.textContent("#cur")) === "BDT", "control shows " + (await p.page.textContent("#cur")));
  await p.close();
});
test("replay: react-select State (short list) -> Haryana", async ({ open }) => {
  const p = await open("reactselect.html", { exec: true });
  const r = await p.exec("fill", { cssSelector: "#state", xpath: "//*[@id='state']", fieldType: "state", wanted: "Haryana", tag: "div" });
  await p.wait(500);
  need(r.ok, "executor said " + JSON.stringify(r)); need((await p.page.textContent("#sv")) === "Haryana", "control shows " + (await p.page.textContent("#sv")));
  await p.close();
});
test("replay: bottom sheet with 49 countries and a search box -> Brazil (types in the search box)", async ({ open }) => {
  const p = await open("sheet.html", { exec: true });
  const r = await p.exec("fill", { cssSelector: "#country", xpath: "//*[@id='country']", fieldType: "country", wanted: "Brazil", tag: "div" });
  await p.wait(500);
  need(r.ok, "executor said " + JSON.stringify(r)); need((await p.page.textContent("#country")) === "Brazil", "control shows " + (await p.page.textContent("#country")));
  await p.close();
});
test("replay: full-page list replacing the view (SPA) -> Chile", async ({ open }) => {
  const p = await open("spa.html", { exec: true });
  const r = await p.exec("fill", { cssSelector: "#ctry", xpath: "//*[@id='ctry']", fieldType: "country", wanted: "Chile", tag: "div" });
  await p.wait(500);
  need(r.ok, "executor said " + JSON.stringify(r)); need((await p.page.textContent("#ctry")) === "Chile", "control shows " + (await p.page.textContent("#ctry")));
  await p.close();
});
test("replay: wheels whose hidden date text moves the header but not the drawn wheel: month reaches 12 by real drags and the wheel agrees", async ({ open }) => {
  const p = await open("wheel.html", { exec: true });
  // the app's part of the work: real taps and real finger drags on request of the page script
  const cdp = await p.page.context().newCDPSession(p.page);
  const touch = (type, x, y) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: type === "touchEnd" ? [] : [{ x, y }] });
  let r = await p.exec("fill", { cssSelector: "#cm", xpath: "//*[@id='cm']", fieldType: "dobmonth", wanted: "13/12/1996", tag: "div" });
  for (let i = 0; i < 60 && !r.ok && r.stage === "wheel"; i++) {
    if (r.native) await p.page.touchscreen.tap(r.native.x, r.native.y);
    else if (r.swipe) { const s = r.swipe; await touch("touchStart", s.x, s.y); for (let k = 1; k <= 10; k++) { await touch("touchMove", s.x, s.y + (s.y2 - s.y) * k / 10); await p.wait(16); } await p.wait(120); await touch("touchEnd", s.x, s.y2); }
    await p.wait(400);
    r = await p.exec("fill", { cssSelector: "#cm", xpath: "//*[@id='cm']", fieldType: "dobmonth", wanted: "13/12/1996", tag: "div", skipOpen: true });
  }
  await p.wait(500);
  const st = await p.page.evaluate(() => ({ model: JSON.stringify(model), sel: document.querySelector("#cm .it.sel").textContent, hd: hd.textContent }));
  need(r.ok, "executor said " + JSON.stringify(r) + " " + JSON.stringify(st)); need(st.sel === "12" && model_ok(st), "wheel shows " + JSON.stringify(st));
  await p.close();
});
function model_ok(st) { return /"m":12/.test(st.model); }

// ---- v25 replay: disabled controls, multi-pick, shadow DOM
test("replay: a DISABLED radio and a DISABLED checkbox are set like any other (the radio used to fail)", async ({ open }) => {
  const p = await open("disabled2.html", { exec: true });
  const a = await p.exec("click", { id: "r", css: "#r", labels: ["Disabled radio button"] });
  const b = await p.exec("click", { id: "c", css: "#c", labels: ["Read-only checkbox"] });
  await p.wait(300);
  need(a.ok, "radio: " + JSON.stringify(a)); need(b.ok, "checkbox: " + JSON.stringify(b));
  need(await p.page.evaluate(() => document.getElementById("r").checked), "the disabled radio is not selected");
  need(await p.page.evaluate(() => document.getElementById("c").checked), "the disabled checkbox is not ticked");
  await p.close();
});
test("replay: a multi-pick select gets exactly the recorded values", async ({ open }) => {
  const p = await open("multisel.html", { exec: true });
  await p.page.selectOption("#m", ["C#"]);   // a stale selection that must be cleared
  const a = await p.exec("fill", { id: "m", css: "#m", fieldType: "choice", wanted: "Python", tag: "select", multiIndex: 0 });
  const b = await p.exec("fill", { id: "m", css: "#m", fieldType: "choice", wanted: "Java", tag: "select", multiIndex: 1 });
  need(a.ok && b.ok, JSON.stringify([a, b]));
  const got = await p.page.evaluate(() => Array.from(document.getElementById("m").selectedOptions).map(o => o.text).join(","));
  need(got === "Python,Java", "selected: " + got);
  await p.close();
});
test("shadow DOM: the field inside the shadow root is recorded with its own selector and replayed there, not into the light-DOM field with the same name", async ({ open, sim }) => {
  const p = await open("shadow2.html");
  await p.tap("input[type=email]"); await p.wait(500);
  const st = sim.steps[0]; need(st && /\s>>>\s/.test(st.css), "css " + (st && st.css));
  const css = st.css; await p.close();
  const q = await open("shadow2.html", { exec: true });
  const r = await q.exec("fill", { name: "email", css: css, fieldType: "email", wanted: "a@b.co", tag: "input" });
  need(r.ok, JSON.stringify(r));
  const inner = await q.page.evaluate(() => window.__sr.querySelector("input[name=email]").value);
  const top = await q.page.evaluate(() => document.getElementById("topmail").value);
  need(inner === "a@b.co" && top === "", "inner=" + inner + " top=" + top);
  await q.close();
});

test("a Next button that opens a page of links is a click; the links tapped on that page are clicks, never a 'choice' of Next", async ({ open, sim }) => {
  const p = await open("navnext.html");
  await p.tap("#next"); await p.wait(800); await p.tap("#ph"); await p.wait(400);
  await fin(p, sim, ["click", "click"]);
});

// ---- v26: the regressions and gaps of the 13 new recordings
test("techlistic form: radio groups are ONE choice each (a new option replaces), tick boxes are named by their own words, nothing after a text field is swallowed", async ({ open, sim }) => {
  const p = await open("techlistic.html");
  await p.tap("#fn"); await p.tap("#ln");
  await p.tap("#f"); await p.tap("#m"); await p.tap("#e2"); await p.tap("#e5");
  await p.tap("#p1"); await p.tap("#p2"); await p.tap("#t1"); await p.tap("#t3");
  await p.page.evaluate(() => { document.getElementById("cont").scrollIntoView(); }); await p.tap("#cont"); await p.page.selectOption("#cont", "Europe"); await p.wait(400);
  await p.tap("#btn");
  await p.wait(500);
  const labels = sim.steps.map(s => s.label);
  await fin(p, sim, ["firstName", "lastName", "choice=Male", "choice=5", /checkbox/, /checkbox/, /checkbox/, /checkbox/, "choice=Europe", "click"]);
  const want = [null, null, "Gender", "Years of Experience", "Manual Tester", "Automation Tester", "UFT", "Selenium Webdriver"];
  want.forEach((w, i) => { if (w && labels[i] !== w) throw new Error("step " + (i + 1) + " is labelled \"" + labels[i] + "\", expected \"" + w + "\""); });
});
test("a step the person deleted: its field is recordable again", async ({ open, sim }) => {
  const p = await open("techlistic.html");
  await p.tap("#fn"); await p.wait(400);
  const fid = sim.steps[0].fid; sim.steps = [];
  await p.page.evaluate((f) => window.__automationRecorderForget(f), fid);
  await p.wait(1700); await p.tap("#fn"); await p.wait(500);
  await fin(p, sim, ["firstName"]);
});
test("a 'Next' that shows a screen of pills, then a phone box + code box: Next, the pill and both boxes are ordinary steps, nothing is a 'choice' of Next", async ({ open, sim }) => {
  const p = await open("nextform.html");
  await p.tap("#next"); await p.wait(900); await p.tap("#ph"); await p.wait(900); await p.tap("#phone"); await p.tap("#sms"); await p.wait(500);
  await fin(p, sim, ["click", "click", "phone", /./]);
});
test("the list page arrives AFTER the 1.5 s the recorder waits (slow network): still the control's session, the pick adds nothing", async ({ open, sim }) => {
  const p = await open("newdocslow.html");
  await p.tap("#cc"); await p.page.waitForURL("**/list.html"); await p.wait(900);
  await p.tap("text=Chile"); await p.page.waitForURL("**/newdocslow.html"); await p.wait(900);
  await fin(p, sim, ["countryCode"]);
});
test("replay: a radio group recorded as a choice ticks the recorded OPTION (also '1', and a group without name)", async ({ open }) => {
  const p = await open("techlistic.html", { exec: true });
  const a = await p.exec("fill", { id: "m", css: "#m", fieldType: "choice", wanted: "Female", tag: "input", name: "sex" });
  const b = await p.exec("fill", { id: "e1", css: "#e1", fieldType: "choice", wanted: "5", tag: "input", name: "exp" });
  const c = await p.exec("fill", { id: "e1", css: "#e1", fieldType: "choice", wanted: "9", tag: "input", name: "exp" });
  need(a.ok && b.ok, JSON.stringify([a, b]));
  need(!c.ok, "an option that does not exist must fail, not tick another: " + JSON.stringify(c));
  const st = await p.page.evaluate(() => [document.getElementById("f").checked, document.getElementById("e5").checked, document.getElementById("e1").checked].join());
  need(st === "true,true,false", "checked f,e5,e1 = " + st);
  await p.close();
});
test("replay: a country list written in Chinese (search box knows only local names): the English data value picks the Chinese-named country", async ({ open }) => {
  const p = await open("chinesecountry.html", { exec: true });
  const r = await p.exec("fill", { id: "t", css: "#t", fieldType: "country", wanted: "Australia", tag: "div" });
  need(r.ok, JSON.stringify(r));
  await p.wait(400);
  const v = await p.page.evaluate(() => document.getElementById("t").textContent);
  need(v === new Intl.DisplayNames(["zh-CN"], { type: "region" }).of("AU"), "control shows: " + v);
  await p.close();
});
test("the page re-renders the list container while it is open: the pick is still a value of the list (no extra Country step)", async ({ open, sim }) => {
  const p = await open("rerender.html");
  await p.tap("#cc"); await p.wait(1300); await p.tap("text=Algeria +213"); await p.wait(700);
  await fin(p, sim, ["countryCode"]);
});
test("a LONG list that takes several values (search box, 25 rows, chips): ONE multi-choice with every pick; a long single-pick list still adds nothing", async ({ open, sim }) => {
  const p = await open("longmulti.html?mark=1");
  await p.tap("#bx"); await p.wait(500); await p.tap("text=Alabama"); await p.wait(300); await p.tap("text=Alaska"); await p.wait(300); await p.tap("text=Arizona"); await p.wait(700);
  await fin(p, sim, ["choice=Alabama\u2016Alaska\u2016Arizona"]);
});
test("the same long multi-pick list with NO aria markup: the second pick shows both values in the control, so it becomes a multi-choice", async ({ open, sim }) => {
  const p = await open("longmulti.html");
  await p.tap("#bx"); await p.wait(500); await p.tap("text=Alabama"); await p.wait(400); await p.tap("text=Alaska"); await p.wait(800); await p.tap("text=Arizona"); await p.wait(700);
  await fin(p, sim, ["choice=Alabama\u2016Alaska\u2016Arizona"]);
});
test("native select of 6 values, 2 of them DISABLED (Guam): it is a CHOICE that remembers the pick; a disabled option is still part of the list", async ({ open, sim }) => {
  const p = await open("disabledopts.html");
  await p.tap("#ctry"); await p.page.selectOption("#ctry", "Northern Mariana Islands"); await p.wait(600);
  await fin(p, sim, ["choice=Northern Mariana Islands"]);
});

// ---- v38: the whole testmuai page in one go: country (blank first row), states, a SECOND "Select Country", native select with equal option values
test("testmuai: country list (blank first row) = choice, states = ONE multi-choice from the first pick, the 2nd 'Select Country' is its own step", async ({ open, sim }) => {
  const p = await open("testmuai.html"); await p.wait(700);   // the select2 stylesheet must be applied before a finger lands
  await p.tap("#c1 + .select2 .select2-selection"); await p.wait(500);
  await p.tap(".select2-results__option:has-text('New Zealand')"); await p.wait(600);
  await p.tap("#st + .select2 .select2-selection"); await p.wait(500);
  await p.tap(".select2-results__option:has-text('Washington')"); await p.wait(600);
  if (!(await p.page.locator(".select2-results__option").count())) await p.tap("#st + .select2 .select2-selection");
  await p.tap(".select2-results__option:has-text('Wyoming')"); await p.wait(600);
  await p.tap("#c2 + .select2 .select2-selection"); await p.wait(500);
  await p.tap(".select2-results__option:has-text('Palau')"); await p.wait(600);
  await fin(p, sim, ["choice=New Zealand", "choice=Washington\u2016Wyoming", "choice=Palau"]);
});
test("replay: a select whose options share one value (optgroups) changes to the picked option", async ({ open }) => {
  const p = await open("testmuai.html", { exec: true });
  const r = await p.exec("fill", { id: "files", css: "#files", fieldType: "choice", wanted: "Java", tag: "select", hints: ["Select a file"] });
  need(r.ok, JSON.stringify(r));
  const got = await p.page.evaluate(() => document.getElementById("files").selectedOptions[0].text);
  need(got === "Java", "selected: " + got);
  await p.close();
});
test("replay: two controls with the same label are filled in page order (not both into the first)", async ({ open }) => {
  const p = await open("twosame.html", { exec: true });
  const a = await p.exec("fill", { css: "#gone1", fieldType: "text", wanted: "Ann", hints: ["Full name"] });
  const b = await p.exec("fill", { css: "#gone2", fieldType: "text", wanted: "Bob", hints: ["Full name"] });
  const a2 = await p.exec("fill", { css: "#gone1", fieldType: "text", wanted: "Ann", hints: ["Full name"] });   // a retry of step 1 stays on its control
  need(a.ok && b.ok && a2.ok, JSON.stringify([a, b, a2]));
  const got = await p.page.evaluate(() => document.getElementById("in-1").value + "|" + document.getElementById("in-2").value);
  need(got === "Ann|Bob", "got " + got);
  await p.close();
});
test("replay: a select2 'multiple' step selects each recorded value (chips), it never types them into the search box", async ({ open }) => {
  const p = await open("testmuai.html", { exec: true }); await p.wait(700);
  const css = "#st + .select2 .select2-search__field";
  const a = await p.exec("fill", { css, fieldType: "choice", wanted: "Washington", multiIndex: 0, hints: ["Select State"] });
  const b = await p.exec("fill", { css, fieldType: "choice", wanted: "Wyoming", multiIndex: 1, hints: ["Select State"] });
  need(a.ok && b.ok, JSON.stringify([a, b]));
  const got = await p.page.evaluate(() => Array.from(document.getElementById("st").selectedOptions).map(o => o.text).join(",") + "|" + document.querySelectorAll("#st + .select2 .select2-selection__choice").length);
  need(got === "Washington,Wyoming|2", "got " + got);
  await p.close();
});
test("nerdwallet: the country-code list is a page of its own whose rows are LINKS: tapping a row adds nothing (one countryCode step)", async ({ open, sim }) => {
  const p = await open("nwlinks.html");
  await p.tap("#op"); await p.wait(900);
  await p.tap("li:nth-child(7) a"); await p.wait(900);
  await p.tap("#ph"); await p.page.keyboard.type("5551234"); await p.wait(500);
  await fin(p, sim, ["countryCode", "phone"]);
});

// ---- round 4: Huawei-like year wheel (marks its row only after a real finger let it snap; the date text can run ahead of the picture)
test("replay: year wheel that is left between rows by script touches ends with the wanted row ON the line and marked", async ({ open }) => {
  const p = await open("huaweiwheel.html", { exec: true });
  const cdp = await p.page.context().newCDPSession(p.page);
  const touch = (type, x, y) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: type === "touchEnd" ? [] : [{ x, y }] });
  const par = { cssSelector: "#cy", xpath: "//*[@id='cy']", fieldType: "dobyear", wanted: "16/12/2001", tag: "div" };
  let r = await p.exec("fill", par), n = 0;
  for (let i = 0; i < 40 && !r.ok && r.stage === "wheel"; i++) {
    n++;
    if (r.native) await p.page.touchscreen.tap(r.native.x, r.native.y);
    else if (r.swipe) { const s = r.swipe; await touch("touchStart", s.x, s.y); for (let k = 1; k <= 10; k++) { await touch("touchMove", s.x, s.y + (s.y2 - s.y) * k / 10); await p.wait(16); } await p.wait(150); await touch("touchEnd", s.x, s.y2); }
    await p.wait(450);
    r = await p.exec("fill", Object.assign({ skipOpen: true }, par));
  }
  await p.wait(400);
  const st = await p.page.evaluate(() => { const a = document.querySelector("#cy .hwid-ts-active"), c = document.querySelector("#cy").getBoundingClientRect(); return { act: a ? a.textContent : null, cy: a ? a.getBoundingClientRect().top + 12 - c.top : null, hd: hd.textContent }; });
  need(r.ok, "executor said " + JSON.stringify(r) + " after " + n + " drags " + JSON.stringify(st));
  need(st.act === "2001" && Math.abs(st.cy - 60) <= 3 && /2001/.test(st.hd), "wheel ended " + JSON.stringify(st));
  await p.close();
});

// ---- round 4: rows of "<country> +<dial code>" are recognised by their text and look, whatever shape the list is built in
test("zomato / nerdwallet: a row of a list of country + dial code rows (six rows drawn, each a wrapped link) is never a step", async ({ open, sim }) => {
  const p = await open("dialrows.html");
  await p.tap(".rw:nth-child(3) p"); await p.wait(700);
  await p.tap(".rw:nth-child(5) .l"); await p.wait(700);
  await p.tap("#ph"); await p.page.keyboard.type("5551234"); await p.wait(500);
  await fin(p, sim, ["phone"]);
});

// ---- round 4: a collapsed section ("Referral Code (Optional)") that has to be opened before its box can be filled
test("ourbit: the tap that opens a collapsed section is recorded as a click, before the box inside it", async ({ open, sim }) => {
  const p = await open("collapsible.html");
  await p.tap("#em"); await p.page.keyboard.type("a@b.co"); await p.wait(400);
  await p.tap("#tg span"); await p.wait(600);
  await p.tap("#rc"); await p.page.keyboard.type("ABC123"); await p.wait(500);
  await fin(p, sim, ["email", "click", /./]);
});

// ---- round 5
test("ourbit: a collapsed section whose box sits in the same wrapper as its header: the header tap is recorded", async ({ open, sim }) => {
  const p = await open("collapsible2.html");
  await p.tap("#em"); await p.page.keyboard.type("a@b.co"); await p.wait(400);
  await p.tap("#hd"); await p.wait(900);
  await p.tap("#rc"); await p.page.keyboard.type("ABC123"); await p.wait(500);
  await fin(p, sim, ["email", "click", /./]);
});

test("one-row country code picker: the pick adds no step of its own", async ({ open, sim }) => {
  const p = await open("onerowcode.html");
  await p.tap("#cc"); await p.wait(500);
  await p.tap("#za"); await p.wait(600);
  await p.tap("#ph"); await p.page.keyboard.type("5551234"); await p.wait(500);
  await fin(p, sim, [/./, "phone"]);
});

test("srcdoc iframe (no document-start script reaches it): the recorder is placed there and records its fields, shadow DOM included", async ({ open, sim }) => {
  const p = await open("srcdocframe.html", { topOnly: true });
  await p.wait(2200);
  const fr = p.page.frames().find(x => x !== p.page.mainFrame());
  need(fr, "no child frame");
  await p.tap("#nick", fr); await p.page.keyboard.type("Sam"); await p.wait(500);
  await fin(p, sim, ["nickname"]);
});

test("fydeos: the Birth year box is ONE dobYear step; the year tapped in its list adds nothing", async ({ open, sim }) => {
  const p = await open("fydeyear.html");
  await p.tap("#by"); await p.wait(500);
  await p.page.evaluate(() => { const o = [...document.querySelectorAll("#pop .opt")].find(x => x.textContent === "2005"); o.scrollIntoView({ block: "center" }); });
  await p.tap("#pop .opt:nth-child(6)"); await p.wait(500);
  await p.tap("#em"); await p.page.keyboard.type("a@b.co"); await p.wait(500);
  await fin(p, sim, ["dobYear", "email"]);
});

test("stepcampus: a country list with a search box stays a Country field; the row picked adds no value to the step", async ({ open, sim }) => {
  const p = await open("countrysearch10.html");
  await p.tap("#t"); await p.wait(500);
  await p.tap("text=Japan"); await p.wait(700);
  await fin(p, sim, ["country"]);
});

test("xqa: custom select with group headings is ONE choice step holding the option picked", async ({ open, sim }) => {
  const p = await open("groupedselect.html");
  await p.tap("#trg"); await p.wait(500);
  await p.tap("text=Group 2, Option 1"); await p.wait(700);
  await p.tap("#nt"); await p.page.keyboard.type("hi"); await p.wait(400);
  await fin(p, sim, ["choice=Group 2, Option 1", /./]);
});

test("xqa: a custom select whose list opens IN the page flow (pushes content down) is one choice step", async ({ open, sim }) => {
  const p = await open("inflowselect.html");
  await p.tap("#trg"); await p.wait(500);
  await p.tap("text=Another root option"); await p.wait(700);
  await p.tap("#nt"); await p.page.keyboard.type("hi"); await p.wait(400);
  await fin(p, sim, ["choice=Another root option", /./]);
});

test("replay R7: xqa-like custom select (list inside the relative wrapper) picks the recorded option", async ({ open }) => {
  const p = await open("groupedselect.html", { exec: true }); await p.wait(500);
  const a = await p.exec("fill", { css: "#trg", fieldType: "choice", wanted: "A root option", hints: ["Select Option"] });
  await p.wait(600);
  const got = await p.page.evaluate(() => document.getElementById("trg").textContent);
  need(a.ok && got === "A root option", JSON.stringify(a) + " got " + got);
  await p.close();
});

test("R7 huawei-like wheel whose picture lags the date text: slow real drags, settle, then read - ends on the wanted year", async ({ open }) => {
  const p = await open("huaweilag.html", { exec: true });
  await p.page.evaluate(() => { window.__ddgOldWheel = true; });
  const cdp = await p.page.context().newCDPSession(p.page);
  const touch = (type, x, y) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: type === "touchEnd" ? [] : [{ x, y }] });
  const par = { cssSelector: "#cy", xpath: "//*[@id='cy']", fieldType: "dobyear", wanted: "16/12/1992", tag: "div" };
  let r = await p.exec("fill", par), n = 0;
  for (let i = 0; i < 60 && !r.ok && r.stage === "wheel"; i++) {
    n++;
    if (r.native) await p.page.touchscreen.tap(r.native.x, r.native.y);
    else if (r.swipe) { const s = r.swipe; await touch("touchStart", s.x, s.y); for (let k = 1; k <= 12; k++) { await touch("touchMove", s.x, s.y + (s.y2 - s.y) * k / 12); await p.wait(22); } await p.wait(200); await touch("touchEnd", s.x, s.y2); }
    await p.wait(150);
    r = await p.exec("fill", Object.assign({ skipOpen: true }, par));
  }
  await p.wait(1500);
  const st = await p.page.evaluate(() => ({ hd: document.getElementById("hd").textContent, act: (document.querySelector("#cy .hwid-ts-active") || {}).textContent }));
  need(r.ok && /1992$/.test(st.hd) && st.act === "1992", "executor " + JSON.stringify(r) + " after " + n + " drags, page " + JSON.stringify(st));
  await p.close();
});

const drive = async (p, par) => {
  const cdp = await p.page.context().newCDPSession(p.page);
  const touch = (type, x, y) => cdp.send("Input.dispatchTouchEvent", { type, touchPoints: type === "touchEnd" ? [] : [{ x, y }] });
  let r = await p.exec("fill", par), n = 0;
  for (let i = 0; i < 45 && !r.ok && r.stage === "wheel"; i++) {
    n++;
    if (r.native) await p.page.touchscreen.tap(r.native.x, r.native.y);
    else if (r.swipe) { const s = r.swipe; need(s.y > 0 && s.y2 > 0, "drag leaves the page " + JSON.stringify(s)); await touch("touchStart", s.x, s.y); for (let k = 1; k <= 12; k++) { await touch("touchMove", s.x, s.y + (s.y2 - s.y) * k / 12); await p.wait(22); } await p.wait(200); await touch("touchEnd", s.x, s.y2); }
    await p.wait(150);
    r = await p.exec("fill", Object.assign({ skipOpen: true }, par));
  }
  return { r, n };
};

test("R8 huawei: a year list longer than its window is never scrollIntoView'd inside it (the picture jumped dozens of years)", async ({ open }) => {
  const p = await open("huaweiclip.html", { exec: true }); await p.wait(400);
  await p.page.evaluate(() => { window.__ddgOldWheel = true; });
  const { r, n } = await drive(p, { cssSelector: "#cyl", xpath: "//*[@id='cyl']", fieldType: "dobyear", wanted: "16/12/1992", tag: "div" });
  await p.wait(1500);
  const st = await p.page.evaluate(() => ({ top: document.getElementById("cy").scrollTop, hd: document.getElementById("hd").textContent, act: (document.querySelector("#cy .hwid-ts-active") || {}).textContent }));
  need(r.ok && st.top === 0 && /1992$/.test(st.hd) && st.act === "1992", JSON.stringify(r) + " after " + n + " drags " + JSON.stringify(st));
  await p.close();
});

test("R8 xqa: a standing 4-row multi-select above a custom select is not its list - one choice step, then replayed", async ({ open, sim }) => {
  let p = await open("xqaselects.html");
  await p.tap("#trg"); await p.wait(700);
  await p.tap("text=Group 2, Option 1"); await p.wait(900);
  expectSteps(sim, ["choice=Group 2, Option 1"], p.errors);
  await p.close();
  p = await open("xqaselects.html", { exec: true }); await p.wait(500);
  const a = await p.exec("fill", { css: "#trg", fieldType: "choice", wanted: "Group 2, Option 1", hints: ["Select Option"] });
  await p.wait(600);
  const got = await p.page.evaluate(() => document.getElementById("trg").textContent);
  need(a.ok && got === "Group 2, Option 1", JSON.stringify(a) + " got " + got);
  await p.close();
});

test("R8 tutorialspoint-like Cancel/Set wheel: five picks are each clicked once and all stay ticked", async ({ open }) => {
  const p = await open("wheelmulti.html", { exec: true }); await p.wait(400);
  const want = ["Movies, Music & Games", "Electronics & Computers", "Home, Garden & Tools", "Health & Beauty", "Toys, Kids & Baby"];
  for (let i = 0; i < want.length; i++) {
    const r = await p.exec("fill", { css: "#ms", fieldType: "choice", wanted: want[i], multiIndex: i, hints: ["Please select..."] });
    need(r.ok && !r.native, "pick " + i + " " + JSON.stringify(r));
  }
  await p.exec("commitSheet", {}); await p.wait(300);
  const v = await p.page.evaluate(() => document.getElementById("ms").value);
  need(v === want.join(", "), "got " + v);
  await p.close();
});

test("R8 a floating label drawn over a phone box: the tap is the box, one step, no extra click", async ({ open, sim }) => {
  const p = await open("nwphone.html");
  await p.tap("#fl"); await p.wait(600); await p.page.keyboard.type("612345678"); await p.wait(900);
  expectSteps(sim, ["phone"], p.errors);
  await p.close();
});

test("R8 a country picker that opens as its own page: pick there, come back, the control shows the value", async ({ open }) => {
  const p = await open("nwphone.html", { exec: true }); await p.wait(400);
  const par = { cssSelector: "#cc", fieldType: "countrycode", wanted: "+31", tag: "button", hints: ["Select country code, currently set to American Samoa, AS, +1684"] };
  await p.exec("fill", par).catch(() => {});   // the page is left: the app sees the document go and switches to "pick"
  await p.page.waitForURL(/nwcodes/); await p.wait(700);
  const r = await p.exec("pick", par).catch(() => ({ ok: true }));
  if (!r.ok && r.native) await p.page.touchscreen.tap(r.native.x, r.native.y);
  await p.page.waitForURL(/nwphone/); await p.wait(700);
  const s = await p.exec("shown", par);
  need(s.found && s.match && /Netherlands, NL, \+31/.test(s.text), JSON.stringify(r) + " shown " + JSON.stringify(s));
  await p.close();
});

test("R9 autofocus: a box the page focuses by itself is not a step; it is one when it is tapped", async ({ open, sim }) => {
  const p = await open("autofocus.html");
  await p.tap("#login"); await p.wait(600);
  await p.tap("#create"); await p.wait(600);
  await p.tap("#next"); await p.wait(600);
  await p.tap("#mail2"); await p.wait(600);
  await fin(p, sim, ["click", "click", "click", "email"]);
});

test("R9 svg: every shape of a group is its own click", async ({ open, sim }) => {
  const p = await open("svgshapes.html");
  await p.tap("#rect-1"); await p.wait(1000);
  await p.tap("#circle-1"); await p.wait(1000);
  await p.tap("#star-1"); await p.wait(1000);
  await fin(p, sim, ["click", "click", "click"]);
});

test("R9 mrd: a code picker with one country is a choice as soon as it opens", async ({ open, sim }) => {
  const p = await open("onerowcode.html");
  await p.tap("#cc"); await p.wait(1500);
  await fin(p, sim, ["choice=South Africa +27"]);
});

for (const [q, loc, pill] of [["", "zh-CN", true], ["?nopill", "zh-CN", false], ["?names=zh-TW&nopill", "zh-TW", false], ["?names=ru&nopill", "ru", false]]) {
  test("R9 sf-express: the country is searched in the script the site is written in (" + loc + (pill ? ", chip on screen" : "") + ")", async ({ open }) => {
    const p = await open("sfcountry.html" + q, { exec: true });
    const r = await p.exec("fill", { id: "t", css: "#t", fieldType: "country", wanted: "Malaysia", tag: "div" });
    need(r.ok, JSON.stringify(r));
    await p.wait(400);
    const [v, typed] = await p.page.evaluate(() => [document.getElementById("t").textContent, window.typed || []]);
    need(v === new Intl.DisplayNames([loc], { type: "region" }).of("MY"), "control shows: " + v + " typed " + typed);
    await p.close();
  });
}

test("R9 types: father / mother name, referral code, ID number, nationality, date and time", async ({ open, sim }) => {
  const p = await open("newtypes.html");
  for (const id of ["#a", "#b", "#c", "#d", "#e", "#f", "#g"]) { await p.tap(id); await p.wait(700); await p.page.keyboard.press("Escape").catch(() => {}); }
  await fin(p, sim, ["fatherName", "motherName", "referralCode", "idNumber", "nationality", "dob", "fullName"]);
});

for (const m of ["clip", "fade", "slide", "remove", "swap", "redraw", "inline"]) {
  test("R10 zomato: after the country list closes (" + m + "), the phone box and the button are steps", async ({ open, sim }) => {
    const p = await open("zomatoclosed.html?m=" + m);
    await p.tap("#sel"); await p.wait(900);
    await p.tap("#pop .row:nth-child(5)"); await p.wait(900);
    await p.tap("#ph"); await p.wait(700);
    await p.tap("#otp"); await p.wait(700);
    await fin(p, sim, ["countryCode", "phone", "click"]);
  });
}

test("R10 mrd: replaying a one-country picker that already shows the code is not a failure", async ({ open }) => {
  const p = await open("onerowkeeps.html", { exec: true });
  const r = await p.exec("fill", { id: "cc", css: "#cc", fieldType: "choice", wanted: "South Africa +27", tag: "div" });
  need(r.ok, JSON.stringify(r));
  await p.close();
});

for (const m of ["", "fade", "stays"]) {
  test("R10 backdrop: tapping outside a popup " + (m === "stays" ? "that stays open adds nothing" : "that closes it is a step (" + (m || "hide") + ")"), async ({ open, sim }) => {
    const p = await open("backdropclose.html?" + m);
    await p.tap("#open"); await p.wait(500);
    await p.page.touchscreen.tap(20, 20); await p.wait(2000);
    await fin(p, sim, m === "stays" ? ["click"] : ["click", "click"]);
  });
}
test("R10 backdrop: the recorded outside tap closes the popup on replay", async ({ open, sim }) => {
  let p = await open("backdropclose.html");
  await p.tap("#open"); await p.wait(500);
  await p.page.touchscreen.tap(20, 20); await p.wait(1500);
  const st = sim.steps[1]; need(st, "no close step");
  await p.close();
  p = await open("backdropclose.html", { exec: true });
  await p.page.click("#open");
  const r = await p.exec("click", { css: st.css, label: st.label, tag: "div" });
  await p.wait(500);
  need(r.ok && await p.page.evaluate(() => document.getElementById("m").classList.contains("h")), JSON.stringify(r) + " " + st.css);
  await p.close();
});

test("R10 verification / SMS / e-mail code boxes are otp, also when a placeholder drawn over the box is tapped", async ({ open, sim }) => {
  const p = await open("codeboxes.html");
  for (const q of ["#sf", "#fy", "#hw .ph", "#hw2 .ph", "#ph", "#em", "#ref"]) { await p.tap(q); await p.wait(1400); }
  await fin(p, sim, ["otp", "otp", "otp", "otp", "phone", "confirmEmail", "referralCode"]);
});

test("R10 date and time: the date comes from the dob value, the time from the dataset or made up", async ({ open }) => {
  const p = await open("datetime.html", { exec: true });
  const val = (id) => p.page.evaluate((i) => document.getElementById(i).value, id);
  const fill = (id, wanted) => p.exec("fill", { id, css: "#" + id, fieldType: "dob", wanted, tag: "input" });
  await fill("dt", "15/06/1995"); need(/^1995-06-15T\d\d:\d\d$/.test(await val("dt")), await val("dt"));
  await fill("dt", "15/06/1995 2:30 pm"); need((await val("dt")) === "1995-06-15T14:30", await val("dt"));
  await fill("wk", "15/06/1995"); need((await val("wk")) === "1995-W24", await val("wk"));
  await fill("tx", "15/06/1995 09:05"); need((await val("tx")) === "15/06/1995 09:05", await val("tx"));
  await fill("d", "15/06/1995 09:05"); need((await val("d")) === "1995-06-15", await val("d"));
  await fill("p", "15/06/1995 09:05"); need((await val("p")) === "15/06/1995", await val("p"));
  await p.close();
});

test("R11 zomato: a country picker that redraws itself inside the login box: phone box and button are steps after the pick", async ({ open, sim }) => {
  const p = await open("zomatomodal.html");
  await p.tap(".cc"); await p.wait(1500);
  await p.tap("#list .row:nth-child(3)"); await p.wait(1200);
  await p.tap("#ph"); await p.wait(1000);
  await p.tap("#otp"); await p.wait(1000);
  await fin(p, sim, ["countryCode", "phone", "click"]);
});

test("R11 dialogs: the buttons of a popup dialog are clicks, never a choice; the outside tap that closes one is a step", async ({ open, sim }) => {
  const p = await open("dialogboxes.html");
  await p.tap("#o1"); await p.wait(450); await p.tap("#got"); await p.wait(1500);
  await p.tap("#o2"); await p.wait(450); await p.tap("#can"); await p.wait(1500);
  await p.tap("#o2"); await p.wait(2600); await p.tap("#con"); await p.wait(1500);
  await p.tap("#o3"); await p.wait(450); await p.page.touchscreen.tap(20, 20); await p.wait(1800);
  await fin(p, sim, ["click", "click", "click", "click", "click", "click", "click", "click"]);
});
test("R11 mrd: the only country replays without an error, when its list fades out slowly and the control carries a label", async ({ open, sim }) => {
  let p = await open("mrdone.html");
  await p.tap(".country-button"); await p.wait(2500);
  await p.tap(".option .country-name"); await p.wait(1200);
  await p.tap("#phone_1"); await p.wait(900);
  const st = sim.steps[0];
  await fin(p, sim, ["choice=South Africa", "phone"]);
  for (const css of [st.css, ".country-selector"]) {
    p = await open("mrdone.html?label", { exec: true });
    const r = await p.exec("fill", { id: "", css, fieldType: "choice", wanted: "South Africa", tag: "div" });
    need(r.ok, css + ": " + JSON.stringify(r));
    // the app then reads the control again (gateChoice): it must agree, or the step is reported as skipped
    await p.wait(1500);
    const sh = await p.exec("shown", { id: "", css, fieldType: "choice", wanted: "South Africa", tag: "div" });
    need(!sh.found || sh.match, css + ": shown " + JSON.stringify(sh));
    await p.close();
  }
});

test("R12 batery: the box drops its placeholder once typed in", async ({ open }) => {
  const p = await open("maskfull.html?drop", { exec: true });
  const r = await p.exec("fill", { id: "p", css: "#p", fieldType: "phone", wanted: "8794549636", tag: "input" });
  need(r.ok, JSON.stringify(r));
  await p.close();
});
test("R11 batery: a masked phone box filled to its last slot is a success", async ({ open }) => {
  const p = await open("maskfull.html", { exec: true });
  const r = await p.exec("fill", { id: "p", css: "#p", fieldType: "phone", wanted: "8398081701", tag: "input" });
  need(r.ok, JSON.stringify(r));
  need(await p.page.evaluate(() => document.getElementById("p").value === "+27 83-980-8170"), "box value");
  const bad = await p.exec("fill", { id: "p", css: "#p", fieldType: "text", wanted: "8398081701", tag: "input" });
  need(!bad.ok, "a plain text step must still report it: " + JSON.stringify(bad));
  await p.close();
});

// ---- R12: the practice lab page (every kind of control): record, then replay on a fresh copy
const labTaps = async (p, list) => { for (const q of list) { await p.tap(q); await p.wait(250); } };
// the page has a deliberately broken image: its 404 is not a script error
const labFin = (p, sim, want) => { p.errors.splice(0, p.errors.length, ...p.errors.filter(e => !/status of 404/.test(e))); return fin(p, sim, want); };
const labPick = async (p, q, v) => { await p.tap(q); await p.page.selectOption(q, v); await p.wait(350); };
const labFill = async (r, st, wanted) => {
  const x = await r.exec("fill", { id: "", css: st.css, fieldType: st.type.toLowerCase(), wanted, tag: "" });
  need(x.ok, st.type + " " + st.label + ": " + JSON.stringify(x));
};
test("R12 lab: day / month / year drop-downs in a long form are date parts; names leave the options out", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  await labPick(p, "#day", "5"); await labPick(p, "#month", "Mar"); await labPick(p, "#year", "1999");
  await labTaps(p, ["#regForm [value=female]"]); await labPick(p, "#country", "India"); await labPick(p, "#state", "Karnataka");
  await p.wait(900);
  const labels = sim.steps.map(s => s.label);
  need(JSON.stringify(labels) === JSON.stringify(["Day", "Month", "Year", "Gender", "Country", "State"]), JSON.stringify(labels));
  await labFin(p, sim, ["dobDay", "dobMonth", "dobYear", "choice=Female", "choice=India", "choice=Karnataka"]);
});
test("R12 lab: a CVV box keeps its own step next to a radio group", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  await labTaps(p, ["#pay-cvv", "[value=UPI]", "#pay-pin"]);
  await p.wait(900);
  need(sim.steps[1] && sim.steps[1].label === "Method", JSON.stringify(sim.steps.map(s => s.label)));
  await labFin(p, sim, ["cardCvv", "choice=UPI", "unknown"]);
});
test("R12 lab: a tree menu and a tick-box drop-down record every tap, and replay", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  await labTaps(p, ["summary >> text=Checkbox multi-select", "#chk [value=API]", "summary >> text=Nested menu", "summary >> text=Courses", "summary >> text=Selenium", "button >> text=Python"]);
  await p.wait(900);
  const steps = sim.steps.slice();
  await labFin(p, sim, ["click", "checkbox", "click", "click", "click", "click"]);
  const r = await open("practicelab.html", { exec: true });
  for (const st of steps) {
    if (st.type === "checkbox") await labFill(r, st, "true");
    else { const x = await r.exec("click", { id: "", css: st.css, labels: [st.label], recent: [] }); need(x.ok, st.label + ": " + JSON.stringify(x)); }
    await r.wait(300);
  }
  need(await r.page.evaluate(() => document.querySelector("#chk [value=API]").checked && /Python/.test(document.querySelector("#log").textContent)), "page state");
  await r.close();
});
test("R12 lab: colour, slider and time keep the picked value; a file box is no step", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  for (const [q, v] of [["#type-color", "#ff0000"], ["#type-range", "80"], ["#type-time", "14:30"]]) {
    await p.tap(q); await p.page.$eval(q, (e, x) => { e.value = x; e.dispatchEvent(new Event("change", { bubbles: true })); }, v); await p.wait(400);
  }
  await labTaps(p, ["#job-resume"]);
  await p.wait(900);
  const steps = sim.steps.slice();
  await labFin(p, sim, ["choice=#ff0000", "choice=80", "choice=14:30"]);
  const r = await open("practicelab.html", { exec: true });
  for (const st of steps) {
    await labFill(r, st, st.value);
    const sh = await r.exec("shown", { id: "", css: st.css, fieldType: "choice", wanted: st.value });
    need(!sh.found || sh.match, st.label + ": " + JSON.stringify(sh));
  }
  await r.close();
});
test("R12 lab: custom widgets (list, dial code, button radios, switches, toggle chips) record and replay", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  await labTaps(p, ["#plan .dd-btn", "#plan li >> text=Pro", "#dial .dd-btn", "#dial li >> text=+44", "#dialPhone", "#speed >> text=Express", "#news", "#dark", "#tags >> text=Cricket"]);
  await p.wait(900);
  const steps = sim.steps.slice();
  need(steps.length === 7 && steps[1].label === "Country code" && steps[3].value === "Express", JSON.stringify(steps.map(s => [s.label, s.value])));
  await p.close();
  const r = await open("practicelab.html", { exec: true });
  for (const st of steps) {
    if (st.kind === "ClickNext") { const x = await r.exec("click", { id: "", css: st.css, labels: [st.label], recent: [] }); need(x.ok, st.label + ": " + JSON.stringify(x)); }
    else await labFill(r, st, st.value || (st.type === "phone" ? "9876543210" : "true"));
    await r.wait(300);
  }
  const got = await r.page.evaluate(() => [...document.querySelectorAll("#plan .dd-btn, #dial .dd-btn, #custom-widgets [aria-checked=true], #custom-widgets [aria-pressed=true]")].map(e => e.textContent).join(","));
  need(got === "Pro,+44,Express,Subscribe to newsletter,Dark mode,Cricket", got);
  await r.close();
});
test("R12 lab: masked phone with its own dial code, and a card expiry that is not a birth date", async ({ open, sim }) => {
  const p = await open("practicelab.html");
  await labTaps(p, ["#more-fields [name=mmyy]", "#masked"]);
  await p.wait(900);
  await labFin(p, sim, ["cardExpiry", "phone"]);
  const r = await open("practicelab.html", { exec: true });
  await labFill(r, { css: "#masked", type: "phone", label: "Masked mobile" }, "9876543210");
  await r.close();
});


// ---- R13 ----
test("R13 mrd: a one-row searchable country list, the control shows only the dial code", async ({ open }) => {
  const p = await open("mrdsolo.html", { exec: true });
  const q = { id: "", css: ".country-selector", fieldType: "choice", wanted: "South Africa", tag: "div" };
  let r = await p.exec("fill", q);
  // as in the app: the list did not open from a scripted click on the wrapper, so it gets a real tap
  if (r.stage === "open") { await p.tap(".country-button"); await p.wait(500); r = await p.exec("fill", Object.assign({ skipOpen: true }, q)); }
  need(r.ok, JSON.stringify(r));
  await p.wait(500);
  const sh = await p.exec("shown", q); need(!sh.found || sh.match, "shown " + JSON.stringify(sh));
  await p.close();
});
test("R13 qaplayground: the picked row carries a code badge, the control shows only the name", async ({ open }) => {
  const p = await open("qacombo.html", { exec: true });
  const q = { id: "prio", css: "#prio", fieldType: "choice", wanted: "High Priority priority-high", tag: "button" };
  const r = await p.exec("fill", q); need(r.ok, JSON.stringify(r));
  await p.wait(300);
  const sh = await p.exec("shown", q); need(sh.match, "shown " + JSON.stringify(sh));
  // even when the app tries again with the list closed, nothing is typed into the city box of the next section
  await p.exec("pick", q);
  need(await p.page.evaluate(() => document.getElementById("city").value === ""), "typed into another control: " + await p.page.evaluate(() => document.getElementById("city").value));
  await p.close();
});
test("R13 qaplayground: the city box holding other text is cleared, and the badge of the row is not typed", async ({ open }) => {
  for (const [stale, wanted] of [["", "Delhi DL"], ["High Priority priority-high", "Delhi DL"]]) {
    const p = await open("qacombo.html", { exec: true });
    await p.page.evaluate(v => { document.getElementById("city").value = v; }, stale);
    const q = { id: "city", css: "#city", fieldType: "choice", wanted, tag: "input" };
    const r = await p.exec("fill", q); need(r.ok, stale + ": " + JSON.stringify(r));
    await p.wait(300);
    need(await p.page.evaluate(() => document.getElementById("cout").textContent === "City selected: Delhi"), stale + ": " + await p.page.evaluate(() => document.getElementById("cout").textContent));
    const sh = await p.exec("shown", q); need(!sh.found || sh.match, "shown " + JSON.stringify(sh));
    await p.close();
  }
});
test("R13 fydeos: a code box with no name is found after a captcha box pushed it down", async ({ open, sim }) => {
  let p = await open("otpshift.html");
  await p.tap("#codeblock input"); await p.wait(900);
  const st = sim.steps[0];
  need(st && st.type.toLowerCase() === "otp" && /verification code/i.test(st.label), JSON.stringify(st));
  await p.close();
  p = await open("otpshift.html?shift", { exec: true });
  const r = await p.exec("fill", { id: "", css: st.css, fieldType: "otp", wanted: "63464", tag: "input", hints: ["Verification Code", "otp"] });
  need(r.ok, JSON.stringify(r) + " css=" + st.css);
  need(await p.page.evaluate(() => [...document.querySelectorAll("input")].map(i => i.value).join("|")) === "|63464||", "wrong box");
  await p.close();
});

// ---- R14 ----
test("R14 qaplayground: a city list that opens on focus only is opened and picked, nothing else is dragged", async ({ open }) => {
  const p = await open("qafocus.html", { exec: true });
  const q = { id: "city", css: "#city", fieldType: "choice", wanted: "Delhi DL", tag: "input" };
  let r = await p.exec("fill", q);
  need(r.ok, JSON.stringify(r));
  await p.wait(300);
  need(await p.page.evaluate(() => document.getElementById("cout").textContent === "City selected: Delhi"), await p.page.evaluate(() => document.getElementById("cout").textContent));
  await p.close();
});
test("R14 dhl: the confirm button after a country pick is its own click step, the country step stays a country", async ({ open, sim }) => {
  const p = await open("dhlconfirm.html");
  await p.tap("#cc"); await p.wait(600); await p.tap("text=BOTSWANA"); await p.wait(900);
  await p.tap("#use"); await p.wait(900); await p.tap("#fn"); await p.wait(900);
  need(JSON.stringify(sim.steps.map(s => s.kind)) === '["Field","ClickNext","Field"]' && /^country$/i.test(sim.steps[0].type) && /Use BOTSWANA/.test(sim.steps[1].label), JSON.stringify(sim.steps.map(s => [s.kind, s.type, s.label, s.value])));
  await p.close();
});
test("R14 swissquote: a list of countries beside the phone box is Country (not Country Code); a select is named by its prompt", async ({ open, sim }) => {
  const p = await open("ddlcountries.html");
  await p.tap("#ddlCountries"); await p.page.selectOption("#ddlCountries", "at"); await p.wait(700);
  await p.tap("#ddlPlatform"); await p.page.selectOption("#ddlPlatform", "1"); await p.wait(700);
  const s = sim.steps;
  need(s.length === 2 && s[0].type === "country" && s[1].type === "choice" && s[1].label === "Platform", JSON.stringify(s.map(x => [x.type, x.label, x.value])));
  await p.close();
});
test("R14 letcode: a deleted select step can be recorded again by picking again", async ({ open, sim }) => {
  const p = await open("select10.html");
  await p.tap("#c"); await p.page.selectOption("#c", "Country3"); await p.wait(600);
  const fid = sim.steps[0].fid; sim.steps = [];
  await p.page.evaluate(f => window.__automationRecorderForget(f), fid);
  await p.page.evaluate(() => document.getElementById("c").blur());
  await p.tap("#c"); await p.page.selectOption("#c", "Country5"); await p.wait(700);
  need(sim.steps.length === 1 && sim.steps[0].value === "Country5", JSON.stringify(sim.steps) + " " + sim.log.join(";"));
  await p.close();
});

// ---- R15 ----
const firstType = async (p, sim, sel) => { const n = sim.steps.length; await p.tap(sel); await p.wait(900); const s = sim.steps[n]; await p.page.evaluate(() => document.activeElement && document.activeElement.blur()); await p.wait(200); return s ? s.type : "(not recorded)"; };
test("R15 letcode / swissquote: a fruit list and a country list with numbers as values are not dial codes; a real dial list still is", async ({ open, sim }) => {
  const p = await open("r15select.html");
  const got = [await firstType(p, sim, "#fruits"), await firstType(p, sim, "#ddlCountries"), await firstType(p, sim, "#dial")];
  need(got[0] !== "countryCode" && got[1] === "country" && got[2] === "countryCode", JSON.stringify(got));
  await p.close();
});
test("R15 dexcaptcha / bybit: a search box is recorded, a Mobile box is a phone, the new field types are told apart", async ({ open, sim }) => {
  const p = await open("r15fields.html");
  const want = { u: "website", s: "search", mob: "phone", n: "number", t: "time", card: "cardNumber", cvv: "cardCvv", upi: "upiId", age: "age", occ: "occupation", li: "linkedin", mid: "middleName", pan: "taxId", acc: "bankAccount", apt: "apartment" };
  const bad = [];
  for (const id of Object.keys(want)) { const got = await firstType(p, sim, "#" + id); if (got !== want[id]) bad.push(id + " -> " + got); }
  need(!bad.length, bad.join(", "));
  await p.close();
});
test("R15 zomato: six unnamed code boxes under 'OTP Verification' are one Verification Code step, filled box by box", async ({ open, sim }) => {
  let p = await open("r15otp.html");
  await p.tap(".b"); await p.wait(900);
  need(sim.steps.length === 1 && sim.steps[0].type === "otp", JSON.stringify(sim.summary()));
  const css = sim.steps[0].css;
  await p.close();
  p = await open("r15otp.html", { exec: true });
  const r = await p.exec("fill", { id: "", css, fieldType: "otp", wanted: "482913", tag: "input", hints: ["Verification Code"] });
  need(r.ok && await p.page.evaluate(() => [...document.querySelectorAll(".b")].map(i => i.value).join("")) === "482913", JSON.stringify(r));
  await p.close();
});
// ---- R16 ----
test("R16 qaplayground: two native selects that share an id are told apart", async ({ open }) => {
  const p = await open("r16multi.html", { exec: true });
  const css = "body > select:nth-of-type(2)";
  for (const [i, v] of ["Playwright", "Selenium"].entries()) await p.exec("fill", { id: "ms-native-select", css, fieldType: "choice", wanted: v, multiIndex: i, hints: ["Choose Ms native select"] });
  const got = await p.page.evaluate(() => [...document.querySelectorAll("select")].map(s => [...s.selectedOptions].map(o => o.text).join("+")));
  need(got[0] === "" && got[1] === "Playwright+Selenium", JSON.stringify(got));
  await p.close();
});
test("R16 qaplayground: the second pick of a multi-choice uses the drop-down button, not the big 'multi-select' wrapper around it", async ({ open }) => {
  const p = await open("r16multi.html", { exec: true });
  const res = [];
  for (const [i, v] of ["React", "Vue.js"].entries()) res.push(await p.exec("fill", { id: "ms-custom-trigger", css: "#ms-custom-trigger", fieldType: "choice", wanted: v, multiIndex: i, hints: ["Choose Frameworks ▾"] }));
  const got = await p.page.evaluate(() => document.querySelector(".sel").textContent);
  need(got === "React, Vue.js", JSON.stringify([got, res]));
  await p.close();
});
test("R16 letcode: the same e-mail box in a frame and in the frame inside it are two boxes, each filled in its own", async ({ open, sim }) => {
  let p = await open("r16frames.html");
  await p.wait(800);
  const at = n => p.page.frames().find(x => x.url().includes(n));
  await p.tap("#em", at("r16frameouter")); await p.page.keyboard.type("a@b.co"); await p.wait(400);
  await p.tap("#em", at("r16frameleaf")); await p.page.keyboard.type("c@d.co"); await p.wait(600);
  const s = sim.steps.slice();
  need(s.length === 2 && s[0].frame !== s[1].frame, JSON.stringify(s.map(x => [x.type, x.frame])));
  await p.close();
  p = await open("r16frames.html", { exec: true });
  await p.wait(800);
  for (const [i, v] of ["one@b.co", "two@b.co"].entries()) {
    const r = JSON.parse(await p.page.evaluate(([c, val, h]) => window.__ddgExec.run("fill", { id: "em", css: c, fieldType: "email", wanted: val, tag: "input", name: "" }, h), [s[i].css, v, s[i].frame]));
    need(r.ok, JSON.stringify(r));
  }
  const v = [];
  for (const n of ["r16frameouter", "r16frameleaf"]) v.push(await p.page.frames().find(x => x.url().includes(n)).evaluate(() => document.getElementById("em").value));
  need(v.join() === "one@b.co,two@b.co", "values: " + v);
  await p.close();
});
test("R16 huawei: 'Next' stays a button when the next screen's buttons appear after it", async ({ open, sim }) => {
  const p = await open("r16next.html");
  await p.tap("#nx"); await p.wait(1200);
  await p.tap("text=Use phone number"); await p.wait(800);
  need(sim.steps.length === 2 && sim.steps.every(x => x.kind !== "Field") && !/^choose/i.test(sim.steps[0].label), JSON.stringify(sim.steps) + " " + sim.log.join(";"));
  await p.close();
});
test("R16 letcode: 'Enter first & last name' is the full name; 'Last name' stays the last name", async ({ open, sim }) => {
  const p = await open("r16name.html");
  const got = [await firstType(p, sim, "#a"), await firstType(p, sim, "#b")];
  need(got.join() === "fullName,lastName", got.join());
  await p.close();
});
// ---- R17 ----
test("R17 qaplayground: quick picks in a list with Select All buttons are all kept", async ({ open, sim }) => {
  const p = await open("r17frameworks.html", { settle: 100 });
  await p.tap("#w5 button"); await p.wait(700);
  for (const v of ["React", "Vue.js", "Angular"]) { await p.tap("#w5 [data-v='" + v + "']"); await p.wait(60); }
  await p.wait(1200); await p.tap("h1, body"); await p.wait(400);
  need(sim.steps.length === 1 && sim.steps[0].value === "React\u2016Vue.js\u2016Angular", JSON.stringify(sim.steps.map(x => x.value)));
  await p.close();
});
test("R17 qaplayground: one pick in a tick list is proven by the row's tick, never tapped a second time", async ({ open }) => {
  const p = await open("r17frameworks.html", { exec: true });
  const r = await p.exec("fill", { id: "", css: "#w5 > button", fieldType: "choice", wanted: "Angular", hints: ["Choose Frameworks"] });
  const got = await p.page.evaluate(() => document.querySelector("#w5 button").textContent);
  need(r.ok && /^1 selected/.test(got), JSON.stringify([r, got]));
  await p.close();
});
test("R17 huawei: a deleted day wheel step can be recorded again after the month", async ({ open, sim }) => {
  const p = await open("huaweiwheel.html");
  const tapCol = async id => { await p.tap("#" + id + " .hwid-ts-active"); await p.wait(1100); };
  await tapCol("cy"); await tapCol("cd");
  need(sim.steps.length === 2, JSON.stringify(sim.summary()));
  const day = sim.steps.pop();
  await p.page.evaluate(f => window.__automationRecorderForget(f), day.fid);
  await tapCol("cm"); await tapCol("cd");
  need(sim.steps.map(x => x.type).join() === "dobYear,dobMonth,dobDay", JSON.stringify(sim.summary()));
  await p.close();
});
test("R17 proleed: Nigerian is never taken for Nigerien", async ({ open }) => {
  const p = await open("r17nat.html", { exec: true });
  const fill = (id, wanted) => p.exec("fill", { id, css: "#" + id, fieldType: "nationality", wanted, tag: "select" });
  const a = await fill("n", "Nigerian"), b = await fill("m", "Nigerian"), c = await fill("n", "Iranian");
  const v = await p.page.evaluate(() => [n.value, m.value]);
  need(b.ok && !c.ok && v[0] === "" && v[1] === "Nigerian", JSON.stringify([a, b, c, v]));
  await p.close();
});
test("R17 dexcaptcha: tapping a plain name or e-mail box starts no drop-down watch", async ({ open, sim }) => {
  const p = await open("r16name.html");
  const seen = []; p.page.on("console", m => seen.push(m.text()));
  await p.tap("#b"); await p.wait(600);
  need(sim.steps.length === 1 && seen.some(l => /CAPTURED/.test(l)) && !seen.some(l => /session start/.test(l)), JSON.stringify([sim.summary(), seen]));
  await p.close();
});
test("R17 dhl: a confirm button that shows up late is clicked, one that never shows is given up quickly", async ({ open }) => {
  const p = await open("r17confirm.html", { exec: true });
  const click = () => p.exec("click", { labels: ["Use BOTSWANA"], waitMs: 3000 });
  const t0 = Date.now(), none = await click(), took = Date.now() - t0;
  await p.page.evaluate(() => window.ask(1200));
  const late = await click(), out = await p.page.evaluate(() => document.getElementById("out").textContent);
  need(!none.ok && /click target not found/.test(none.err) && took < 8000 && late.ok && out === "used", JSON.stringify([none, took, late, out]));
  await p.close();
});
test("R18 qaplayground: every tag x is recorded, the search box after them is not ignored, all its picks are kept", async ({ open, sim }) => {
  const p = await open("r18multi.html", { settle: 100 });
  for (let i = 0; i < 4; i++) { await p.tap("#tags li:first-child button"); await p.wait(i ? 900 : 1900); }
  await p.tap("#q"); await p.wait(900);
  for (const i of [1, 2, 3]) { await p.tap("#res div:nth-child(" + i + ")"); await p.wait(400); }
  await p.tap("h2"); await p.wait(500);
  need(sim.steps.length === 5 && sim.steps[4].value === "React\u2016Vue.js\u2016Angular", JSON.stringify(sim.summary()));
  await p.close();
});
test("R18 qaplayground: a picked row is found again although its tick mark changed", async ({ open }) => {
  const p = await open("r18multi.html", { exec: true });
  const r = await p.exec("fill", { id: "", css: "#q", fieldType: "choice", wanted: "Angular", multiIndex: 0, hints: ["Type to search..."] });
  const got = await p.page.evaluate(() => document.getElementById("chosen").textContent);
  need(r.ok && got === "Angular", JSON.stringify([r, got]));
  await p.close();
});
test("R18 browsing: the DevTools pre-load script leaves console.* as the engine made it", async ({ open }) => {
  const p = await open("r17nat.html", { settle: 100 });
  const kt = require("fs").readFileSync(require("path").join(__dirname, "../../app/src/main/java/com/onyx/browser/web/DevToolsManager.kt"), "utf8");
  const script = kt.split('val consoleBufferScript: String = """')[1].split('""".trimIndent()')[0];
  const same = await p.page.evaluate(src => {
    const names = ["log", "warn", "error", "info", "debug"], before = names.map(n => console[n]);
    (0, eval)(src);
    return Array.isArray(window.__onyx_console_buffer) && names.every((n, i) => console[n] === before[i]);
  }, script);
  need(same, "console was replaced");
  await p.close();
});
test("R19 HUD: in the app the recorder's messages go to the panel, from the page and from a frame, never drawn on the page", async ({ open, sim }) => {
  const p = await open("r19hud.html", { settle: 100 });
  const status = () => p.page.evaluate(() => JSON.parse(window.__automationRecorderStatus()));
  await p.page.evaluate(() => { window.__automationHudNotes = true; });
  const first = await status();
  await p.tap("#em"); await p.wait(900);
  const top = await status();
  await p.page.frames()[1].click("#fn"); await p.wait(1200);
  const inner = await status();
  const drawn = await Promise.all(p.page.frames().map(f => f.evaluate(() => [...document.querySelectorAll("[data-automation-hud]")].filter(e => /Recorded|saving|ready/.test(e.textContent)).length)));
  need(first.ready && top.note && /Recorded|saving/.test(top.note.t) && inner.note && /Recorded|saving/.test(inner.note.t) && sim.steps.length === 2 && drawn.every(n => n === 0),
    JSON.stringify([first, top, inner, drawn, sim.summary()]));
  await p.close();
});
test("R19 browsing: a page that uses speech synthesis does not crash where the engine has none", async ({ open }) => {
  const p = await open("r17nat.html", { plain: true, settle: 100 });
  const kt = require("fs").readFileSync(require("path").join(__dirname, "../../app/src/main/java/com/onyx/browser/web/SpeechCompatBridge.kt"), "utf8");
  const script = kt.split('val script: String = """')[1].split('""".trimIndent()')[0];
  const out = await p.page.evaluate(async src => {
    delete window.speechSynthesis; delete Window.prototype.speechSynthesis; delete window.SpeechSynthesisUtterance;
    const had = "speechSynthesis" in window;
    (0, eval)(src);
    const u = new SpeechSynthesisUtterance("hello");
    const err = await new Promise(done => { u.onerror = e => done(e.error); speechSynthesis.speak(u); });
    return { had, voices: speechSynthesis.getVoices().length, err };
  }, script);
  need(!out.had && out.voices === 0 && out.err === "synthesis-unavailable", JSON.stringify(out));
  await p.close();
});
run(T, process.argv[2]);
