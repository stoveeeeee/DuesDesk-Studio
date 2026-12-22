"use client";

import { useMemo, useState } from "react";
import type { View } from "@/lib/sync/apply";
import type { Member } from "@/lib/sync/types";
import { matches, money } from "@/lib/mobile/format";
import type { Sync } from "@/lib/mobile/use-sync";
import { Icon } from "./Icon";
import { MemberSheet } from "./MemberSheet";
import css from "./mobile.module.css";
import { SearchBar } from "./SearchBar";

const FILTERS = ["All", "Overdue", "Payment Plan", "Cleared"] as const;
type Filter = (typeof FILTERS)[number];

export function Members({ view, message, onSend }: { readonly view: View; readonly message: string | null; readonly onSend: Sync["send"] }) {
  const [query, setQuery] = useState("");
  const [filter, setFilter] = useState<Filter>("All");
  const [openId, setOpenId] = useState<string | null>(null);
  const { members, paymentPlans, socialClearance } = view.snapshot;

  const planned = useMemo(() => new Set(paymentPlans.map((plan) => plan.memberId)), [paymentPlans]);
  const cleared = useMemo(() => new Set(socialClearance.filter((item) => item.cleared).map((item) => item.memberId)), [socialClearance]);
  const sorted = useMemo(() => [...members].sort((a, b) => a.name.localeCompare(b.name)), [members]);
  const found = sorted.filter((member) => matches(member.name, query));
  const inFilter = (member: Member, name: Filter): boolean =>
    name === "All" || (name === "Overdue" ? member.overdueCents > 0 : name === "Payment Plan" ? planned.has(member.id) : cleared.has(member.id));
  const shown = found.filter((member) => inFilter(member, filter));
  const open = openId === null ? undefined : members.find((member) => member.id === openId);

  return (
    <>
      <div className={css.sticky}>
        <SearchBar value={query} onChange={setQuery} label="Search members" />
        <div className={css.filters} role="group" aria-label="Filter members">
          {FILTERS.map((name) => (
            <button key={name} type="button" className={css.filter} aria-pressed={filter === name} onClick={() => setFilter(name)}>
              {name} <span className={css.count}>{found.filter((member) => inFilter(member, name)).length}</span>
            </button>
          ))}
        </div>
      </div>
      {shown.length === 0 ? (
        <p className={css.empty}>{members.length === 0 ? "No members yet." : "No members match."}</p>
      ) : (
        <ul className={css.list}>
          {shown.map((member) => (
            <li key={member.id} className={css.item}>
              <button type="button" className={css.row} onClick={() => setOpenId(member.id)} aria-haspopup="dialog">
                <span className={css.rowMain}>
                  <span className={css.rowName}>{member.name}</span>
                  <span className={css.pills}>
                    {view.pendingMembers.has(member.id) && <span className={`${css.pill} ${css.info}`}>Pending desktop sync</span>}
                    {member.overdueCents > 0 && <span className={`${css.pill} ${css.bad}`}>Overdue</span>}
                    {planned.has(member.id) && <span className={css.pill}>Payment plan</span>}
                    {member.status !== "Member" && <span className={css.pill}>{member.status}</span>}
                  </span>
                </span>
                <span className={css.rowAmount}>{money(member.balanceCents)}</span>
                <span className={css.chevron}>
                  <Icon name="chevron" size={16} />
                </span>
              </button>
            </li>
          ))}
        </ul>
      )}
      {open && <MemberSheet key={open.id} member={open} view={view} cleared={cleared.has(open.id)} message={message} onSend={onSend} onClose={() => setOpenId(null)} />}
    </>
  );
}
