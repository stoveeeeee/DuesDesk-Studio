import type { Installment, Member, MobileAction, PaymentPlan, Snapshot } from "./types";

export interface View {
  readonly snapshot: Snapshot;
  /** Members and installments with a change the laptop has not saved yet. */
  readonly pendingMembers: ReadonlySet<string>;
  readonly pendingInstallments: ReadonlySet<string>;
  /** Marked paid on a phone. Cash on hand and the IHQ bill include it only once the laptop has recorded it. */
  readonly pendingPaidCents: number;
}

export function remainingCents(installment: Installment): number {
  return Math.max(0, installment.amountCents - installment.paidCents);
}

/**
 * The laptop's last snapshot with the phone's waiting changes on top. A payment follows the desktop's rule: it comes off
 * the balance, and off what is overdue first. An action the snapshot already includes changes nothing, so the moment
 * between the laptop's save and its acknowledgement never counts a payment twice.
 */
export function applyActions(snapshot: Snapshot, actions: readonly MobileAction[]): View {
  const members = new Map<string, Member>(snapshot.members.map((member) => [member.id, member]));
  const plans = new Map<string, PaymentPlan>(snapshot.paymentPlans.map((plan) => [plan.id, plan]));
  const pendingMembers = new Set<string>();
  const pendingInstallments = new Set<string>();
  let overdueCents = snapshot.summary.overdueCents;
  let pendingPaidCents = 0;

  for (const action of actions) {
    const member = members.get(action.payload.memberId);
    if (!member) continue;
    if (action.type === "UPDATE_MEMBER_STATUS") {
      members.set(member.id, { ...member, status: action.payload.status });
    } else if (action.type === "MARK_PAYMENT_PAID") {
      const { installmentId } = action.payload;
      const plan = [...plans.values()].find(
        (item) => item.memberId === member.id && item.installments.some((row) => row.id === installmentId),
      );
      const installment = plan?.installments.find((row) => row.id === installmentId);
      if (!plan || !installment) continue;
      const paid = remainingCents(installment);
      const late = Math.min(member.overdueCents, paid);
      plans.set(plan.id, {
        ...plan,
        installments: plan.installments.map((row) =>
          row.id === installmentId ? { ...row, paidCents: Math.max(row.paidCents, row.amountCents), overdue: false } : row,
        ),
      });
      members.set(member.id, {
        ...member,
        balanceCents: Math.max(0, member.balanceCents - paid),
        overdueCents: member.overdueCents - late,
      });
      overdueCents = Math.max(0, overdueCents - late);
      pendingPaidCents += paid;
      pendingInstallments.add(installmentId);
    }
    pendingMembers.add(member.id);
  }

  return {
    snapshot: {
      ...snapshot,
      summary: { ...snapshot.summary, overdueCents },
      members: snapshot.members.map((member) => members.get(member.id) ?? member),
      paymentPlans: snapshot.paymentPlans.map((plan) => plans.get(plan.id) ?? plan),
    },
    pendingMembers,
    pendingInstallments,
    pendingPaidCents,
  };
}
