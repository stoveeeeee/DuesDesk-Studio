"use client";

import { useEffect, useRef, useState, type FormEvent } from "react";
import { remainingCents, type View } from "@/lib/sync/apply";
import { MEMBER_STATUSES, type Installment, type Member, type MemberStatus } from "@/lib/sync/types";
import { money, shortDay, today } from "@/lib/mobile/format";
import type { Sync } from "@/lib/mobile/use-sync";
import { Icon } from "./Icon";
import css from "./mobile.module.css";
import { Toast } from "./Toast";

interface Props {
  readonly member: Member;
  readonly view: View;
  readonly cleared: boolean;
  /** Shown here too: an open sheet covers the rest of the page. */
  readonly message: string | null;
  readonly onSend: Sync["send"];
  readonly onClose: () => void;
}

export function MemberSheet({ member, view, cleared, message, onSend, onClose }: Props) {
  const dialog = useRef<HTMLDialogElement>(null);
  /** The installment whose button was tapped once. Money moves on the second tap. */
  const [confirming, setConfirming] = useState<string | null>(null);
  const [note, setNote] = useState("");
  const plans = view.snapshot.paymentPlans.filter((plan) => plan.memberId === member.id);

  useEffect(() => dialog.current?.showModal(), []);

  const markPaid = (installment: Installment): void => {
    if (confirming !== installment.id) return setConfirming(installment.id);
    setConfirming(null);
    void onSend(
      { type: "MARK_PAYMENT_PAID", payload: { memberId: member.id, installmentId: installment.id, paidOn: today() } },
      `${money(remainingCents(installment))} from ${member.name} is marked paid.`,
    );
  };
  const changeStatus = (status: MemberStatus): void => {
    if (status === member.status) return;
    void onSend({ type: "UPDATE_MEMBER_STATUS", payload: { memberId: member.id, status } }, `${member.name} is now ${status}.`);
  };
  const addNote = (event: FormEvent): void => {
    event.preventDefault();
    if (!note.trim()) return;
    setNote("");
    void onSend({ type: "ADD_MEMBER_NOTE", payload: { memberId: member.id, note: note.trim() } }, `Note about ${member.name} saved.`);
  };

  return (
    <dialog ref={dialog} className={css.sheet} aria-labelledby="sheet-name" onClose={onClose} onClick={(event) => event.target === event.currentTarget && dialog.current?.close()}>
      <div className={css.sheetBody}>
        <header className={css.sheetHead}>
          <div>
            <h2 id="sheet-name" className={css.sheetName}>
              {member.name}
            </h2>
            <div className={css.pills}>
              <span className={`${css.pill} ${cleared ? css.good : css.bad}`}>{cleared ? "Cleared" : "Not cleared"}</span>
              {view.pendingMembers.has(member.id) && <span className={`${css.pill} ${css.info}`}>Pending desktop sync</span>}
            </div>
          </div>
          <button type="button" className={css.iconButton} aria-label="Close" onClick={() => dialog.current?.close()}>
            <Icon name="close" />
          </button>
        </header>

        <dl className={css.totals}>
          <div>
            <dt>Balance</dt>
            <dd>{money(member.balanceCents)}</dd>
          </div>
          <div>
            <dt>Overdue</dt>
            <dd className={member.overdueCents > 0 ? css.danger : ""}>{money(member.overdueCents)}</dd>
          </div>
        </dl>

        <h3 className={css.cardLabel}>Change status</h3>
        <div className={css.segments} role="group" aria-label="Change status">
          {MEMBER_STATUSES.map((status) => (
            <button key={status} type="button" aria-pressed={member.status === status} onClick={() => changeStatus(status)}>
              {status}
            </button>
          ))}
        </div>

        {plans.length === 0 && <p className={css.muted}>No payment plan.</p>}
        {plans.map((plan) => {
          const paid = plan.installments.filter((row) => remainingCents(row) === 0).length;
          return (
            <section key={plan.id}>
              <h3 className={css.cardLabel}>
                {plan.cadence ? `${plan.cadence} payment plan` : "Payment plan"} · {paid} of {plan.installments.length} paid
              </h3>
              <ul className={css.installments}>
                {plan.installments.map((row) => {
                  const left = remainingCents(row);
                  const pending = view.pendingInstallments.has(row.id);
                  return (
                    <li key={row.id}>
                      <span className={css.rowMain}>
                        <span className={css.installmentAmount}>{money(row.amountCents)}</span>
                        <span className={css.muted}>
                          Due {shortDay(row.dueDate)}
                          {left > 0 && row.paidCents > 0 ? ` · ${money(left)} left` : ""}
                        </span>
                      </span>
                      {left === 0 ? (
                        <span className={`${css.pill} ${pending ? css.info : css.good}`}>{pending ? "Paid · pending sync" : "Paid"}</span>
                      ) : (
                        <>
                          {row.overdue && confirming !== row.id && <span className={`${css.pill} ${css.bad}`}>Overdue</span>}
                          <button type="button" className={confirming === row.id ? css.primary : css.secondary} onClick={() => markPaid(row)} onBlur={() => setConfirming(null)}>
                            {confirming === row.id ? `Confirm ${money(left)}` : "Mark paid"}
                          </button>
                        </>
                      )}
                    </li>
                  );
                })}
              </ul>
            </section>
          );
        })}

        <form className={css.note} onSubmit={addNote}>
          <label className={css.cardLabel} htmlFor="note">
            Add a note
          </label>
          <textarea id="note" rows={2} maxLength={1000} value={note} placeholder="Goes in DuesDesk's change history" onChange={(event) => setNote(event.target.value)} />
          <button type="submit" className={css.secondary} disabled={!note.trim()}>
            Save note
          </button>
        </form>
      </div>
      <Toast message={message} />
    </dialog>
  );
}
