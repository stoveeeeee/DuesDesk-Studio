// A made-up chapter, and a stand-in for the desktop app.
import { createHash, randomBytes, randomUUID } from "node:crypto";

const PEOPLE = [
  ["Alex Example", 0, 0], ["Bailey Sample", 45000, 45000], ["Casey Placeholder", 60000, 15000], ["Devon Testcase", 30000, 0],
  ["Emery Mockup", 0, 0], ["Finley Demo", 12550, 12550], ["Gray Fixture", 0, 0], ["Harper Specimen", 0, 0],
  ["Indigo Prototype", 90000, 30000], ["José Muestra", 0, 0], ["Kendall Dummy", 2500, 0], ["Lennon Stand-In", 0, 0],
  ["Maximiliana Featherstonehaugh-Worthington", 123456, 0], ["Noor Trial", 0, 0], ["Oakley Draft", 0, 0], ["Parker Model", 0, 0],
];

export function chapter(updatedAt = new Date().toISOString()) {
  const members = PEOPLE.map(([name, balanceCents, overdueCents], i) => ({ id: `m${i}`, name, status: i === 14 ? "Inactive" : "Member", balanceCents, overdueCents }));
  return {
    updatedAt,
    summary: {
      chapterName: "Example Chapter",
      cashOnHandCents: 1845025,
      overdueCents: members.reduce((sum, member) => sum + member.overdueCents, 0),
      ihq: { totalCents: 900000, collectedCents: 612500, dueDate: "2027-02-15" },
    },
    members,
    paymentPlans: [
      { id: "p2", memberId: "m2", cadence: "Monthly", installments: [
        { id: "i1", dueDate: "2026-10-01", amountCents: 15000, paidCents: 15000, overdue: false },
        { id: "i2", dueDate: "2026-11-01", amountCents: 15000, paidCents: 0, overdue: true },
        { id: "i3", dueDate: "2027-01-01", amountCents: 15000, paidCents: 5000, overdue: false },
        { id: "i4", dueDate: "2027-02-01", amountCents: 35000, paidCents: 0, overdue: false },
      ] },
      { id: "p8", memberId: "m8", cadence: "Biweekly", installments: [
        { id: "j1", dueDate: "2026-12-01", amountCents: 30000, paidCents: 0, overdue: true },
        { id: "j2", dueDate: "2026-12-29", amountCents: 60000, paidCents: 0, overdue: false },
      ] },
    ],
    socialClearance: members.map((member) => ({ memberId: member.id, cleared: member.overdueCents === 0 })),
    chairBudgets: [
      { id: "b1", name: "Social", capCents: 550000, spentCents: 396000 },
      { id: "b2", name: "Brotherhood and community events", capCents: 80000, spentCents: 91500 },
    ],
  };
}

export function desktop(base) {
  const syncId = randomUUID();
  const syncSecret = randomBytes(32).toString("base64url");
  const call = (method, path, body, secret = syncSecret) =>
    fetch(`${base}/api/sync/${path}`, {
      method,
      headers: { Authorization: `Bearer ${secret}`, "X-DuesDesk-Sync-Id": syncId, ...(body === undefined ? {} : { "Content-Type": "application/json" }) },
      ...(body === undefined ? {} : { body: typeof body === "string" ? body : JSON.stringify(body) }),
    });
  return { syncId, syncSecret, secretHash: createHash("sha256").update(syncSecret).digest("hex"), call };
}

export const code = async (laptop) => (await (await laptop.call("POST", "pair/start")).json()).code;
