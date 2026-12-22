import type { View } from "@/lib/sync/apply";
import { money, shortDay } from "@/lib/mobile/format";
import css from "./mobile.module.css";

function Bar({ part, whole, label, over = false }: { readonly part: number; readonly whole: number; readonly label: string; readonly over?: boolean }) {
  const percent = whole > 0 ? Math.min(100, Math.floor((part / whole) * 100)) : 0;
  return (
    <div className={css.bar} role="progressbar" aria-label={label} aria-valuemin={0} aria-valuemax={100} aria-valuenow={percent}>
      <span className={over ? css.barOver : css.barFill} style={{ width: `${percent}%` }} />
    </div>
  );
}

export function Overview({ view }: { readonly view: View }) {
  const { summary, members, chairBudgets } = view.snapshot;
  const overdueMembers = members.filter((member) => member.overdueCents > 0).length;
  const { ihq } = summary;
  return (
    <div className={css.stack}>
      <section className={css.card}>
        <h2 className={css.cardLabel}>Cash on hand</h2>
        <p className={css.hero}>{money(summary.cashOnHandCents)}</p>
        {view.pendingPaidCents > 0 && (
          <p className={css.muted}>
            {money(view.pendingPaidCents)} marked paid on a phone is added here{ihq ? " and to the IHQ bill" : ""} after your laptop syncs.
          </p>
        )}
      </section>
      <section className={css.card}>
        <h2 className={css.cardLabel}>Overdue</h2>
        <p className={`${css.figure} ${summary.overdueCents > 0 ? css.danger : ""}`}>{money(summary.overdueCents)}</p>
        <p className={css.muted}>{overdueMembers === 0 ? "No members are overdue." : `${overdueMembers} ${overdueMembers === 1 ? "member" : "members"} overdue`}</p>
      </section>
      <section className={css.card}>
        <h2 className={css.cardLabel}>IHQ bill</h2>
        {ihq && ihq.totalCents > 0 ? (
          <>
            <p className={css.figure}>
              {money(ihq.collectedCents)} <span className={css.of}>of {money(ihq.totalCents)}</span>
            </p>
            <Bar part={ihq.collectedCents} whole={ihq.totalCents} label="IHQ bill collected" />
            <p className={css.muted}>
              {ihq.collectedCents >= ihq.totalCents ? "Fully covered" : `${money(ihq.totalCents - ihq.collectedCents)} to go`}
              {ihq.dueDate ? ` · due ${shortDay(ihq.dueDate)}` : ""}
            </p>
          </>
        ) : (
          <p className={css.muted}>No IHQ bill is set in DuesDesk.</p>
        )}
      </section>
      {chairBudgets.length > 0 && (
        <section className={css.card}>
          <h2 className={css.cardLabel}>Chair budgets</h2>
          <ul className={css.budgets}>
            {chairBudgets.map((budget) => {
              const left = budget.capCents - budget.spentCents;
              return (
                <li key={budget.id}>
                  <div className={css.budgetRow}>
                    <span className={css.clip}>{budget.name}</span>
                    <span className={left < 0 ? css.danger : ""}>{left < 0 ? `${money(-left)} over` : `${money(left)} left`}</span>
                  </div>
                  <Bar part={budget.spentCents} whole={budget.capCents} label={`${budget.name} budget spent`} over={left < 0} />
                </li>
              );
            })}
          </ul>
        </section>
      )}
    </div>
  );
}
