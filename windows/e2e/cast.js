// End-to-end test of screen casting (PROTOCOL.md §5, Screen casting) with the phone simulator.
//
//   node e2e/cast.js <lanshare binary> <fakephone binary> <output dir>
//
// The laptop app and a simulated phone that casts a recorded H.264 video with AAC sound.
// The main window asks the phone to show its screen; the viewer page decodes it with the
// browser's own decoders (Chrome, like Edge on Windows). Checks that pictures are drawn at
// the phone's size, the sound decodes, a viewer opening late still starts at once, and Stop
// ends it on both sides. Capped at 120 s; all processes are killed on exit.
const { chromium } = require("playwright");
const { spawn } = require("child_process");
const fs = require("fs");
const path = require("path");
const os = require("os");

const [lanshare, fakephone, out] = process.argv.slice(2).map((p) => path.resolve(p));
const fixtures = path.join(__dirname, "fixtures");
const work = fs.mkdtempSync(path.join(os.tmpdir(), "lanshare-cast-"));
const home = path.join(work, "home");
fs.mkdirSync(out, { recursive: true });
for (const d of ["Downloads", "Documents", "Desktop", "Pictures"]) fs.mkdirSync(path.join(home, d), { recursive: true });

const procs = [];
let browser, failures = 0;
const t0 = Date.now();
const log = (...a) => console.log(`[${((Date.now() - t0) / 1000).toFixed(1).padStart(5)}s]`, ...a);
function start(name, cmd, args) {
  const p = spawn(cmd, args, { env: { ...process.env, HOME: home, XDG_CONFIG_HOME: path.join(home, ".config") } });
  const f = fs.createWriteStream(null, { fd: fs.openSync(path.join(out, name + ".log"), "w") });
  p.stdout.pipe(f); p.stderr.pipe(f);
  procs.push(p);
  return p;
}
async function cleanup(code) {
  for (const p of procs) try { p.kill("SIGKILL"); } catch {}
  if (browser) await browser.close().catch(() => {});
  log(code === 0 ? "ALL PASSED" : `FAILED (${failures} problem(s))`);
  process.exit(code);
}
setTimeout(() => { log("TIMEOUT: over 120 s"); failures++; cleanup(2); }, 120_000).unref();
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function waitFor(what, fn, ms = 10_000) {
  const end = Date.now() + ms;
  let last;
  while (Date.now() < end) {
    try { const v = await fn(); if (v) return v; } catch (e) { last = e; }
    await sleep(200);
  }
  throw new Error(`timed out after ${ms / 1000}s waiting for ${what}` + (last ? `: ${last.message}` : ""));
}
async function step(name, fn) {
  const s = Date.now();
  try {
    await Promise.race([fn(), sleep(40_000).then(() => { throw new Error("step took over 40 s"); })]);
    log(`ok    ${name} (${Date.now() - s} ms)`);
  } catch (e) { failures++; log(`FAIL  ${name}: ${e.message}`); throw e; }
}
const logText = (n) => fs.existsSync(path.join(out, n + ".log")) ? fs.readFileSync(path.join(out, n + ".log"), "utf8") : "";

(async () => {
  const pairFile = path.join(work, "pair.json");
  let url, page, viewer;
  try {
    await step("laptop app starts", async () => {
      start("laptop", lanshare, ["-data", path.join(work, "laptop"), "-port", "47931", "-name", "DESKTOP-NIKHIL", "-no-window", "-pairing-file", pairFile]);
      url = await waitFor("UI address", () => (logText("laptop").match(/UI: (http\S+)/) || [])[1]);
    });
    // Chrome (as Edge on Windows) has the H.264 and AAC decoders; Playwright's own Chromium may not.
    browser = await chromium.launch({ channel: "chrome", args: ["--autoplay-policy=no-user-gesture-required"] })
      .catch(() => chromium.launch({ args: ["--autoplay-policy=no-user-gesture-required"] }));
    const ctx = await browser.newContext({ viewport: { width: 480, height: 820 } });
    page = await ctx.newPage();
    page.setDefaultTimeout(10_000);
    const errors = [];
    page.on("pageerror", (e) => errors.push(e.message));

    await step("phone pairs and is online", async () => {
      await page.goto(url);
      await page.getByRole("button", { name: "Show pairing code" }).click();
      await waitFor("pairing file", () => fs.existsSync(pairFile));
      const qr = JSON.parse(fs.readFileSync(pairFile, "utf8")); qr.host = "127.0.0.1"; fs.writeFileSync(pairFile, JSON.stringify(qr));
      start("phone", fakephone, ["-data", path.join(work, "phone"), "-pair", pairFile, "-name", "Pixel", "-port", "47821",
        "-cast", path.join(fixtures, "cast.h264"), "-cast-audio", path.join(fixtures, "cast.aac"), "-cast-fps", "30", "-cast-on-request"]);
      await page.getByText("Paired with Pixel").first().waitFor({ timeout: 15_000 });
      await page.getByRole("button", { name: "Done" }).click();
      await page.getByText(/Online · /).waitFor({ timeout: 15_000 });
    });

    await step("Show phone screen: the phone is asked, starts casting, the laptop opens the viewer", async () => {
      await page.locator('[data-act="castreq"]').first().click();
      await page.getByText(/Tap Start now on the phone/).waitFor();
      await waitFor("the phone asked", () => /asked to see the screen/.test(logText("phone")));
      await waitFor("the cast started", () => /cast: Pixel started \(640x360, 30 fps, sound "aac"\)/.test(logText("laptop")));
      await waitFor("the viewer opened", () => /Cast viewer: http/.test(logText("laptop")));
      await page.getByText("Showing Pixel's screen").waitFor();
      await page.screenshot({ path: path.join(out, "c01-banner.png") });
    });

    await step("the viewer decodes and draws the phone's screen, at its size, with sound", async () => {
      viewer = await ctx.newPage();
      viewer.on("pageerror", (e) => errors.push("viewer: " + e.message));
      viewer.on("console", (m) => log("      viewer console: " + m.text()));
      await viewer.setViewportSize({ width: 1280, height: 720 });
      await viewer.goto(url.replace(/\/#t=/, "/cast#t="));
      const s = await waitFor("pictures drawn", async () => { const s = await viewer.evaluate(() => window.castStats); return s.decoded >= 20 && s; }, 15_000)
        .catch(async (e) => { log("      stats: " + JSON.stringify(await viewer.evaluate(() => window.castStats))); throw e; });
      if (s.w !== 640 || s.h !== 360) throw new Error(`drawn at ${s.w}x${s.h}, want 640x360`);
      if (!/^avc1\.64/.test(s.codec)) throw new Error(`codec ${s.codec}, want High profile avc1.64…`);
      await waitFor("sound decoded", async () => (await viewer.evaluate(() => window.castStats)).played >= 20, 10_000);
      // Real pictures, not a black screen: the test pattern is colourful
      const colours = await viewer.evaluate(() => {
        const c = document.getElementById("screen"), g = c.getContext("2d");
        const d = g.getImageData(0, 0, c.width, c.height).data, seen = new Set();
        for (let i = 0; i < d.length; i += 4 * 997) seen.add((d[i] >> 5) + "," + (d[i + 1] >> 5) + "," + (d[i + 2] >> 5));
        return seen.size;
      });
      if (colours < 8) throw new Error(`only ${colours} colours on screen`);
      await viewer.getByText("Pixel's screen").waitFor();
      await viewer.screenshot({ path: path.join(out, "c02-viewer.png") });
      const s2 = await viewer.evaluate(() => window.castStats);
      log(`      decoded ${s2.decoded} pictures, ${s2.played} sound frames, ${s2.errors} errors, codec ${s2.codec}`);
      if (s2.errors) throw new Error(`${s2.errors} decoder errors`);
    });

    await step("a second viewer opening late starts at once (key frame on request)", async () => {
      const late = await ctx.newPage();
      await late.goto(url.replace(/\/#t=/, "/cast#t="));
      await waitFor("late viewer draws", async () => (await late.evaluate(() => window.castStats)).decoded >= 5, 8_000);
      const s = await late.evaluate(() => window.castStats);
      if (s.errors) throw new Error(`${s.errors} decoder errors in the late viewer`);
      await late.close();
    });

    await step("Stop casting ends it on both sides; the viewer waits for the next cast", async () => {
      await page.getByRole("button", { name: "Stop casting" }).click();
      await waitFor("laptop ended it", () => /cast: Pixel ended/.test(logText("laptop")));
      await waitFor("phone noticed", () => /cast ended/.test(logText("phone")));
      await page.getByText("Showing Pixel's screen").waitFor({ state: "detached" });
      await viewer.getByText("Not casting right now").waitFor({ timeout: 8_000 });
    });

    await step("casting again shows in the same viewer window", async () => {
      await page.locator('[data-act="castreq"]').first().click();
      await viewer.getByText("Not casting right now").waitFor({ state: "hidden", timeout: 15_000 });
      await waitFor("drawing again", async () => (await viewer.evaluate(() => window.castStats)).decoded >= 10, 15_000);
    });

    await step("no script errors", async () => { if (errors.length) throw new Error(errors.join(" | ")); });
    await cleanup(0);
  } catch (e) {
    await cleanup(1);
  }
})();
