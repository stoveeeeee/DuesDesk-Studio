"use client";

import { useMemo, useState } from "react";
import type { View } from "@/lib/sync/apply";
import { matches } from "@/lib/mobile/format";
import { Icon } from "./Icon";
import css from "./mobile.module.css";
import { SearchBar } from "./SearchBar";

/**
 * Made to be shown at a door: names and a yes or no, never an amount. Clearance is the desktop's decision, so a payment
 * marked on the phone shows as pending and does not turn the answer green by itself.
 */
export function Door({ view }: { readonly view: View }) {
  const [query, setQuery] = useState("");
  const { members, socialClearance } = view.snapshot;
  const people = useMemo(() => {
    const names = new Map(members.map((member) => [member.id, member.name]));
    return socialClearance
      .flatMap(({ memberId, cleared }) => {
        const name = names.get(memberId);
        return name === undefined ? [] : [{ memberId, name, cleared }];
      })
      .sort((a, b) => a.name.localeCompare(b.name));
  }, [members, socialClearance]);
  const shown = people.filter((person) => matches(person.name, query));
  const cleared = people.filter((person) => person.cleared).length;

  return (
    <>
      <div className={css.sticky}>
        <SearchBar value={query} onChange={setQuery} label="Search names" />
        <p className={css.tally}>
          {cleared} cleared · {people.length - cleared} not cleared
        </p>
      </div>
      {shown.length === 0 ? (
        <p className={css.empty}>{people.length === 0 ? "No one is on the list yet." : "Not on the list."}</p>
      ) : (
        <ul className={css.list}>
          {shown.map((person) => (
            <li key={person.memberId} className={`${css.item} ${css.doorRow}`}>
              <span className={css.doorName}>
                {person.name}
                {view.pendingMembers.has(person.memberId) && <span className={`${css.pill} ${css.info}`}>Pending desktop sync</span>}
              </span>
              <span className={`${css.doorPill} ${person.cleared ? css.yes : css.no}`}>
                <Icon name={person.cleared ? "check" : "cross"} size={16} />
                {person.cleared ? "Cleared" : "Not cleared"}
              </span>
            </li>
          ))}
        </ul>
      )}
    </>
  );
}
