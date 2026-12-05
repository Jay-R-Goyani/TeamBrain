import { AlertTriangle, ArrowLeft, ChevronDown, ChevronRight, Sparkles } from "lucide-react";
import { useMemo, useState } from "react";
import { Link, useParams } from "react-router";
import { useRequestTrace, type TraceSpan } from "@/api/workspace";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { ms, requestLabel, spanTree, stepLabel, tokens, tokensPerSecond, type SpanRow } from "@/lib/traces";
import { cn } from "@/lib/utils";
import { PageTitle } from "./AdminLayout";

const LLM = "llm call";

/** One request, step by step: a waterfall of its spans, with every model call called out. */
export function RequestTracePage() {
  const { traceId = "" } = useParams();
  const trace = useRequestTrace(traceId);
  const rows = useMemo(() => spanTree(trace.data?.spans ?? []), [trace.data]);
  const total = Math.max(1, ...rows.map((r) => r.startMs + r.durationMs));
  const calls = rows.filter((r) => r.name === LLM);

  const back = (
    <Link to="/admin/requests" className="inline-flex items-center gap-1.5 text-sm text-muted hover:text-ink">
      <ArrowLeft className="size-4" /> All requests
    </Link>
  );

  if (trace.isPending) {
    return (
      <>
        {back}
        <Skeleton className="mt-4 h-96 rounded-2xl" />
      </>
    );
  }
  if (trace.error || !trace.data) {
    return (
      <>
        {back}
        <div className="mt-4">
          <ErrorState error={trace.error ?? new Error("Not found")} onRetry={() => trace.refetch()} />
        </div>
      </>
    );
  }
  const r = trace.data.request;

  return (
    <>
      {back}
      <div className="mt-3">
        <PageTitle
          title={requestLabel(r.route, r.name)}
          description={`${r.method ?? ""} ${r.route ?? ""} · ${r.status ?? "–"} · ${trace.data.userName ?? "unknown user"} · ${new Date(r.startedAt).toLocaleString()}`}
        />
      </div>

      <dl className="mb-6 grid gap-4 sm:grid-cols-4">
        <Fact label="Total" value={ms(r.durationMs)} />
        <Fact label="In model calls" value={`${ms(r.llmMs)} (${r.durationMs ? Math.round((100 * r.llmMs) / r.durationMs) : 0}%)`} />
        <Fact label="Tokens in / out" value={`${tokens(r.promptTokens)} / ${tokens(r.completionTokens)}`} />
        <Fact label="Steps" value={`${r.spans}${r.error ? " · failed" : ""}`} warn={r.error} />
      </dl>
      <p className="-mt-3 mb-6 text-xs text-muted">
        Trace <code className="font-mono">{r.traceId}</code>
        {r.requestId && (
          <>
            {" "}
            · request id <code className="font-mono">{r.requestId}</code>
          </>
        )}
      </p>

      {calls.length > 0 && (
        <section className="mb-8" aria-label="Model calls">
          <h2 className="mb-3 text-lg font-semibold">Model calls</h2>
          <div className="grid gap-4 lg:grid-cols-2">
            {calls.map((c, i) => (
              <ModelCall key={c.spanId} span={c} n={i + 1} />
            ))}
          </div>
        </section>
      )}

      <section aria-label="Steps">
        <h2 className="mb-3 text-lg font-semibold">Steps</h2>
        <div className="overflow-x-auto rounded-2xl border border-border">
          <div className="min-w-[44rem]" role="list">
            <div className="flex border-b border-border bg-surface-2 px-4 py-2 text-xs text-muted">
              <span className="w-72 shrink-0">Step</span>
              <span className="flex-1">Timeline (0 – {ms(total)})</span>
              <span className="w-20 shrink-0 text-right">Duration</span>
            </div>
            {rows.map((row) => (
              <Step key={row.spanId} row={row} total={total} />
            ))}
          </div>
        </div>
        <p className="mt-3 text-xs text-muted">Select a step to see what it recorded. Steps hold ids, counts, sizes and outcomes only.</p>
      </section>
    </>
  );
}

function Step({ row, total }: { row: SpanRow; total: number }) {
  const [open, setOpen] = useState(false);
  const llm = row.name === LLM;
  const left = (100 * row.startMs) / total;
  const width = Math.max(0.4, (100 * row.durationMs) / total);
  const attrs = Object.entries(row.attributes);
  return (
    <div role="listitem" className={cn("border-b border-border last:border-b-0", llm && "bg-accent-soft/40")}>
      <button
        onClick={() => setOpen((o) => !o)}
        aria-expanded={open}
        className="flex w-full items-center px-4 py-1.5 text-left text-sm hover:bg-surface-2"
      >
        <span className="flex w-72 shrink-0 items-center gap-1 truncate" style={{ paddingLeft: `${row.depth * 14}px` }}>
          {attrs.length > 0 ? (
            open ? <ChevronDown className="size-3.5 shrink-0 text-muted" /> : <ChevronRight className="size-3.5 shrink-0 text-muted" />
          ) : (
            <span className="w-3.5 shrink-0" />
          )}
          {row.error && <AlertTriangle className="size-3.5 shrink-0 text-danger" aria-label="failed" />}
          {llm && <Sparkles className="size-3.5 shrink-0 text-accent" aria-hidden />}
          <span className={cn("truncate", llm && "font-medium")}>{stepLabel(row.name)}</span>
          {llm && <span className="truncate text-xs text-muted">{String(row.attributes["llm.purpose"] ?? "")}</span>}
        </span>
        <span className="relative h-4 flex-1" aria-hidden>
          <span
            className={cn("absolute top-0.5 h-3 rounded-sm", row.error ? "bg-danger" : llm ? "bg-accent" : "bg-muted/50")}
            style={{ left: `${left}%`, width: `${width}%` }}
          />
          {llm && row.attributes["llm.first_token_ms"] != null && (
            <span
              className="absolute top-0 h-4 w-px bg-ink"
              title="first token"
              style={{ left: `${left + (100 * Number(row.attributes["llm.first_token_ms"])) / total}%` }}
            />
          )}
        </span>
        <span className="w-20 shrink-0 text-right tabular-nums">{ms(row.durationMs)}</span>
      </button>
      {open && attrs.length > 0 && (
        <dl className="grid grid-cols-[minmax(10rem,auto)_1fr] gap-x-4 gap-y-0.5 bg-surface-2 px-4 py-2 text-xs" style={{ paddingLeft: `${row.depth * 14 + 34}px` }}>
          <dt className="text-muted">starts at</dt>
          <dd className="tabular-nums">{ms(row.startMs)}</dd>
          {attrs.map(([k, v]) => (
            <Attr key={k} name={k} value={v} />
          ))}
        </dl>
      )}
    </div>
  );
}

function Attr({ name, value }: { name: string; value: unknown }) {
  return (
    <>
      <dt className="text-muted">{name}</dt>
      <dd className="break-all font-mono">{typeof value === "object" ? JSON.stringify(value) : String(value)}</dd>
    </>
  );
}

function ModelCall({ span: s, n }: { span: TraceSpan; n: number }) {
  const a = s.attributes;
  const speed = tokensPerSecond(s);
  const outcome = String(a["llm.outcome"] ?? (s.error ? "failed" : "ok"));
  return (
    <div className={cn("rounded-2xl border p-5", s.error ? "border-danger" : "border-border")}>
      <div className="flex items-start justify-between gap-3">
        <div>
          <p className="text-xs text-muted">
            Call {n} · {String(a["llm.purpose"] ?? "")}
          </p>
          <p className="mt-0.5 font-semibold">{String(a["llm.model"] ?? "model")}</p>
        </div>
        <span className={cn("rounded-full px-2 py-0.5 text-xs", outcome === "ok" ? "bg-ok-soft text-ok" : "bg-danger-soft text-danger")}>{outcome}</span>
      </div>
      <dl className="mt-4 grid grid-cols-2 gap-x-4 gap-y-2 text-sm sm:grid-cols-3">
        <Metric label="Duration" value={ms(s.durationMs)} />
        <Metric label="First token" value={ms(a["llm.first_token_ms"] as number | undefined)} />
        <Metric label="Speed" value={speed ? `${speed.toFixed(1)} tok/s` : "–"} />
        <Metric label="Prompt tokens" value={num(a["llm.prompt_tokens"])} />
        <Metric label="Output tokens" value={num(a["llm.completion_tokens"])} />
        <Metric label="Sources in prompt" value={num(a["llm.sources"])} />
        <Metric label="Prompt size" value={a["llm.prompt_chars"] != null ? `${num(a["llm.prompt_chars"])} chars` : "–"} />
        <Metric label="Answer size" value={a["llm.completion_chars"] != null ? `${num(a["llm.completion_chars"])} chars` : "–"} />
        <Metric label="Token counts" value={a["llm.tokens_estimated"] === true ? "estimated" : a["llm.tokens_estimated"] === false ? "reported" : "–"} />
      </dl>
    </div>
  );
}

function num(v: unknown) {
  return typeof v === "number" ? v.toLocaleString() : v == null ? "–" : String(v);
}

function Metric({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <dt className="text-xs text-muted">{label}</dt>
      <dd className="tabular-nums">{value}</dd>
    </div>
  );
}

function Fact({ label, value, warn }: { label: string; value: string; warn?: boolean }) {
  return (
    <div className="rounded-2xl border border-border p-4">
      <dt className="text-sm text-muted">{label}</dt>
      <dd className={cn("mt-1 text-xl font-semibold tabular-nums", warn && "text-danger")}>{value}</dd>
    </div>
  );
}
