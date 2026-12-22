const dollars = new Intl.NumberFormat("en-US", { style: "currency", currency: "USD" });

export function money(cents: number): string {
  return dollars.format(cents / 100);
}

/** "2026-12-31" as "Dec 31", with the year when it isn't this one. */
export function shortDay(day: string): string {
  const [year = 0, month = 1, date = 1] = day.split("-").map(Number);
  return new Date(year, month - 1, date).toLocaleDateString("en-US", {
    month: "short",
    day: "numeric",
    ...(year === new Date().getFullYear() ? {} : { year: "numeric" }),
  });
}

export function syncedAt(instant: string): string {
  const then = new Date(instant);
  const time = then.toLocaleTimeString("en-US", { hour: "numeric", minute: "2-digit" });
  return then.toDateString() === new Date().toDateString() ? time : `${then.toLocaleDateString("en-US", { month: "short", day: "numeric" })}, ${time}`;
}

/** The phone's own calendar day, not the UTC one. */
export function today(): string {
  const now = new Date();
  return [now.getFullYear(), String(now.getMonth() + 1).padStart(2, "0"), String(now.getDate()).padStart(2, "0")].join("-");
}

export function searchable(text: string): string {
  return text.normalize("NFD").replace(/\p{M}/gu, "").toLowerCase();
}

export function matches(name: string, query: string): boolean {
  const target = searchable(name);
  return searchable(query).split(/\s+/).every((word) => target.includes(word));
}
