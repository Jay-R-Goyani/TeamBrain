import type { Action } from "@/api/agent";

export type Outcome = { data?: Action; error: unknown; submittedAt: number; isPending: boolean; reset: () => void };

/**
 * The state to show: the newest of the card's prop (refetched from the server) and what the last
 * decision returned. A prop that's strictly newer wins, so an approval made elsewhere isn't hidden
 * by an older answer to this card's own request.
 */
export function freshest(prop: Action, outcomes: Outcome[]): Action {
  const last = latest(outcomes.filter((o) => o.data))?.data;
  if (!last || last.id !== prop.id) return prop;
  return Date.parse(prop.updatedAt) > Date.parse(last.updatedAt) ? prop : last;
}

/** The most recently sent decision (approve, reject, withdraw or edit), if any. */
export function latest(outcomes: Outcome[]): Outcome | undefined {
  return outcomes.filter((o) => o.submittedAt > 0).sort((a, b) => b.submittedAt - a.submittedAt)[0];
}
