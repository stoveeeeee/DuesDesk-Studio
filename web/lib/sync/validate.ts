import { MEMBER_STATUSES, type MemberStatus, type MobileAction, type Snapshot } from "./types";

/** A request that is well-formed JSON but not something DuesDesk sends. The message names the field, never its value. */
export class InvalidInput extends Error {}

type Fields = Readonly<Record<string, unknown>>;

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const MAX_CENTS = 1_000_000_000_00;

export function isUuid(value: unknown): value is string {
  return typeof value === "string" && UUID.test(value);
}

function fail(path: string, expected: string): never {
  throw new InvalidInput(`${path} must be ${expected}.`);
}

function object(value: unknown, path: string): Fields {
  if (typeof value !== "object" || value === null || Array.isArray(value)) fail(path, "an object");
  return value as Fields;
}

function text(value: unknown, path: string, max: number, min = 1): string {
  if (typeof value !== "string" || value.trim().length < min || value.length > max) fail(path, `text of ${min} to ${max} characters`);
  return value;
}

function cents(value: unknown, path: string, min = 0): number {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < min || value > MAX_CENTS) fail(path, "a whole number of cents");
  return value;
}

function flag(value: unknown, path: string): boolean {
  if (typeof value !== "boolean") fail(path, "true or false");
  return value;
}

function day(value: unknown, path: string): string {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(value)) fail(path, "a date like 2026-12-31");
  const date = new Date(`${value}T00:00:00Z`);
  if (Number.isNaN(date.getTime()) || date.toISOString().slice(0, 10) !== value) fail(path, "a real date");
  return value;
}

function instant(value: unknown, path: string): string {
  if (typeof value !== "string" || !/^\d{4}-\d{2}-\d{2}T/.test(value) || Number.isNaN(Date.parse(value))) fail(path, "a date and time");
  return new Date(value).toISOString();
}

function status(value: unknown, path: string): MemberStatus {
  return MEMBER_STATUSES.find((known) => known === value) ?? fail(path, `one of ${MEMBER_STATUSES.join(", ")}`);
}

function list<T>(value: unknown, path: string, max: number, read: (item: Fields, path: string) => T): T[] {
  if (!Array.isArray(value) || value.length > max) fail(path, `a list of up to ${max}`);
  return value.map((item: unknown, index) => read(object(item, `${path}[${index}]`), `${path}[${index}]`));
}

/** Builds a new object from known fields only, so a phone number or email sent by mistake is never stored. */
export function readSnapshot(input: unknown): Snapshot {
  const root = object(input, "snapshot");
  const summary = object(root["summary"], "summary");
  const ihq = summary["ihq"] == null ? null : object(summary["ihq"], "summary.ihq");
  return {
    updatedAt: instant(root["updatedAt"], "updatedAt"),
    summary: {
      chapterName: text(summary["chapterName"], "summary.chapterName", 120, 0),
      cashOnHandCents: cents(summary["cashOnHandCents"], "summary.cashOnHandCents", -MAX_CENTS),
      overdueCents: cents(summary["overdueCents"], "summary.overdueCents"),
      ihq: ihq && {
        totalCents: cents(ihq["totalCents"], "summary.ihq.totalCents"),
        collectedCents: cents(ihq["collectedCents"], "summary.ihq.collectedCents"),
        dueDate: ihq["dueDate"] == null ? null : day(ihq["dueDate"], "summary.ihq.dueDate"),
      },
    },
    members: list(root["members"], "members", 5000, (item, path) => ({
      id: text(item["id"], `${path}.id`, 64),
      name: text(item["name"], `${path}.name`, 200),
      status: status(item["status"], `${path}.status`),
      balanceCents: cents(item["balanceCents"], `${path}.balanceCents`),
      overdueCents: cents(item["overdueCents"], `${path}.overdueCents`),
    })),
    paymentPlans: list(root["paymentPlans"], "paymentPlans", 5000, (item, path) => ({
      id: text(item["id"], `${path}.id`, 64),
      memberId: text(item["memberId"], `${path}.memberId`, 64),
      cadence: text(item["cadence"], `${path}.cadence`, 40, 0),
      installments: list(item["installments"], `${path}.installments`, 400, (row, rowPath) => ({
        id: text(row["id"], `${rowPath}.id`, 64),
        dueDate: day(row["dueDate"], `${rowPath}.dueDate`),
        amountCents: cents(row["amountCents"], `${rowPath}.amountCents`),
        paidCents: cents(row["paidCents"], `${rowPath}.paidCents`),
        overdue: flag(row["overdue"], `${rowPath}.overdue`),
      })),
    })),
    socialClearance: list(root["socialClearance"], "socialClearance", 5000, (item, path) => ({
      memberId: text(item["memberId"], `${path}.memberId`, 64),
      cleared: flag(item["cleared"], `${path}.cleared`),
    })),
    chairBudgets: list(root["chairBudgets"], "chairBudgets", 200, (item, path) => ({
      id: text(item["id"], `${path}.id`, 64),
      name: text(item["name"], `${path}.name`, 120),
      capCents: cents(item["capCents"], `${path}.capCents`),
      spentCents: cents(item["spentCents"], `${path}.spentCents`),
    })),
  };
}

export function readAction(input: unknown): MobileAction {
  const root = object(input, "action");
  const id = root["id"];
  if (!isUuid(id)) fail("id", "a UUID");
  const base = { id: id.toLowerCase(), createdAt: instant(root["createdAt"], "createdAt") };
  const payload = object(root["payload"], "payload");
  const memberId = text(payload["memberId"], "payload.memberId", 64);
  switch (root["type"]) {
    case "MARK_PAYMENT_PAID":
      return {
        ...base,
        type: "MARK_PAYMENT_PAID",
        payload: {
          memberId,
          installmentId: text(payload["installmentId"], "payload.installmentId", 64),
          paidOn: day(payload["paidOn"], "payload.paidOn"),
        },
      };
    case "UPDATE_MEMBER_STATUS":
      return { ...base, type: "UPDATE_MEMBER_STATUS", payload: { memberId, status: status(payload["status"], "payload.status") } };
    case "ADD_MEMBER_NOTE":
      return { ...base, type: "ADD_MEMBER_NOTE", payload: { memberId, note: text(payload["note"], "payload.note", 1000).trim() } };
    default:
      return fail("type", "MARK_PAYMENT_PAID, UPDATE_MEMBER_STATUS or ADD_MEMBER_NOTE");
  }
}

export function readActionIds(input: unknown): string[] {
  const ids = object(input, "body")["actionIds"];
  if (!Array.isArray(ids) || ids.length > 1000 || !ids.every(isUuid)) fail("actionIds", "a list of up to 1000 UUIDs");
  return (ids as string[]).map((id) => id.toLowerCase());
}

export function readCode(input: unknown): string | null {
  const code = object(input, "body")["code"];
  return typeof code === "string" && /^\d{6}$/.test(code) ? code : null;
}
