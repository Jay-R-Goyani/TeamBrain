import { useId, useRef, useState, type KeyboardEvent } from "react";
import { useAgentsStatus, useAudit, type AuditEntry } from "@/api/workspace";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { relativeTime } from "@/lib/dates";
import { cn } from "@/lib/utils";
import { PageTitle } from "./AdminLayout";

const CATEGORIES = [
  { key: "all", label: "Everything" },
  { key: "agent", label: "Agent runs" },
  { key: "action", label: "Actions" },
  { key: "security", label: "Security" },
  // one entry per document the sensitive-data worker reads: kept out of "Everything"
  { key: "scanner", label: "Scanner" },
];

// what each audit action means, for someone reading the trail
const LABELS: Record<string, string> = {
  "agent.task_created": "Agent run started",
  "agent.tool_executed": "Tool used",
  "agent.tool_failed": "Tool failed",
  "agent.task_completed": "Agent run completed",
  "agent.task_failed": "Agent run failed",
  "agent.task_cancelled": "Agent run stopped",
  "action.proposed": "Action proposed",
  "action.payload_edited": "Action edited",
  "action.approved": "Action approved",
  "action.rejected": "Action rejected",
  "action.cancelled": "Action withdrawn",
  "action.executed": "Action executed",
  "action.failed": "Action failed",
  "action.expired": "Actions expired",
  "identity.linked": "Account linked",
  "identity.unlinked": "Account unlinked",
  "user.status_changed": "User status changed",
  "membership.changed": "Group membership changed",
  "tenant.status_changed": "Workspace status changed",
  "sensitive.text_read": "Document read by the sensitive-data scanner",
};

/** The workspace's audit trail: who ran the agent, which tools ran, what was proposed, approved and executed. */
export function ActivityPage() {
  const [category, setCategory] = useState("all");
  const audit = useAudit(category);
  const agents = useAgentsStatus();
  const a = agents.data;
  const ids = useId();
  const tabs = useRef<(HTMLButtonElement | null)[]>([]);
  const tabId = (key: string) => `${ids}-tab-${key}`;
  const panelId = `${ids}-panel`;

  // arrow keys move between categories (and select them), as in any tab strip
  const onTabKey = (e: KeyboardEvent<HTMLButtonElement>, index: number) => {
    const last = CATEGORIES.length - 1;
    const next =
      e.key === "ArrowRight" ? (index === last ? 0 : index + 1)
      : e.key === "ArrowLeft" ? (index === 0 ? last : index - 1)
      : e.key === "Home" ? 0
      : e.key === "End" ? last
      : -1;
    if (next < 0) return;
    e.preventDefault();
    setCategory(CATEGORIES[next].key);
    tabs.current[next]?.focus();
  };

  return (
    <>
      <PageTitle title="Activity" description="Agent runs, proposed actions and their approvals, and security events in this workspace." />

      <section className="mb-8 grid gap-4 sm:grid-cols-3" aria-label="Agents">
        {agents.error ? (
          <div className="sm:col-span-3">
            <ErrorState error={agents.error} onRetry={() => agents.refetch()} />
          </div>
        ) : !a ? (
          [0, 1, 2].map((i) => <Skeleton key={i} className="h-24 rounded-2xl" />)
        ) : (
          <>
            <Stat label="Agent runs, last 24 h" value={Object.values(a.tasksLast24h).reduce((x, y) => x + y, 0)} note={summary(a.tasksLast24h, { completed: "completed", failed: "failed", cancelled: "stopped" }) || "None yet"} />
            <Stat label="Awaiting approval" value={a.actions.awaiting_approval ?? 0} note={summary(a.actions, { completed: "executed", rejected: "rejected", expired: "expired" }) || "No decisions yet"} />
            <Stat label="Limits" text={`${a.limits.maxToolCalls} tools / run`} note={`${Math.round(a.limits.toolTimeoutMs / 1000)} s per tool · ${Math.round(a.limits.taskTimeoutMs / 1000)} s per run · actions ${a.limits.actionMode}`} />
          </>
        )}
      </section>

      <div className="mb-3 flex flex-wrap items-center gap-1.5" role="tablist" aria-label="Category">
        {CATEGORIES.map((c, i) => (
          <button
            key={c.key}
            ref={(el) => {
              tabs.current[i] = el;
            }}
            id={tabId(c.key)}
            role="tab"
            aria-selected={category === c.key}
            aria-controls={panelId}
            tabIndex={category === c.key ? 0 : -1}
            onClick={() => setCategory(c.key)}
            onKeyDown={(e) => onTabKey(e, i)}
            className={cn("rounded-full border px-3 py-1 text-sm", category === c.key ? "border-ink bg-ink text-ink-contrast" : "border-border text-muted hover:bg-surface-2")}
          >
            {c.label}
          </button>
        ))}
      </div>

      <div role="tabpanel" id={panelId} aria-labelledby={tabId(category)}>
      {audit.isPending && <Skeleton className="h-64 rounded-2xl" />}
      {audit.error && <ErrorState error={audit.error} onRetry={() => audit.refetch()} />}
      {audit.data && audit.data.length === 0 && (
        <div className="rounded-2xl border border-dashed border-border px-6 py-10 text-center text-sm text-muted">Nothing recorded yet.</div>
      )}
      {audit.data && audit.data.length > 0 && (
        <div className="overflow-x-auto rounded-2xl border border-border">
          <table className="w-full text-sm">
            <thead className="bg-surface-2 text-left text-xs text-muted">
              <tr>
                <th className="px-4 py-2 font-medium">When</th>
                <th className="px-4 py-2 font-medium">Event</th>
                <th className="px-4 py-2 font-medium">Who</th>
                <th className="px-4 py-2 font-medium">Details</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {audit.data.map((e) => (
                <Row key={e.id} entry={e} />
              ))}
            </tbody>
          </table>
        </div>
      )}
      </div>
      <p className="mt-3 text-xs text-muted">The trail records ids, statuses and counts, never document or ticket text.</p>
    </>
  );
}

function Row({ entry: e }: { entry: AuditEntry }) {
  const failed = /failed|rejected|expired/.test(e.action);
  return (
    <tr>
      <td className="whitespace-nowrap px-4 py-2 text-muted" title={e.occurredAt}>
        {relativeTime(e.occurredAt)}
      </td>
      <td className={cn("px-4 py-2 font-medium", failed && "text-warn")}>{LABELS[e.action] ?? e.action}</td>
      <td className="px-4 py-2">{e.actorName ?? e.actor}</td>
      <td className="max-w-md truncate px-4 py-2 text-muted" title={details(e)}>
        {details(e)}
      </td>
    </tr>
  );
}

function details(e: AuditEntry) {
  return Object.entries(e.details)
    .filter(([k]) => k !== "payloadHash" && k !== "message")
    .map(([k, v]) => `${k}: ${typeof v === "object" ? JSON.stringify(v) : String(v)}`)
    .join(" · ");
}

function summary(counts: Record<string, number>, labels: Record<string, string>) {
  return Object.entries(labels)
    .filter(([k]) => counts[k])
    .map(([k, label]) => `${counts[k]} ${label}`)
    .join(" · ");
}

function Stat({ label, value, text, note }: { label: string; value?: number; text?: string; note: string }) {
  return (
    <div className="rounded-2xl border border-border p-5">
      <p className="text-sm text-muted">{label}</p>
      <p className="mt-2 text-2xl font-semibold tracking-tight">{text ?? value?.toLocaleString()}</p>
      <p className="mt-1 text-sm text-muted">{note}</p>
    </div>
  );
}
