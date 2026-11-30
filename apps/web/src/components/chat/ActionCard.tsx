import { useQueryClient } from "@tanstack/react-query";
import { Check, CheckCircle2, CircleAlert, Clock, Pencil, RotateCcw, ShieldAlert, Undo2, X } from "lucide-react";
import { useId, useState } from "react";
import { type Action, useApprove, useCancelAction, useEditPayload, useReject } from "@/api/agent";
import { ApiError } from "@/api/client";
import { useAuth } from "@/auth/context";
import type { SourceRef } from "@/components/people/ExpertCard";
import { Button } from "@/components/ui/button";
import { cn, formatDate } from "@/lib/utils";
import { freshest, latest } from "./actionState";

const STATUS: Record<Action["status"], { label: string; className: string }> = {
  awaiting_approval: { label: "Awaiting your approval", className: "bg-warn-soft text-warn" },
  approved: { label: "Approved", className: "bg-accent-soft text-accent" },
  executing: { label: "Executing…", className: "bg-accent-soft text-accent" },
  completed: { label: "Completed", className: "bg-ok-soft text-ok" },
  rejected: { label: "Rejected", className: "bg-surface-2 text-muted" },
  cancelled: { label: "Cancelled", className: "bg-surface-2 text-muted" },
  failed: { label: "Failed", className: "bg-danger-soft text-danger" },
  expired: { label: "Expired", className: "bg-surface-2 text-muted" },
};

const SYSTEM: Record<string, string> = { jira: "Jira", slack: "Slack" };

type Field = { key: string; label: string; long?: boolean };

// what each payload field means to the person approving it; long ones get a textarea
const FIELDS: Record<string, Field[]> = {
  create_jira_issue: [
    { key: "projectKey", label: "Project key" },
    { key: "issueType", label: "Issue type" },
    { key: "priority", label: "Priority" },
    { key: "summary", label: "Summary" },
    { key: "description", label: "Description", long: true },
  ],
  draft_slack_message: [
    { key: "channel", label: "Channel" },
    { key: "text", label: "Message", long: true },
  ],
};

/**
 * One action the agent proposed. Everything it would do is on the card (system, every payload
 * field, why, impact, evidence), and approving sends the hash of exactly this payload: an edit
 * makes a new proposal that needs its own approval. Nothing happens without the click.
 */
export function ActionCard({ action, onOpenSource }: { action: Action; onOpenSource?: (s: SourceRef) => void }) {
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const qc = useQueryClient();
  const approve = useApprove(sub);
  const reject = useReject(sub);
  const cancel = useCancelAction(sub);
  const edit = useEditPayload(sub);
  const [editing, setEditing] = useState(false);
  const [draft, setDraft] = useState<Record<string, unknown>>(action.payload);
  const mutations = [approve, reject, cancel, edit];
  // deciding updates the card in place; a newer copy from the server takes over again
  const current = freshest(action, mutations);
  const status = STATUS[current.status];
  const fields: Field[] = FIELDS[current.type] ?? Object.keys(current.payload).map((key) => ({ key, label: key }));
  const busy = mutations.some((m) => m.isPending);
  // only the last attempt's error: a later success clears an earlier failure
  const error = latest(mutations)?.error ?? undefined;
  const stale = error instanceof ApiError && error.status === 409;

  const reload = async () => {
    mutations.forEach((m) => m.reset());
    setEditing(false);
    await Promise.all([
      qc.invalidateQueries({ queryKey: [sub, "actions"] }),
      qc.invalidateQueries({ queryKey: [sub, "conversation"] }),
    ]);
  };
  const simulated = current.executionMode === "simulated" || /simulated/i.test(current.impact ?? "");

  return (
    <article aria-label={`Proposed action: ${current.title}`} className="rounded-2xl border border-border">
      <header className="flex flex-wrap items-start gap-3 border-b border-border px-5 py-4">
        <span aria-hidden className="mt-0.5 flex size-9 shrink-0 items-center justify-center rounded-xl bg-accent-soft text-accent">
          <ShieldAlert className="size-5" />
        </span>
        <div className="min-w-0 flex-1">
          <p className="text-xs font-medium uppercase tracking-wide text-muted">
            Proposed action · {SYSTEM[current.targetSystem] ?? current.targetSystem}
          </p>
          <h3 className="font-semibold leading-snug">{current.title}</h3>
          <p className="mt-1 text-sm text-muted">{current.reason}</p>
        </div>
        <span className={cn("inline-flex shrink-0 items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium", status.className)}>
          {current.status === "awaiting_approval" && <Clock className="size-3" aria-hidden />}
          {current.status === "completed" && <CheckCircle2 className="size-3" aria-hidden />}
          {current.status === "failed" && <CircleAlert className="size-3" aria-hidden />}
          {status.label}
        </span>
      </header>

      <div className="space-y-4 px-5 py-4 text-sm">
        <dl className="grid gap-x-6 gap-y-3 sm:grid-cols-[minmax(0,8rem)_1fr]">
          {fields.map((f) => (
            <FieldRow
              key={f.key}
              label={f.label}
              long={f.long}
              editing={editing}
              value={(editing ? draft : current.payload)[f.key]}
              onChange={(v) => setDraft({ ...draft, [f.key]: v })}
            />
          ))}
        </dl>

        <div className="flex flex-wrap gap-x-6 gap-y-2 text-muted">
          <p>
            <span className="font-medium text-content">Impact:</span> {current.impact ?? "Not stated"}
          </p>
          <p>
            <span className="font-medium text-content">Risk:</span> {current.risk}
          </p>
          {current.status === "awaiting_approval" && <p>Expires {formatDate(current.expiresAt)}</p>}
        </div>

        {current.evidence.length > 0 && (
          <div>
            <p className="font-medium">Based on</p>
            <ul className="mt-1 flex flex-wrap gap-2">
              {current.evidence.map((e) => (
                <li key={e.documentId}>
                  <button
                    onClick={() => onOpenSource?.({ documentId: e.documentId, title: e.title ?? "Source" })}
                    className="rounded-full border border-border px-3 py-1 text-xs hover:bg-surface-2"
                  >
                    {e.title ?? "Source"}
                  </button>
                </li>
              ))}
            </ul>
          </div>
        )}
        {current.evidence.length === 0 && current.status === "awaiting_approval" && (
          <p className="rounded-xl bg-warn-soft px-3 py-2 text-warn">
            TeamBrain found no supporting documents for this; the draft only restates your request.
          </p>
        )}

        {current.status === "completed" && current.result && (
          <div className="rounded-xl bg-ok-soft px-4 py-3 text-ok" role="status">
            <p className="font-medium">
              {simulated ? `Simulated: nothing was sent to ${SYSTEM[current.targetSystem] ?? current.targetSystem}.` : "Done."}
            </p>
            <ul className="mt-1 space-y-0.5 text-xs">
              {Object.entries(current.result)
                .filter(([k]) => k !== "note" && k !== "mode")
                .map(([k, v]) => (
                  <li key={k}>
                    <span className="font-medium">{k}:</span> {String(v)}
                  </li>
                ))}
            </ul>
            {current.approvedBy && (
              <p className="mt-1 text-xs">
                Approved by {current.approvedBy}
                {current.approvedAt && ` on ${formatDate(current.approvedAt)}`}
              </p>
            )}
          </div>
        )}
        {current.status === "failed" && (
          <p role="alert" className="rounded-xl bg-danger-soft px-4 py-3 text-danger">
            Execution failed: {current.error ?? "unknown error"}
          </p>
        )}
        {error !== undefined && error !== null && (
          <div role="alert" className="flex flex-wrap items-center gap-2 text-danger">
            <p>{stale ? "This proposal changed or was already decided. Reload to see its current state." : "That didn't work. Try again."}</p>
            {stale && (
              <Button size="sm" variant="secondary" onClick={reload}>
                <RotateCcw /> Reload
              </Button>
            )}
          </div>
        )}

        {current.canDecide && current.status === "awaiting_approval" && (
          <div className="flex flex-wrap items-center gap-2 pt-1">
            {editing ? (
              <>
                <Button
                  variant="ink"
                  size="sm"
                  disabled={busy}
                  onClick={() => edit.mutate({ id: current.id, payload: draft }, { onSuccess: () => setEditing(false) })}
                >
                  <Check /> Save changes
                </Button>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={busy}
                  onClick={() => {
                    setDraft(current.payload);
                    setEditing(false);
                  }}
                >
                  Discard
                </Button>
                <span className="text-xs text-muted">Saving puts the proposal back for a fresh approval.</span>
              </>
            ) : (
              <>
                <Button variant="ink" size="sm" disabled={busy} onClick={() => approve.mutate({ id: current.id, payloadHash: current.payloadHash })}>
                  <Check /> Approve{simulated ? " (simulated)" : ""}
                </Button>
                <Button
                  variant="secondary"
                  size="sm"
                  disabled={busy}
                  onClick={() => {
                    setDraft(current.payload);
                    setEditing(true);
                  }}
                >
                  <Pencil /> Edit
                </Button>
                <Button variant="secondary" size="sm" disabled={busy} onClick={() => reject.mutate({ id: current.id })}>
                  <X /> Reject
                </Button>
                <Button variant="ghost" size="sm" disabled={busy} onClick={() => cancel.mutate(current.id)}>
                  <Undo2 /> Withdraw
                </Button>
                <span className="ml-auto text-xs text-muted">Approving runs exactly what is shown above.</span>
              </>
            )}
          </div>
        )}
      </div>
    </article>
  );
}

function FieldRow({ label, value, long, editing, onChange }: {
  label: string;
  value: unknown;
  long?: boolean;
  editing: boolean;
  onChange: (v: string) => void;
}) {
  const text = value === null || value === undefined ? "" : String(value);
  // several cards can be open at once, each with a "Summary"
  const id = useId();
  return (
    <>
      <dt className="text-muted">
        <label htmlFor={editing ? id : undefined}>{label}</label>
      </dt>
      <dd className="min-w-0">
        {editing ? (
          long ? (
            <textarea
              id={id}
              value={text}
              onChange={(e) => onChange(e.target.value)}
              rows={6}
              className="w-full rounded-lg border border-border bg-surface px-3 py-2 font-mono text-[13px] leading-relaxed"
            />
          ) : (
            <input id={id} value={text} onChange={(e) => onChange(e.target.value)} className="h-9 w-full rounded-lg border border-border bg-surface px-3" />
          )
        ) : text ? (
          <span className={cn(long && "block whitespace-pre-wrap rounded-lg bg-surface-2 px-3 py-2 leading-relaxed")}>{text}</span>
        ) : (
          <span className="italic text-muted">not set (edit before approving)</span>
        )}
      </dd>
    </>
  );
}
