"use client";

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { applyActions, type View } from "@/lib/sync/apply";
import type { MobileAction, SyncState } from "@/lib/sync/types";

type Link = "checking" | "linked" | "unlinked";

/** A change made here. `acceptedAt` is set once the server has it. */
interface LocalChange {
  readonly action: MobileAction;
  readonly acceptedAt: number | null;
}

export type NewAction = MobileAction extends infer Action
  ? Action extends MobileAction
    ? Pick<Action, "type" | "payload">
    : never
  : never;

export interface Sync {
  readonly link: Link;
  readonly loaded: boolean;
  readonly view: View | null;
  readonly refreshing: boolean;
  readonly problem: string | null;
  readonly message: string | null;
  readonly claim: (code: string) => Promise<void>;
  readonly refresh: () => Promise<void>;
  readonly send: (change: NewAction, done: string) => Promise<void>;
}

const OFFLINE = "Can't reach DuesDesk. Check your connection.";

async function errorText(response: Response): Promise<string> {
  const body = (await response.json().catch(() => null)) as { error?: unknown } | null;
  return typeof body?.error === "string" ? body.error : "Something went wrong. Try again.";
}

function post(path: string, body: unknown): Promise<Response> {
  return fetch(path, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
}

export function useSync(startsLinked: boolean, startCode: string | null): Sync {
  const [link, setLink] = useState<Link>(startsLinked || startCode ? "checking" : "unlinked");
  const [state, setState] = useState<SyncState | null>(null);
  const [changes, setChanges] = useState<readonly LocalChange[]>([]);
  const [refreshing, setRefreshing] = useState(false);
  const [problem, setProblem] = useState<string | null>(null);
  const [message, setMessage] = useState<string | null>(null);
  const started = useRef(false);
  const newest = useRef(0);

  const unlink = useCallback((reason: string | null) => {
    setState(null);
    setChanges([]);
    setProblem(reason);
    setLink("unlinked");
  }, []);

  const refresh = useCallback(async () => {
    const startedAt = performance.now();
    newest.current = startedAt;
    setRefreshing(true);
    try {
      const response = await fetch("/api/sync/snapshot", { cache: "no-store" });
      if (newest.current !== startedAt) return; // A later refresh has the newer answer.
      if (response.status === 401) return unlink("This phone isn't linked any more. Get a new code from DuesDesk on your laptop.");
      if (!response.ok) return setProblem(await errorText(response));
      setState((await response.json()) as SyncState);
      // The answer already covers what the server had accepted before it was asked.
      setChanges((current) => current.filter((change) => change.acceptedAt === null || change.acceptedAt > startedAt));
      setProblem(null);
      setLink("linked");
    } catch {
      if (newest.current === startedAt) setProblem(OFFLINE);
    } finally {
      if (newest.current === startedAt) setRefreshing(false);
    }
  }, [unlink]);

  const claim = useCallback(
    async (code: string) => {
      setProblem(null);
      setLink("checking");
      try {
        const response = await post("/api/sync/pair/claim", { code });
        const refused = response.ok ? null : await errorText(response);
        // Opening a used link again must not lock out a phone that is already linked.
        if (refused !== null && !startsLinked) return unlink(refused);
        await refresh();
        if (refused !== null) setMessage(refused);
      } catch {
        unlink(OFFLINE);
      }
    },
    [refresh, startsLinked, unlink],
  );

  useEffect(() => {
    if (started.current) return; // A code works once, and React runs effects twice in development.
    started.current = true;
    if (startCode) {
      window.history.replaceState(null, "", "/mobile");
      void claim(startCode);
    } else if (startsLinked) {
      void refresh();
    }
  }, [claim, refresh, startCode, startsLinked]);

  const linked = link === "linked";
  const waiting = changes.length > 0 || (state?.actions.length ?? 0) > 0;
  useEffect(() => {
    if (!linked) return;
    const whenVisible = (): void => {
      if (document.visibilityState === "visible") void refresh();
    };
    document.addEventListener("visibilitychange", whenVisible);
    window.addEventListener("online", whenVisible);
    // Only while something waits for the laptop, so its pill goes away by itself.
    const timer = waiting ? window.setInterval(whenVisible, 30_000) : undefined;
    return () => {
      document.removeEventListener("visibilitychange", whenVisible);
      window.removeEventListener("online", whenVisible);
      window.clearInterval(timer);
    };
  }, [linked, refresh, waiting]);

  useEffect(() => {
    if (!message) return;
    const timer = window.setTimeout(() => setMessage(null), 4000);
    return () => window.clearTimeout(timer);
  }, [message]);

  const send = useCallback(
    async (change: NewAction, done: string) => {
      const action = { ...change, id: crypto.randomUUID(), createdAt: new Date().toISOString() } as MobileAction;
      setChanges((current) => [...current, { action, acceptedAt: null }]);
      setMessage(done);
      const undo = (reason: string): void => {
        setChanges((current) => current.filter((item) => item.action.id !== action.id));
        setMessage(`Not saved. ${reason}`);
      };
      try {
        // The same id is safe to send again, so one dropped connection doesn't lose the change.
        const response = await post("/api/sync/actions", action).catch(() => post("/api/sync/actions", action));
        if (response.status === 401) return unlink("This phone isn't linked any more. Your last change was not saved.");
        if (!response.ok) return undo(await errorText(response));
        const acceptedAt = performance.now();
        setChanges((current) => current.map((item) => (item.action.id === action.id ? { action, acceptedAt } : item)));
      } catch {
        undo("Check your connection and try again.");
      }
    },
    [unlink],
  );

  const view = useMemo(() => {
    if (!state?.snapshot) return null;
    const known = new Set(state.actions.map((action) => action.id));
    return applyActions(state.snapshot, [...state.actions, ...changes.map((item) => item.action).filter((action) => !known.has(action.id))]);
  }, [changes, state]);

  return { link, loaded: state !== null, view, refreshing, problem, message, claim, refresh, send };
}
