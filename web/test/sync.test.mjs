import assert from "node:assert/strict";
import { createHash, randomBytes, randomUUID } from "node:crypto";
import { after, before, beforeEach, test } from "node:test";
import { chapter, code, desktop } from "./chapter.mjs";
import { start } from "./server.mjs";

const DAYS_90 = 90 * 24 * 60 * 60;
let server;
before(async () => { server = await start(4310); });
after(() => server?.stop());
beforeEach(() => server.redis("FLUSHALL"));

const phone = (path, { method = "GET", body, cookie, headers = {} } = {}) =>
  fetch(`${server.base}/api/sync/${path}`, {
    method,
    headers: { ...(body === undefined ? {} : { "Content-Type": "application/json" }), ...(cookie ? { Cookie: cookie } : {}), ...headers },
    ...(body === undefined ? {} : { body: typeof body === "string" ? body : JSON.stringify(body) }),
  });
const claim = (value, headers) => phone("pair/claim", { method: "POST", body: { code: value }, headers });
const cookieOf = (response) => response.headers.get("set-cookie").split(";")[0];
const link = async (laptop) => cookieOf(await claim(await code(laptop)));
const action = (type, payload) => ({ id: randomUUID(), type, payload, createdAt: new Date().toISOString() });
const markPaid = () => action("MARK_PAYMENT_PAID", { memberId: "m2", installmentId: "i2", paidOn: "2026-12-22" });
const near = (value, target) => assert.ok(value > target - 10 && value <= target, `${value} should be about ${target}`);

test("the whole trip: snapshot, code, claim, read, change, acknowledge", async () => {
  const laptop = desktop(server.base);
  const snapshot = chapter();
  assert.equal((await laptop.call("PUT", "snapshot", snapshot)).status, 200);
  assert.equal(await server.redis("GET", `sync:auth:${laptop.syncId}`), laptop.secretHash);
  near(await server.redis("TTL", `sync:snapshot:${laptop.syncId}`), DAYS_90);

  const started = await laptop.call("POST", "pair/start");
  assert.equal(started.status, 200);
  const pairing = await started.json();
  assert.match(pairing.code, /^\d{6}$/);
  assert.deepEqual(Object.keys(pairing).sort(), ["code", "expiresAt"]);
  near((Date.parse(pairing.expiresAt) - Date.now()) / 1000, 600);
  near(await server.redis("TTL", `sync:pair:${pairing.code}`), 600);
  assert.deepEqual(JSON.parse(await server.redis("GET", `sync:pair:${pairing.code}`)), { syncId: laptop.syncId, syncSecretHash: laptop.secretHash });

  const claimed = await claim(pairing.code);
  assert.equal(claimed.status, 200);
  const header = claimed.headers.get("set-cookie");
  for (const part of [/HttpOnly/i, /Secure/i, /SameSite=lax/i, /Path=\//i, new RegExp(`Max-Age=${DAYS_90}`)]) assert.match(header, part);
  const cookie = cookieOf(claimed);
  const token = cookie.split("=")[1];
  const sessionKey = `sync:session:${createHash("sha256").update(token).digest("hex")}`;
  assert.equal(await server.redis("GET", sessionKey), laptop.syncId);
  assert.equal(await server.redis("EXISTS", `sync:pair:${pairing.code}`), 0);
  assert.equal((await claim(pairing.code)).status, 401, "a code works once");

  await server.redis("EXPIRE", sessionKey, 1000);
  const read = await phone("snapshot", { cookie });
  assert.equal(read.status, 200);
  assert.match(read.headers.get("cache-control"), /no-store/);
  assert.deepEqual(await read.json(), { snapshot, actions: [] });
  near(await server.redis("TTL", sessionKey), DAYS_90); // Using it starts the 90 days again.

  const changes = [markPaid(), action("UPDATE_MEMBER_STATUS", { memberId: "m3", status: "Alumni" }), action("ADD_MEMBER_NOTE", { memberId: "m3", note: "Pays on Fridays" })];
  for (const change of changes) assert.equal((await phone("actions", { method: "POST", body: change, cookie })).status, 202);
  assert.deepEqual((await (await phone("snapshot", { cookie })).json()).actions, changes);
  assert.deepEqual((await (await laptop.call("GET", "snapshot")).json()).actions, changes, "the laptop sees them too, in order");
  assert.deepEqual(await (await laptop.call("GET", "actions")).json(), { actions: changes }, "and can ask for just those");
  assert.equal((await phone("actions", { cookie })).status, 401, "which is only for the laptop");

  const ack = await laptop.call("POST", "actions/ack", { actionIds: [changes[0].id, changes[2].id, randomUUID()] });
  assert.deepEqual([ack.status, await ack.json()], [200, { removed: 2 }]);
  assert.deepEqual((await (await phone("snapshot", { cookie })).json()).actions, [changes[1]]);

  // A phone that never heard back sends the same change again, after the laptop already took it.
  assert.equal((await phone("actions", { method: "POST", body: changes[0], cookie })).status, 202);
  assert.deepEqual((await (await phone("snapshot", { cookie })).json()).actions, [changes[1]]);
});

test("a wrong, malformed, expired or replaced code is 401", async () => {
  const laptop = desktop(server.base);
  const first = await code(laptop);
  const wrong = first === "123456" ? "654321" : "123456";
  for (const value of [wrong, "12345", "abcdef", "", 123456, null]) assert.equal((await claim(value)).status, 401);
  const second = await code(laptop);
  assert.equal((await claim(first)).status, first === second ? 200 : 401, "a new code cancels the last one");
  await server.redis("PEXPIRE", `sync:pair:${second}`, 1);
  await new Promise((resolve) => setTimeout(resolve, 20));
  assert.equal((await claim(second)).status, 401);
});

test("two phones can't use the same code", async () => {
  const value = await code(desktop(server.base));
  const results = await Promise.all(Array.from({ length: 5 }, () => claim(value)));
  assert.deepEqual(results.map((response) => response.status).sort(), [200, 401, 401, 401, 401]);
});

test("guessing codes is stopped, even all at once", async () => {
  const laptop = desktop(server.base);
  const value = await code(laptop);
  const guess = value === "111111" ? "222222" : "111111";
  const from = (address) => ({ "x-forwarded-for": address });
  const results = await Promise.all(Array.from({ length: 30 }, () => claim(guess, from("203.0.113.5"))));
  assert.equal(results.filter((response) => response.status === 401).length, 10);
  assert.equal(results.filter((response) => response.status === 429).length, 20);
  assert.equal((await claim(value, from("203.0.113.5"))).status, 429);
  assert.equal((await claim(value, from("198.51.100.7"))).status, 200, "another network is not held up");
});

test("requests without the right login are 401", async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  const other = randomBytes(32).toString("base64url");
  const stranger = desktop(server.base);
  const cookie = await link(laptop);
  const statuses = {
    "read, nothing sent": phone("snapshot"),
    "read, made-up cookie": phone("snapshot", { cookie: `__Host-duesdesk-mobile=${other}` }),
    "read, wrong secret": laptop.call("GET", "snapshot", undefined, other),
    "read, unknown desktop": stranger.call("GET", "snapshot"),
    "write, wrong secret": laptop.call("PUT", "snapshot", chapter(), other),
    "write, short secret": laptop.call("PUT", "snapshot", chapter(), "abc"),
    "write, phone cookie": phone("snapshot", { method: "PUT", body: chapter(), cookie }),
    "code, wrong secret": laptop.call("POST", "pair/start", undefined, other),
    "code, nothing sent": phone("pair/start", { method: "POST" }),
    "unlink, phone cookie": phone("pair/revoke", { method: "POST", cookie }),
    "unlink, unknown desktop": stranger.call("POST", "pair/revoke"),
    "change, nothing sent": phone("actions", { method: "POST", body: markPaid() }),
    "change, desktop secret": laptop.call("POST", "actions", markPaid()),
    "acknowledge, phone cookie": phone("actions/ack", { method: "POST", body: { actionIds: [] }, cookie }),
    "acknowledge, wrong secret": laptop.call("POST", "actions/ack", { actionIds: [] }, other),
  };
  for (const [name, response] of Object.entries(statuses)) assert.equal((await response).status, 401, name);
});

test("chapters never see each other", async () => {
  const [one, two] = [desktop(server.base), desktop(server.base)];
  await one.call("PUT", "snapshot", chapter());
  await two.call("PUT", "snapshot", { ...chapter(), members: [], paymentPlans: [], socialClearance: [] });
  const [phoneOne, phoneTwo] = [await link(one), await link(two)];
  await phone("actions", { method: "POST", body: markPaid(), cookie: phoneOne });
  const seen = await (await phone("snapshot", { cookie: phoneTwo })).json();
  assert.deepEqual([seen.snapshot.members, seen.actions], [[], []]);
});

test("unlinking stops every phone and the code on screen", async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  const cookies = [await link(laptop), await link(laptop)];
  const showing = await code(laptop);
  const revoked = await laptop.call("POST", "pair/revoke");
  assert.deepEqual([revoked.status, await revoked.json()], [200, { revoked: 2 }]);
  for (const cookie of cookies) {
    assert.equal((await phone("snapshot", { cookie })).status, 401);
    assert.equal((await phone("actions", { method: "POST", body: markPaid(), cookie })).status, 401);
  }
  assert.equal((await claim(showing)).status, 401);
  assert.equal((await phone("snapshot", { cookie: await link(laptop) })).status, 200, "a new code links again");
});

test("bad snapshots are refused and unknown fields are dropped", async () => {
  const laptop = desktop(server.base);
  const put = async (body) => (await laptop.call("PUT", "snapshot", body)).status;
  assert.equal(await put("{"), 400);
  assert.equal(await put({}), 400);
  assert.equal(await put({ ...chapter(), summary: { ...chapter().summary, cashOnHandCents: 10.5 } }), 400);
  assert.equal(await put({ ...chapter(), chairBudgets: [{ id: "x".repeat(1024 * 1024), name: "Big", capCents: 1, spentCents: 1 }] }), 413);
  assert.equal(await server.redis("EXISTS", `sync:snapshot:${laptop.syncId}`), 0);
  const extra = chapter();
  extra.members[0] = { ...extra.members[0], phoneNumber: "555-0100", email: "someone@example.com" };
  assert.equal(await put(extra), 200);
  assert.doesNotMatch(await server.redis("GET", `sync:snapshot:${laptop.syncId}`), /555-0100|example\.com|phoneNumber/);
  // Just under 1 MB, with names that take more than one byte a letter.
  const members = Array.from({ length: 4000 }, (_, i) => ({ id: `m${i}`, name: `Zoë ${"é".repeat(60)}`, status: "Member", balanceCents: 1, overdueCents: 0 }));
  assert.equal(await put({ ...chapter(), members, paymentPlans: [], socialClearance: [] }), 200);
  assert.equal((await (await laptop.call("GET", "snapshot")).json()).snapshot.members.length, 4000);
});

test("bad changes and changes from another site are refused", async () => {
  const cookie = await link(desktop(server.base));
  const send = async (body, headers) => (await phone("actions", { method: "POST", body, cookie, headers })).status;
  for (const bad of [
    { ...markPaid(), id: "1" },
    { ...markPaid(), type: "DELETE_MEMBER" },
    { ...markPaid(), payload: { memberId: "m2" } },
    action("MARK_PAYMENT_PAID", { memberId: "m2", installmentId: "i2", paidOn: "2026-02-31" }),
    action("UPDATE_MEMBER_STATUS", { memberId: "m2", status: "President" }),
    action("ADD_MEMBER_NOTE", { memberId: "m2", note: "   " }),
  ]) assert.equal(await send(bad), 400);
  assert.equal(await send(markPaid(), { Origin: "https://other.example" }), 403);
  assert.equal(await send(markPaid(), { "Content-Type": "text/plain" }), 415);
  assert.equal(await send(markPaid(), { Origin: server.base }), 202);
});

test("the log never holds a member's data", async () => {
  const laptop = desktop(server.base);
  await laptop.call("PUT", "snapshot", chapter());
  await server.redis("SET", `sync:actions:${laptop.syncId}`, "Bailey Sample"); // The wrong kind of value makes Redis fail.
  const response = await laptop.call("GET", "snapshot");
  assert.equal(response.status, 500);
  assert.doesNotMatch(await response.text(), /Bailey|WRONGTYPE/);
  assert.match(server.log(), /sync request failed: GET \/api\/sync\/snapshot/);
  assert.doesNotMatch(server.log(), /Bailey|WRONGTYPE/);
});

test("turning Mobile Access off deletes everything, and only for that desktop", async () => {
  const laptop = desktop(server.base), other = desktop(server.base);
  for (const each of [laptop, other]) await each.call("PUT", "snapshot", chapter());
  const phones = async (each) => (await (await each.call("GET", "pair/status")).json()).phones;
  assert.equal(await phones(laptop), 0);
  const cookies = [await link(laptop), await link(laptop)];
  const otherPhone = await link(other);
  assert.deepEqual([await phones(laptop), await phones(other)], [2, 1]);
  assert.equal((await phone("actions", { method: "POST", body: markPaid(), cookie: cookies[0] })).status, 202);
  const waitingCode = await code(laptop);

  assert.equal((await laptop.call("DELETE", "snapshot", undefined, randomBytes(32).toString("base64url"))).status, 401);
  assert.equal((await phone("snapshot", { method: "DELETE", cookie: cookies[0] })).status, 401, "a phone can't delete it");
  assert.equal((await laptop.call("DELETE", "snapshot")).status, 200);

  const left = await server.redis("KEYS", "sync:*");
  assert.deepEqual(left.filter((key) => key.includes(laptop.syncId) && !key.startsWith("sync:limit:")), []);
  for (const cookie of cookies) assert.equal((await phone("snapshot", { cookie })).status, 401);
  assert.equal((await claim(waitingCode)).status, 401);
  assert.equal((await laptop.call("GET", "pair/status")).status, 401);
  assert.equal((await phone("snapshot", { cookie: otherPhone })).status, 200);
});
