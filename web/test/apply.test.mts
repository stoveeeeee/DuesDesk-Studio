import assert from "node:assert/strict";
import { test } from "node:test";
import { applyActions } from "../lib/sync/apply.ts";
import { chapter } from "./chapter.mjs";

const base = { id: "a", createdAt: "2026-12-22T00:00:00.000Z" };
const pay = (memberId, installmentId) => ({ ...base, type: "MARK_PAYMENT_PAID", payload: { memberId, installmentId, paidOn: "2026-12-22" } });
const member = (view, id) => view.snapshot.members.find((item) => item.id === id);

test("a payment comes off the balance, and off what is overdue first", () => {
  const before = chapter();
  const view = applyActions(before, [pay("m2", "i2")]);
  assert.deepEqual([member(view, "m2").balanceCents, member(view, "m2").overdueCents], [45000, 0]);
  assert.equal(view.snapshot.summary.overdueCents, before.summary.overdueCents - 15000);
  assert.equal(view.pendingPaidCents, 15000);
  assert.equal(view.snapshot.summary.cashOnHandCents, before.summary.cashOnHandCents, "cash waits for the laptop");
});

test("only what is left of a part-paid installment counts", () => {
  assert.equal(applyActions(chapter(), [pay("m2", "i3")]).pendingPaidCents, 10000);
});

test("the overdue total always equals the members' overdue amounts", () => {
  const view = applyActions(chapter(), [pay("m2", "i3"), pay("m2", "i2"), pay("m8", "j2"), pay("m8", "j1")]);
  assert.equal(view.snapshot.summary.overdueCents, view.snapshot.members.reduce((sum, item) => sum + item.overdueCents, 0));
});

test("the same payment twice, or one the laptop already saved, counts once", () => {
  const once = applyActions(chapter(), [pay("m2", "i2")]);
  assert.deepEqual(applyActions(chapter(), [pay("m2", "i2"), pay("m2", "i2")]).snapshot, once.snapshot);
  const again = applyActions(once.snapshot, [pay("m2", "i2")]);
  assert.deepEqual(again.snapshot, once.snapshot);
  assert.equal(again.pendingPaidCents, 0);
});

test("changes for someone who is no longer there, or another member's installment, do nothing", () => {
  const view = applyActions(chapter(), [pay("gone", "i2"), pay("m1", "i2")]);
  assert.deepEqual(view.snapshot, chapter(view.snapshot.updatedAt));
  assert.equal(view.pendingMembers.size, 0);
});
