/** What the desktop app sends and the phone shows. Every amount is a whole number of cents. */

export const MEMBER_STATUSES = ["Member", "Inactive", "Alumni"] as const;
export type MemberStatus = (typeof MEMBER_STATUSES)[number];

export interface IhqBill {
  readonly totalCents: number;
  /** Dues collected toward the bill, as the desktop's IHQ card shows it. */
  readonly collectedCents: number;
  readonly dueDate: string | null;
}

export interface Summary {
  readonly chapterName: string;
  readonly cashOnHandCents: number;
  readonly overdueCents: number;
  readonly ihq: IhqBill | null;
}

export interface Member {
  readonly id: string;
  readonly name: string;
  readonly status: MemberStatus;
  readonly balanceCents: number;
  readonly overdueCents: number;
}

export interface Installment {
  readonly id: string;
  readonly dueDate: string;
  readonly amountCents: number;
  readonly paidCents: number;
  /** Decided by the desktop, which knows about paused plans. */
  readonly overdue: boolean;
}

export interface PaymentPlan {
  readonly id: string;
  readonly memberId: string;
  readonly cadence: string;
  readonly installments: readonly Installment[];
}

export interface Clearance {
  readonly memberId: string;
  readonly cleared: boolean;
}

export interface ChairBudget {
  readonly id: string;
  readonly name: string;
  readonly capCents: number;
  readonly spentCents: number;
}

export interface Snapshot {
  readonly updatedAt: string;
  readonly summary: Summary;
  readonly members: readonly Member[];
  readonly paymentPlans: readonly PaymentPlan[];
  readonly socialClearance: readonly Clearance[];
  readonly chairBudgets: readonly ChairBudget[];
}

interface ActionBase {
  readonly id: string;
  readonly createdAt: string;
}

export type MobileAction =
  | (ActionBase & {
      readonly type: "MARK_PAYMENT_PAID";
      /** paidOn is the day on the phone when it was tapped, so a late sync still records the right day. */
      readonly payload: { readonly memberId: string; readonly installmentId: string; readonly paidOn: string };
    })
  | (ActionBase & {
      readonly type: "UPDATE_MEMBER_STATUS";
      readonly payload: { readonly memberId: string; readonly status: MemberStatus };
    })
  | (ActionBase & {
      readonly type: "ADD_MEMBER_NOTE";
      readonly payload: { readonly memberId: string; readonly note: string };
    });

/** GET /api/sync/snapshot */
export interface SyncState {
  readonly snapshot: Snapshot | null;
  readonly actions: readonly MobileAction[];
}
