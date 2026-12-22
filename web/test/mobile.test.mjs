// The page itself, on an iPhone-sized screen. Needs Playwright; set SHOTS=<folder> to keep pictures.
import assert from "node:assert/strict";
import { writeFileSync } from "node:fs";
import { createRequire } from "node:module";
import path from "node:path";
import { after, before, beforeEach, test } from "node:test";
import { chapter, code, desktop } from "./chapter.mjs";
import { start } from "./server.mjs";

const require = createRequire(import.meta.url);
let playwright = null;
try { playwright = require("playwright"); } catch { /* Skipped below. */ }
const options = { skip: playwright ? false : "Playwright is not installed" };

let server, browser;
before(async () => {
  if (!playwright) return;
  [server, browser] = await Promise.all([start(4330), playwright.chromium.launch()]);
});
after(async () => { await browser?.close(); server?.stop(); });
beforeEach(() => server?.redis("FLUSHALL"));

async function open(url, { scheme = "light", size = { width: 390, height: 844 }, linked } = {}) {
  const context = await browser.newContext({ viewport: size, deviceScaleFactor: 2, isMobile: true, hasTouch: true, colorScheme: scheme, reducedMotion: "reduce" });
  const page = await context.newPage();
  const problems = [];
  page.on("pageerror", (error) => problems.push(error.message));
  page.on("console", (message) => message.type() === "error" && !/status of (401|429)/.test(message.text()) && problems.push(message.text()));
  await page.goto(server.base + url);
  if (linked) await page.getByRole("navigation").waitFor();
  return { page, context, problems };
}

const shot = (page, name) => process.env.SHOTS && page.screenshot({ path: path.join(process.env.SHOTS, `${name}.png`) });
const tab = (page, name) => page.getByRole("navigation").getByRole("button", { name }).tap();

/** Nothing may stick out sideways: not the page, and not inside the part that scrolls. */
async function fits(page, where) {
  const wide = await page.evaluate(() => {
    const found = [];
    if (document.documentElement.scrollWidth > innerWidth) found.push("page");
    for (const element of document.querySelectorAll("body *")) {
      const style = getComputedStyle(element);
      const box = element.getBoundingClientRect();
      if (!box.width || element.closest('[aria-label="Filter members"]')) continue;
      if (box.right > innerWidth + 0.5 || box.left < -0.5) found.push(`${element.tagName}.${element.className}`);
      else if (/auto|scroll/.test(style.overflowX) && element.scrollWidth > element.clientWidth) found.push(`scrolls: ${element.className}`);
    }
    return found;
  });
  assert.deepEqual(wide, [], where);
}

/** Square cards, buttons and inputs; round pills. */
async function shapes(page) {
  const wrong = await page.evaluate(() =>
    [...document.querySelectorAll("button, input, section, dialog, [class*=pill i]")]
      .filter((element) => {
        const round = parseFloat(getComputedStyle(element).borderTopLeftRadius) > 0;
        const pill = /pill(?!s)|filter(?!s)/i.test(String(element.className));
        return round !== pill && !/pills/.test(String(element.className));
      })
      .map((element) => `${element.tagName}.${element.className}`));
  assert.deepEqual(wrong, []);
}

for (const scheme of ["light", "dark"]) {
  test(`every screen fits and follows the design system (${scheme})`, options, async () => {
    const laptop = desktop(server.base);
    await laptop.call("PUT", "snapshot", chapter());
    const { page, context, problems } = await open("/mobile", { scheme });
    await page.getByLabel("6-digit code").waitFor();
    await fits(page, "code screen");
    await shapes(page);
    await shot(page, `${scheme}-1-code`);
    await page.getByLabel("6-digit code").pressSequentially(await code(laptop)); // The sixth digit sends it.
    await page.getByText("Cash on hand").waitFor();
    for (const text of ["$18,450.25", "$1,025.50", "4 members overdue", "$6,125.00 of $9,000.00", "$2,875.00 to go"]) await page.getByText(text).first().waitFor();
    assert.match(await page.locator("header").innerText(), /Example Chapter\s+Last synced \d/);
    await fits(page, "overview");
    await shapes(page);
    await shot(page, `${scheme}-2-overview`);

    await tab(page, "Members");
    await fits(page, "members");
    await shapes(page);
    await shot(page, `${scheme}-3-members`);
    const rows = page.locator("main li");
    for (const [name, count] of [["Overdue", 4], ["Payment Plan", 2], ["Cleared", 12], ["All", 16]]) {
      await page.getByRole("button", { name: `${name} ${count}`, exact: true }).tap();
      assert.equal(await rows.count(), count, name);
    }
    await page.getByLabel("Search members").fill("jose mue"); // Accents don't matter.
    assert.equal(await rows.count(), 1);
    await page.getByLabel("Clear search").tap();
    await page.getByRole("button", { name: /Casey Placeholder/ }).tap();
    await page.getByRole("dialog").waitFor();
    await fits(page, "member sheet");
    await shapes(page);
    await shot(page, `${scheme}-4-sheet`);
    await page.getByLabel("Close").tap();

    await tab(page, "Clearance");
    await page.getByText("12 cleared · 4 not cleared").waitFor();
    assert.doesNotMatch(await page.locator("main").innerText(), /\$/, "no amounts at the door");
    await fits(page, "clearance");
    await shot(page, `${scheme}-5-clearance`);
    assert.deepEqual(problems, []);
    await context.close();
  });
}

test("a QR link pairs by itself, and changes show until the laptop takes them", options, async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  const { page, context, problems } = await open(`/mobile?code=${await code(laptop)}`, { linked: true });
  assert.equal(new URL(page.url()).search, "", "the code leaves the address bar");
  await tab(page, "Members");
  await page.getByRole("button", { name: /Casey Placeholder/ }).tap();
  const sheet = page.getByRole("dialog");

  await page.route("**/api/sync/actions", async (route) => { await new Promise((resolve) => setTimeout(resolve, 600)); await route.continue(); });
  await sheet.getByRole("button", { name: "Mark paid" }).first().tap();
  assert.equal((await (await laptop.call("GET", "snapshot")).json()).actions.length, 0, "one tap does not move money");
  const sent = page.waitForResponse("**/api/sync/actions");
  await sheet.getByRole("button", { name: "Confirm $150.00" }).tap();
  await sheet.getByText("Paid · pending sync").waitFor({ timeout: 400 }); // Before the server has answered.
  await sheet.getByText("$450.00").waitFor();
  await shot(page, "pending-sheet");
  assert.equal((await sent).status(), 202);
  await sheet.getByRole("button", { name: "Alumni" }).tap();
  await page.waitForResponse("**/api/sync/actions");
  await sheet.getByLabel("Add a note").fill("  Pays on Fridays ");
  const noted = page.waitForResponse("**/api/sync/actions");
  await sheet.getByRole("button", { name: "Save note" }).tap();
  assert.equal(await sheet.getByLabel("Add a note").inputValue(), "");
  await noted;
  await page.getByLabel("Close").tap();
  await page.locator("dialog").waitFor({ state: "detached" });
  assert.equal(await page.getByText("Pending desktop sync").count(), 1);
  await shot(page, "pending-list");
  await tab(page, "Overview");
  await page.getByText("$875.50").waitFor();
  await page.getByText("$150.00 marked paid on a phone is added here and to the IHQ bill after your laptop syncs.").waitFor();
  await shot(page, "pending-overview");
  await tab(page, "Clearance");
  await page.locator("li", { hasText: "Casey Placeholder" }).getByText("Pending desktop sync").waitFor();
  await tab(page, "Overview");

  // Still there after a reload, because the server keeps the change.
  await page.reload();
  await page.getByText("$875.50").waitFor();

  const { actions } = await (await laptop.call("GET", "snapshot")).json();
  assert.deepEqual(actions.map((action) => action.type), ["MARK_PAYMENT_PAID", "UPDATE_MEMBER_STATUS", "ADD_MEMBER_NOTE"]);
  assert.equal(actions[2].payload.note, "Pays on Fridays");
  const saved = chapter();
  saved.members[2] = { ...saved.members[2], balanceCents: 45000, overdueCents: 0, status: "Alumni" };
  saved.paymentPlans[0].installments[1] = { ...saved.paymentPlans[0].installments[1], paidCents: 15000, overdue: false };
  saved.summary = { ...saved.summary, cashOnHandCents: 1860025, overdueCents: 87550 };
  await laptop.call("PUT", "snapshot", saved);
  await page.getByLabel("Refresh").tap(); // Saved but not acknowledged yet: nothing may count twice.
  await page.getByText("$18,600.25").waitFor();
  await page.getByText("$875.50").waitFor();
  await laptop.call("POST", "actions/ack", { actionIds: actions.map((action) => action.id) });
  await page.getByLabel("Refresh").tap();
  await tab(page, "Members");
  await page.getByText("Pending desktop sync").waitFor({ state: "detached" });
  await page.getByRole("button", { name: /Casey Placeholder.*\$450\.00/ }).waitFor();
  assert.deepEqual(problems, []);

  await laptop.call("POST", "pair/revoke");
  await page.getByLabel("Refresh").tap();
  await page.getByText("This phone isn't linked any more.").waitFor();
  await context.close();
});

test("a change that can't be saved is put back and says so", options, async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  const { page, context } = await open(`/mobile?code=${await code(laptop)}`, { linked: true });
  await tab(page, "Members");
  await page.getByRole("button", { name: /Bailey Sample/ }).tap();
  await page.route("**/api/sync/actions", (route) => route.abort());
  await page.getByRole("dialog").getByRole("button", { name: "Inactive" }).tap();
  await page.getByRole("dialog").getByText("Not saved. Check your connection and try again.").waitFor();
  assert.equal(await page.getByRole("dialog").getByRole("button", { name: "Member", exact: true }).getAttribute("aria-pressed"), "true");
  await shot(page, "not-saved");
  await context.close();
});

test("wrong codes explain themselves, and a used link doesn't lock out a linked phone", options, async () => {
  const laptop = desktop(server.base);
  const good = await code(laptop);
  const { page, context } = await open(`/mobile?code=${good === "000000" ? "000001" : "000000"}`);
  await page.getByText("That code is wrong or has expired.").waitFor();
  await fits(page, "wrong code");
  await shot(page, "wrong-code");
  await page.getByLabel("6-digit code").pressSequentially(good);
  await page.getByText("This phone is linked. Your chapter shows up here").waitFor();
  await page.goto(`${server.base}/mobile?code=${good}`);
  await page.getByText("This phone is linked. Your chapter shows up here").waitFor();
  await page.getByText("That code is wrong or has expired.").waitFor();
  await context.close();
});

test("the worst chapter still fits a small phone", options, async () => {
  const laptop = desktop(server.base);
  const long = "Wolfeschlegelsteinhausenbergerdorff-Featherstonehaugh";
  const members = Array.from({ length: 600 }, (_, i) => ({ id: `m${i}`, name: i % 3 ? `Member ${i}` : `${long} ${i}`, status: "Inactive", balanceCents: 123456789, overdueCents: 123456789 }));
  const saved = await laptop.call("PUT", "snapshot", {
    ...chapter("2026-06-01T12:00:00Z"),
    summary: { chapterName: `${long} Chapter`, cashOnHandCents: -99999999999, overdueCents: 123456789 * 600, ihq: { totalCents: 99999999999, collectedCents: 99999999998, dueDate: "2031-12-31" } },
    members,
    paymentPlans: members.map((member) => ({ id: `p-${member.id}`, memberId: member.id, cadence: "Every 45 days", installments: Array.from({ length: 3 }, (_, i) => ({ id: `${member.id}-${i}`, dueDate: "2031-12-31", amountCents: 123456789, paidCents: 1, overdue: true })) })),
    socialClearance: members.map((member) => ({ memberId: member.id, cleared: false })),
    chairBudgets: [{ id: "b", name: long, capCents: 0, spentCents: 99999999999 }],
  });
  assert.equal(saved.status, 200);
  const { page, context, problems } = await open(`/mobile?code=${await code(laptop)}`, { linked: true, size: { width: 320, height: 568 } });
  await page.getByText("Cash on hand").waitFor();
  await fits(page, "overview");
  await shot(page, "worst-overview");
  await tab(page, "Members");
  await fits(page, "members");
  await shot(page, "worst-members");
  await page.locator("main li button").first().tap();
  await page.getByRole("dialog").getByRole("button", { name: "Mark paid" }).first().tap();
  await fits(page, "sheet");
  await shot(page, "worst-sheet");
  await page.getByLabel("Close").tap();
  await tab(page, "Clearance");
  await fits(page, "clearance");
  await shot(page, "worst-clearance");
  assert.deepEqual(problems, []);
  await context.close();
});

test("the website's own styles don't change this page", options, async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  const { page, context } = await open(`/mobile?code=${await code(laptop)}`, { linked: true });
  const pictures = async () => {
    const taken = [];
    for (const name of ["Overview", "Members", "Clearance"]) {
      await tab(page, name);
      await page.waitForFunction(() => !document.querySelector("button:active"));
      taken.push(await page.screenshot());
    }
    await tab(page, "Members");
    await page.getByRole("button", { name: /Casey Placeholder/ }).tap();
    await page.getByRole("dialog").waitFor();
    taken.push(await page.screenshot());
    await page.getByLabel("Close").tap();
    await page.locator("dialog").waitFor({ state: "detached" });
    return taken.map((picture) => picture.toString("base64"));
  };
  const plain = await pictures();
  await page.evaluate(() => {
    const style = document.createElement("style");
    // The live website's rules for plain tags, then harsher ones.
    style.textContent = `:root { --accent: #2f6bff; --muted: red; --text: red; color-scheme: dark } *, :after, :before { box-sizing: border-box }
      input { font-size: max(16px, 1em) } body { min-height: 100svh; line-height: 1.7; overflow-x: clip } h1, h2 { text-wrap: balance } dd, p { text-wrap: pretty }
      h1, h2, h3 { font-family: var(--font-inter); font-weight: 700; font-feature-settings: "kern" } h1 { line-height: .95; letter-spacing: -.05em } h2 { line-height: 1.05; letter-spacing: -.035em }
      button { font: inherit } a, button { color: inherit } :focus-visible { outline: 2px solid red; border-radius: 8px } * { scrollbar-width: thin; scrollbar-color: red transparent }
      * { box-sizing: content-box } html { scroll-behavior: smooth } body { margin: 30px; background: #0a0f1c; color: red; font: italic 24px serif; letter-spacing: .1em }
      h1, h2, h3, p, li, dt, dd, label { margin: 20px; font: 700 40px serif; color: red; letter-spacing: .1em; max-width: 9ch; text-transform: uppercase }
      section, header, nav, main, form, ul, dl { padding: 60px; margin: 10px; border-radius: 20px } button, input, dialog { border-radius: 16px; padding: 20px; background: red }`;
    document.head.prepend(style);
  });
  const styled = await pictures();
  if (process.env.SHOTS) for (const [name, set] of [["plain", plain], ["styled", styled]]) set.forEach((data, i) => writeFileSync(path.join(process.env.SHOTS, `${name}-${i}.png`), data, "base64"));
  styled.forEach((picture, i) => assert.ok(picture === plain[i], `screen ${i + 1} changed`));
  await context.close();
});

test("it can be added to a home screen", options, async () => {
  const { page, context } = await open("/mobile");
  const head = await page.evaluate(() => ({
    manifest: document.querySelector("link[rel=manifest]").getAttribute("href"),
    icon: document.querySelector("link[rel=apple-touch-icon]").getAttribute("href"),
    capable: document.querySelector('meta[name="apple-mobile-web-app-capable"]').content,
    title: document.querySelector('meta[name="apple-mobile-web-app-title"]').content,
    robots: document.querySelector("meta[name=robots]").content,
    viewport: document.querySelector("meta[name=viewport]").content,
  }));
  assert.deepEqual([head.capable, head.title, head.robots], ["yes", "DuesDesk", "noindex, nofollow"]);
  assert.match(head.viewport, /viewport-fit=cover/);
  const manifest = await (await fetch(server.base + head.manifest)).json();
  assert.deepEqual([manifest.start_url, manifest.display], ["/mobile", "standalone"]);
  for (const src of [head.icon, ...manifest.icons.map((icon) => icon.src)]) assert.equal((await fetch(server.base + src)).headers.get("content-type"), "image/png");
  await context.close();
});
