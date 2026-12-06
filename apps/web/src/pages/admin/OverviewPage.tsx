import { ArrowRight } from "lucide-react";
import { Link } from "react-router";
import { useConnectors, useGraphStatus, useOverview, useReprocessGraph, useUsage } from "@/api/workspace";
import { Button } from "@/components/ui/button";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { relativeTime } from "@/lib/dates";
import { PageTitle } from "./AdminLayout";
import { ConnectorStatusBadge, IntegrationIcon } from "./parts";
import { SensitiveDataSection } from "./SensitiveDataSection";

export function OverviewPage() {
  const overview = useOverview();
  const connectors = useConnectors();
  const o = overview.data;

  if (overview.error) return <ErrorState error={overview.error} onRetry={() => overview.refetch()} />;

  return (
    <>
      <PageTitle title="Overview" description="How TeamBrain is set up for your company right now." />
      {!o ? (
        <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
          {[0, 1, 2, 3].map((i) => (
            <Skeleton key={i} className="h-28 rounded-2xl" />
          ))}
        </div>
      ) : (
        <>
          {o.workspace.demo && (
            <p className="mb-6 rounded-2xl border border-warn/30 bg-warn-soft px-5 py-4 text-sm text-warn">
              <strong className="font-semibold">Demo workspace.</strong> {o.workspace.name} is a generated sample company. Its users,
              documents and conversations are made up for trying TeamBrain; none of it is a real company's data.
            </p>
          )}
          <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
            <Stat label="Connected sources" value={o.sources.total} note={sourceNote(o)} tone={o.sources.failing + o.sources.needsAttention > 0 ? "warn" : "ok"} />
            <Stat
              label="Searchable documents"
              value={o.documents.indexed}
              note={o.documents.pending > 0 ? `${o.documents.pending.toLocaleString()} still indexing` : "All indexed"}
              tone={o.documents.failed > 0 ? "warn" : "ok"}
            />
            <Stat label="People" value={o.users.active} note={`${o.groups} groups${o.users.disabled ? ` · ${o.users.disabled} disabled` : ""}`} />
            <Stat
              label="Last successful sync"
              text={relativeTime(o.lastSuccessfulSyncAt)}
              note={o.failedSyncsLast24h ? `${o.failedSyncsLast24h} failed syncs in 24 h` : "No failed syncs in 24 h"}
              tone={o.failedSyncsLast24h ? "warn" : "ok"}
            />
          </div>

          <section className="mt-10">
            <div className="mb-3 flex items-center justify-between">
              <h2 className="text-lg font-semibold">Sources</h2>
              <Link to="/admin/connections" className="inline-flex items-center gap-1 text-sm text-accent hover:underline">
                Manage connections <ArrowRight className="size-4" />
              </Link>
            </div>
            {connectors.isPending && <Skeleton className="h-24 rounded-2xl" />}
            {connectors.error && <ErrorState error={connectors.error} onRetry={() => connectors.refetch()} />}
            {connectors.data?.length === 0 && (
              <div className="rounded-2xl border border-dashed border-border px-6 py-10 text-center">
                <p className="font-medium">No sources connected yet</p>
                <p className="mt-1 text-sm text-muted">Connect your company's tools so employees can ask questions about them.</p>
                <Link to="/admin/connections" className="mt-4 inline-block rounded-full bg-ink px-5 py-2 text-sm font-medium text-ink-contrast">
                  Connect a source
                </Link>
              </div>
            )}
            {!!connectors.data?.length && (
            <ul className="divide-y divide-border rounded-2xl border border-border">
              {connectors.data.map((c) => (
                <li key={c.id} className="flex items-center gap-4 px-5 py-4">
                  <IntegrationIcon type={c.type} />
                  <div className="min-w-0 flex-1">
                    <p className="truncate font-medium">{c.name}</p>
                    <p className="truncate text-sm text-muted">
                      {c.documents.indexed.toLocaleString()} searchable · synced {relativeTime(c.lastSuccessAt)}
                    </p>
                  </div>
                  <ConnectorStatusBadge status={c.status} />
                </li>
              ))}
            </ul>
            )}
          </section>

          <GraphSection />

          <SensitiveDataSection />

          <UsageSection />

          <section className="mt-10">
            <h2 className="mb-3 text-lg font-semibold">System</h2>
            <dl className="grid gap-x-8 gap-y-3 rounded-2xl border border-border px-5 py-4 text-sm sm:grid-cols-2">
              <Row label="Search index" value={`${o.chunks.toLocaleString()} passages`} />
              <Row
                label="Semantic search"
                value={o.models.embeddings ? `${percent(o.embeddedChunks, o.chunks)} of passages (${o.models.embeddings})` : "Off: keyword search only"}
              />
              <Row label="Answer model" value={o.models.answers ?? "Not configured"} />
              <Row label="Indexing failures" value={o.documents.failed ? `${o.documents.failed} documents` : "None"} />
            </dl>
          </section>
        </>
      )}
    </>
  );
}

function sourceNote(o: { sources: { healthy: number; failing: number; needsAttention: number } }) {
  const issues = o.sources.failing + o.sources.needsAttention;
  return issues ? `${issues} need${issues === 1 ? "s" : ""} attention` : o.sources.healthy ? "All healthy" : "None yet";
}

function percent(part: number, whole: number) {
  return whole ? `${Math.floor((part / whole) * 100)}%` : "0%";
}

function Stat({ label, value, text, note, tone }: { label: string; value?: number; text?: string; note: string; tone?: "ok" | "warn" }) {
  return (
    <div className="rounded-2xl border border-border p-5">
      <p className="text-sm text-muted">{label}</p>
      <p className="mt-2 text-3xl font-semibold tracking-tight">{text ?? value?.toLocaleString()}</p>
      <p className={tone === "warn" ? "mt-1 text-sm text-warn" : tone === "ok" ? "mt-1 text-sm text-ok" : "mt-1 text-sm text-muted"}>{note}</p>
    </div>
  );
}

function Row({ label, value }: { label: string; value: string }) {
  return (
    <div className="flex justify-between gap-4 sm:block">
      <dt className="text-muted">{label}</dt>
      <dd className="font-medium sm:mt-0.5">{value}</dd>
    </div>
  );
}

const ENTITY_LABELS: Record<string, string> = {
  PERSON: "people",
  TEAM: "teams",
  PROJECT: "projects",
  SERVICE: "services",
  TECHNOLOGY: "technologies",
  TOPIC: "topics",
  DECISION: "decisions",
  INCIDENT: "incidents",
};

// what answering costs: model calls and tokens in the last 30 days
function UsageSection() {
  const usage = useUsage(30);
  const u = usage.data;
  return (
    <section className="mt-10">
      <h2 className="mb-3 text-lg font-semibold">AI usage, last 30 days</h2>
      {usage.error ? (
        <ErrorState error={usage.error} onRetry={() => usage.refetch()} />
      ) : !u ? (
        <Skeleton className="h-24 rounded-2xl" />
      ) : u.calls === 0 ? (
        <p className="rounded-2xl border border-border px-5 py-4 text-sm text-muted">No questions answered yet.</p>
      ) : (
        <div className="rounded-2xl border border-border px-5 py-4 text-sm">
          <p>
            {u.calls.toLocaleString()} answers for {u.activeUsers.toLocaleString()} {u.activeUsers === 1 ? "person" : "people"} ·{" "}
            {(u.promptTokens + u.completionTokens).toLocaleString()} tokens ({u.promptTokens.toLocaleString()} in,{" "}
            {u.completionTokens.toLocaleString()} out)
          </p>
          <ul className="mt-2 space-y-0.5 text-muted">
            {u.byModel.map((m) => (
              <li key={m.model}>
                {m.model}: {m.calls.toLocaleString()} calls, about {Math.round(m.averageLatencyMs / 100) / 10} s each
                {m.estimatedCalls > 0 && ` (${m.estimatedCalls === m.calls ? "all" : m.estimatedCalls} estimated: the model doesn't report tokens)`}
              </li>
            ))}
          </ul>
        </div>
      )}
    </section>
  );
}

// what TeamBrain has learned about who works on what, and whether processing is keeping up
function GraphSection() {
  const graph = useGraphStatus();
  const reprocess = useReprocessGraph();
  const g = graph.data;
  return (
    <section className="mt-10">
      <div className="mb-3 flex items-center justify-between gap-4">
        <h2 className="text-lg font-semibold">Knowledge graph</h2>
        <Button size="sm" onClick={() => reprocess.mutate(undefined)} disabled={reprocess.isPending || !g}>
          {reprocess.isPending ? "Starting…" : "Reprocess"}
        </Button>
      </div>
      {graph.error ? (
        <ErrorState error={graph.error} onRetry={() => graph.refetch()} />
      ) : !g ? (
        <Skeleton className="h-28 rounded-2xl" />
      ) : (
        <div className="rounded-2xl border border-border px-5 py-4 text-sm">
          <p>
            {Object.entries(g.entities)
              .filter(([, n]) => n > 0)
              .map(([type, n]) => `${n.toLocaleString()} ${ENTITY_LABELS[type] ?? type.toLowerCase()}`)
              .join(" · ") || "Nothing extracted yet"}
          </p>
          <p className="mt-1 text-muted">
            {g.relationships.toLocaleString()} relationships backed by {g.evidence.toLocaleString()} pieces of evidence ·{" "}
            {g.documents.pending > 0
              ? `${g.documents.pending.toLocaleString()} documents still to process`
              : `all ${g.documents.processed.toLocaleString()} documents processed ${relativeTime(g.lastProcessedAt)}`}
            {g.extractorVersion && ` · extractor ${g.extractorVersion}`}
          </p>
          {g.unresolvedMentions > 0 && (
            <p className="mt-1 text-muted">
              {g.unresolvedMentions.toLocaleString()} name mentions couldn't be matched to one person and were left out (for
              example, a first name shared by two people).
            </p>
          )}
          {g.documents.failed > 0 && (
            <div className="mt-3 rounded-xl bg-danger-soft px-4 py-3 text-danger">
              <p className="font-medium">{g.documents.failed} documents couldn't be processed</p>
              <ul className="mt-1 space-y-0.5">
                {g.recentFailures.slice(0, 5).map((f) => (
                  <li key={f.documentId} className="truncate">
                    {f.title ?? f.documentId}: {f.error}
                  </li>
                ))}
              </ul>
            </div>
          )}
          {reprocess.isError && (
            <p role="alert" className="mt-2 text-danger">
              Reprocessing couldn't start: {reprocess.error.message}
            </p>
          )}
        </div>
      )}
    </section>
  );
}
