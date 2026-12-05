import { AlertTriangle, Sparkles } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router";
import { useRequests, useRequestStats, type RequestFilter, type RequestRow, type RequestStats } from "@/api/workspace";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { relativeTime } from "@/lib/dates";
import { ms, requestLabel, tokens } from "@/lib/traces";
import { cn } from "@/lib/utils";
import { PageTitle } from "./AdminLayout";

const TOGGLES: { key: keyof Omit<RequestFilter, "id">; label: string }[] = [
  { key: "llm", label: "With model calls" },
  { key: "errors", label: "Failed" },
  { key: "slow", label: "Slower than 5 s" },
];

/** Every request of the workspace, newest first, with what its model calls took and cost. */
export function RequestsPage() {
  const [filter, setFilter] = useState<RequestFilter>({ llm: true, errors: false, slow: false, id: "" });
  const [live, setLive] = useState(true);
  const requests = useRequests(filter, live);
  const stats = useRequestStats(24, live);

  return (
    <>
      <PageTitle
        title="Requests"
        description="Each request in this workspace, step by step: search, permission checks and every model call, with timings and tokens."
      >
        <label className="flex items-center gap-2 text-sm text-muted">
          <input type="checkbox" checked={live} onChange={(e) => setLive(e.target.checked)} className="size-4 accent-[var(--accent)]" />
          Live
        </label>
      </PageTitle>

      <Stats stats={stats.data} error={stats.error} onRetry={() => stats.refetch()} />

      <div className="mb-3 flex flex-wrap items-center gap-1.5">
        {TOGGLES.map((t) => (
          <button
            key={t.key}
            aria-pressed={filter[t.key]}
            onClick={() => setFilter((f) => ({ ...f, [t.key]: !f[t.key] }))}
            className={cn(
              "rounded-full border px-3 py-1 text-sm",
              filter[t.key] ? "border-ink bg-ink text-ink-contrast" : "border-border text-muted hover:bg-surface-2",
            )}
          >
            {t.label}
          </button>
        ))}
        <input
          type="search"
          value={filter.id}
          onChange={(e) => setFilter((f) => ({ ...f, id: e.target.value }))}
          placeholder="Request or trace id"
          aria-label="Find a request by its request id or trace id"
          className="ml-auto w-full rounded-lg border border-border bg-surface px-3 py-1.5 text-sm sm:w-72"
        />
      </div>

      {requests.isPending && <Skeleton className="h-64 rounded-2xl" />}
      {requests.error && <ErrorState error={requests.error} onRetry={() => requests.refetch()} />}
      {requests.data && requests.data.length === 0 && (
        <div className="rounded-2xl border border-dashed border-border px-6 py-10 text-center text-sm text-muted">
          No requests match. Ask something in TeamBrain and it shows up here within a few seconds.
        </div>
      )}
      {requests.data && requests.data.length > 0 && (
        <div className="overflow-x-auto rounded-2xl border border-border">
          <table className="w-full text-sm" aria-label="Requests">
            <thead className="bg-surface-2 text-left text-xs text-muted">
              <tr>
                <th className="px-4 py-2 font-medium">When</th>
                <th className="px-4 py-2 font-medium">Request</th>
                <th className="px-4 py-2 font-medium">User</th>
                <th className="px-4 py-2 text-right font-medium">Duration</th>
                <th className="px-4 py-2 font-medium">Model calls</th>
                <th className="whitespace-nowrap px-4 py-2 text-right font-medium">Tokens in / out</th>
                <th className="whitespace-nowrap px-4 py-2 text-right font-medium">First token</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {requests.data.map((r) => (
                <Row key={r.request.traceId} row={r} />
              ))}
            </tbody>
          </table>
        </div>
      )}
      <p className="mt-3 text-xs text-muted">
        Traces keep ids, timings, sizes, token counts and outcomes, never questions, prompts, answers or document text. They are kept for 7 days.
      </p>
    </>
  );
}

function Row({ row: { request: r, userName } }: { row: RequestRow }) {
  const failed = r.error || (r.status ?? 0) >= 500;
  return (
    <tr className="hover:bg-surface-2">
      <td className="whitespace-nowrap px-4 py-2 text-muted" title={r.startedAt}>
        {relativeTime(r.startedAt)}
      </td>
      <td className="px-4 py-2">
        <Link to={`/admin/requests/${r.traceId}`} className="font-medium hover:underline">
          {failed && <AlertTriangle className="mr-1 inline size-3.5 text-danger" aria-label="failed" />}
          {requestLabel(r.route, r.name)}
        </Link>
        <span className="ml-2 text-xs text-muted">
          {r.method} {r.status ?? ""}
        </span>
      </td>
      <td className="whitespace-nowrap px-4 py-2">{userName ?? "–"}</td>
      <td className="whitespace-nowrap px-4 py-2 text-right tabular-nums">{ms(r.durationMs)}</td>
      <td className="px-4 py-2">
        {r.llmCalls > 0 ? (
          <span className="inline-flex items-center gap-1.5">
            <Sparkles className="size-3.5 text-accent" aria-hidden />
            <span className="whitespace-nowrap tabular-nums">
              {r.llmCalls} · {ms(r.llmMs)}
            </span>
            <span className="max-w-[12rem] truncate text-xs text-muted" title={r.models.join(", ")}>
              {r.models.join(", ")}
            </span>
          </span>
        ) : (
          <span className="text-muted">{r.models.length ? r.models.join(", ") : "–"}</span>
        )}
      </td>
      <td className="whitespace-nowrap px-4 py-2 text-right tabular-nums">
        {r.llmCalls > 0 ? `${tokens(r.promptTokens)} / ${tokens(r.completionTokens)}` : "–"}
      </td>
      <td className="whitespace-nowrap px-4 py-2 text-right tabular-nums">{ms(r.firstTokenMs)}</td>
    </tr>
  );
}

function Stats({ stats, error, onRetry }: { stats?: RequestStats; error: unknown; onRetry: () => void }) {
  if (error) {
    return (
      <div className="mb-8">
        <ErrorState error={error} onRetry={onRetry} />
      </div>
    );
  }
  if (!stats) {
    return (
      <section className="mb-8 grid gap-4 sm:grid-cols-4" aria-label="Last 24 hours">
        {[0, 1, 2, 3].map((i) => (
          <Skeleton key={i} className="h-24 rounded-2xl" />
        ))}
      </section>
    );
  }
  return (
    <section className="mb-8" aria-label="Last 24 hours">
      <div className="grid gap-4 sm:grid-cols-4">
        <Stat label="Requests, last 24 h" value={stats.requests.toLocaleString()} />
        <Stat label="Failed" value={stats.failedRequests.toLocaleString()} warn={stats.failedRequests > 0} />
        <Stat label="Slowest 5%" value={`≥ ${ms(stats.p95Ms)}`} />
        <Stat label="Model calls" value={stats.llmCalls.toLocaleString()} />
      </div>
      {stats.models.length > 0 && (
        <div className="mt-4 overflow-x-auto rounded-2xl border border-border">
          <table className="w-full text-sm">
            <caption className="sr-only">Model calls by model, last 24 hours</caption>
            <thead className="bg-surface-2 text-left text-xs text-muted">
              <tr>
                <th className="px-4 py-2 font-medium">Model</th>
                <th className="px-4 py-2 text-right font-medium">Calls</th>
                <th className="px-4 py-2 text-right font-medium">Failed</th>
                <th className="px-4 py-2 text-right font-medium">Median</th>
                <th className="px-4 py-2 text-right font-medium">p95</th>
                <th className="px-4 py-2 text-right font-medium">First token p95</th>
                <th className="px-4 py-2 text-right font-medium">Tokens in / out</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border tabular-nums">
              {stats.models.map((m) => (
                <tr key={m.model}>
                  <td className="px-4 py-2 font-medium">{m.model}</td>
                  <td className="px-4 py-2 text-right">{m.calls.toLocaleString()}</td>
                  <td className={cn("px-4 py-2 text-right", m.failed > 0 && "text-danger")}>{m.failed}</td>
                  <td className="px-4 py-2 text-right">{ms(m.p50Ms)}</td>
                  <td className="px-4 py-2 text-right">{ms(m.p95Ms)}</td>
                  <td className="px-4 py-2 text-right">{ms(m.firstTokenP95Ms)}</td>
                  <td className="px-4 py-2 text-right">
                    {tokens(m.promptTokens)} / {tokens(m.completionTokens)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

function Stat({ label, value, warn }: { label: string; value: string; warn?: boolean }) {
  return (
    <div className="rounded-2xl border border-border p-5">
      <p className="text-sm text-muted">{label}</p>
      <p className={cn("mt-2 text-2xl font-semibold tracking-tight tabular-nums", warn && "text-danger")}>{value}</p>
    </div>
  );
}
