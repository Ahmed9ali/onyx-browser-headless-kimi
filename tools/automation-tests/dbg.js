const { run } = require("./harness");
const name = process.argv[2], steps = process.argv.slice(3);
run([{ name: "dbg", fn: async ({ open, sim }) => {
  const p = await open(name, { verbose: true });
  for (const s of steps) { if (s.startsWith("wait:")) await p.wait(+s.slice(5)); else await p.tap(s); }
  await p.wait(800); console.log(JSON.stringify(sim.steps)); await p.close();
} }]);
