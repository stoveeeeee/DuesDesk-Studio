"use client";

import { useState, type FormEvent } from "react";
import css from "./mobile.module.css";

interface Props {
  readonly busy: boolean;
  readonly problem: string | null;
  readonly onClaim: (code: string) => Promise<void>;
}

export function PairScreen({ busy, problem, onClaim }: Props) {
  const [code, setCode] = useState("");

  const claim = (value: string): void => {
    void onClaim(value).then(() => setCode(""));
  };
  const change = (value: string): void => {
    const digits = value.replace(/\D/g, "").slice(0, 6);
    setCode(digits);
    if (digits.length === 6 && !busy) claim(digits);
  };
  const submit = (event: FormEvent): void => {
    event.preventDefault();
    if (code.length === 6 && !busy) claim(code);
  };

  return (
    <main className={css.pair}>
      <form className={css.pairForm} onSubmit={submit}>
        {/* eslint-disable-next-line @next/next/no-img-element */}
        <img src="/mobile/icon-192.png" width={56} height={56} alt="" />
        <h1 className={css.pairTitle}>Link this phone</h1>
        <p className={css.muted}>Open DuesDesk on your laptop, get a phone code, and enter its 6 digits here. No account needed.</p>
        <label className={css.label} htmlFor="pair-code">
          6-digit code
        </label>
        <input
          id="pair-code"
          className={css.codeInput}
          value={code}
          onChange={(event) => change(event.target.value)}
          inputMode="numeric"
          autoComplete="one-time-code"
          enterKeyHint="go"
          placeholder="000000"
          readOnly={busy}
          aria-invalid={problem !== null}
          aria-describedby="pair-problem"
        />
        <p id="pair-problem" className={css.problem} role="alert">
          {problem}
        </p>
        <button className={css.primary} type="submit" disabled={busy || code.length < 6}>
          {busy ? "Linking…" : "Link this phone"}
        </button>
        <p className={css.fine}>A code works once and expires after 10 minutes.</p>
      </form>
    </main>
  );
}
