"use client";

import { useState } from "react";
import { syncedAt } from "@/lib/mobile/format";
import { useSync } from "@/lib/mobile/use-sync";
import { Door } from "./Door";
import { Icon } from "./Icon";
import { Members } from "./Members";
import css from "./mobile.module.css";
import { Overview } from "./Overview";
import { PairScreen } from "./PairScreen";
import { Toast } from "./Toast";

const TABS = [
  { id: "overview", label: "Overview", icon: "overview" },
  { id: "members", label: "Members", icon: "members" },
  { id: "door", label: "Clearance", icon: "door" },
] as const;
type Tab = (typeof TABS)[number]["id"];

const OLD_AFTER_MS = 24 * 60 * 60 * 1000;

export function MobileApp({ linked, code }: { readonly linked: boolean; readonly code: string | null }) {
  const sync = useSync(linked, code);
  const [tab, setTab] = useState<Tab>("overview");
  const { view } = sync;

  if (sync.link === "unlinked" || (sync.link === "checking" && !linked)) {
    return (
      <div className={css.app}>
        <PairScreen busy={sync.link === "checking"} problem={sync.problem} onClaim={sync.claim} />
      </div>
    );
  }

  const old = view !== null && Date.now() - Date.parse(view.snapshot.updatedAt) > OLD_AFTER_MS;
  return (
    <div className={`${css.app} ${css.shell}`}>
      <header className={css.header}>
        <h1 className={css.chapter}>{view?.snapshot.summary.chapterName || "DuesDesk"}</h1>
        <span className={`${css.pill} ${old ? css.warn : ""}`}>{view ? `Last synced ${syncedAt(view.snapshot.updatedAt)}` : "Not synced yet"}</span>
        <button type="button" className={css.iconButton} aria-label="Refresh" disabled={sync.refreshing} onClick={() => void sync.refresh()}>
          <span className={sync.refreshing ? css.spin : css.still}>
            <Icon name="refresh" />
          </span>
        </button>
      </header>
      <main key={tab} className={css.main}>
        {sync.problem && (
          <p className={css.notice} role="alert">
            {sync.problem}
          </p>
        )}
        {view === null ? (
          <p className={css.empty}>
            {sync.loaded ? "This phone is linked. Your chapter shows up here after DuesDesk on your laptop syncs." : sync.problem ? "" : "Loading…"}
          </p>
        ) : tab === "overview" ? (
          <Overview view={view} />
        ) : tab === "members" ? (
          <Members view={view} message={sync.message} onSend={sync.send} />
        ) : (
          <Door view={view} />
        )}
      </main>
      <nav className={css.tabs} aria-label="Sections">
        {TABS.map((item) => (
          <button key={item.id} type="button" aria-current={tab === item.id ? "page" : undefined} onClick={() => setTab(item.id)}>
            <Icon name={item.icon} size={22} />
            {item.label}
          </button>
        ))}
      </nav>
      <Toast message={sync.message} />
    </div>
  );
}
