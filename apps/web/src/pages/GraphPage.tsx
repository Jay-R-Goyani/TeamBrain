import { Network, Search } from "lucide-react";
import { useState, type FormEvent } from "react";
import { Link, useSearchParams } from "react-router";
import { useEntitySearch } from "@/api/graph";
import { useMe } from "@/api/hooks";
import { useAuth } from "@/auth/context";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { cn, initials } from "@/lib/utils";

const TYPE_LABELS: Record<string, string> = {
  PERSON: "Person",
  TEAM: "Team",
  PROJECT: "Project",
  SERVICE: "Service",
  TECHNOLOGY: "Technology",
  TOPIC: "Topic",
  DECISION: "Decision",
  INCIDENT: "Incident",
};

const TYPES = ["PERSON", "TEAM", "PROJECT", "SERVICE", "TECHNOLOGY", "INCIDENT", "DECISION", "TOPIC"];
const EXAMPLES = ["Kafka", "Project Atlas", "Checkout", "Reporting", "Platform"];

/**
 * Explore the knowledge graph: search people, projects, technologies, incidents by name, filter
 * by kind, open one to see its connections. Only what the signed-in user can see exists here.
 */
export function GraphPage() {
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const me = useMe(!!user);
  const [params, setParams] = useSearchParams();
  const q = params.get("q") ?? "";
  const type = params.get("type") ?? "";
  const [input, setInput] = useState(q);
  const results = useEntitySearch(q, type || undefined, sub);

  const search = (value: string, kind = type) => {
    const next = value.trim();
    if (!next) return;
    setParams(kind ? { q: next, type: kind } : { q: next });
  };
  const submit = (e: FormEvent) => {
    e.preventDefault();
    search(input);
  };

  return (
    <div className="flex-1 overflow-y-auto">
      <div className={cn("mx-auto w-full max-w-3xl px-4", q ? "pt-4" : "pt-[14vh]")}>
        {!q && (
          <div className="mb-8 text-center">
            <Network className="mx-auto size-8 text-accent" aria-hidden />
            <h1 className="mt-4 text-[28px] font-semibold tracking-tight">Explore the knowledge graph</h1>
            <p className="mt-2 text-muted">
              How people, teams, projects, services, technologies and incidents at {me.data?.workspaceName || "your company"} connect,
              from documents you can see. Every connection shows its evidence.
            </p>
          </div>
        )}
        <form
          onSubmit={submit}
          role="search"
          className="flex items-center gap-2 rounded-full border border-border bg-surface px-4 py-2 shadow-[0_2px_12px_rgba(0,0,0,0.05)] focus-within:border-muted/40 has-[input:focus-visible]:ring-2 has-[input:focus-visible]:ring-accent/60"
        >
          <Search className="size-5 shrink-0 text-muted" aria-hidden />
          <label htmlFor="graph-q" className="sr-only">
            Person, project, technology, team or incident
          </label>
          <input
            id="graph-q"
            value={input}
            onChange={(e) => setInput(e.target.value)}
            placeholder="A person, project, technology, team or incident"
            className="h-9 flex-1 bg-transparent text-base placeholder:text-muted focus:outline-none focus-visible:outline-none"
            autoFocus={!q}
          />
          <button type="submit" disabled={!input.trim()} className="rounded-full bg-ink px-4 py-1.5 text-sm font-medium text-ink-contrast disabled:bg-surface-3 disabled:text-muted">
            Explore
          </button>
        </form>
        <ul className="mt-3 flex flex-wrap gap-1.5" aria-label="Filter by kind">
          <li>
            <FilterChip active={!type} onClick={() => (q ? search(q, "") : setParams({}))}>
              Everything
            </FilterChip>
          </li>
          {TYPES.map((t) => (
            <li key={t}>
              <FilterChip active={type === t} onClick={() => (q ? search(q, t) : setParams({ type: t }))}>
                {TYPE_LABELS[t]}
              </FilterChip>
            </li>
          ))}
        </ul>
        {!q && (
          <ul className="mt-6 flex flex-wrap justify-center gap-2" aria-label="Examples">
            {EXAMPLES.map((x) => (
              <li key={x}>
                <button
                  onClick={() => {
                    setInput(x);
                    search(x);
                  }}
                  className="rounded-full border border-border px-4 py-2 text-sm text-muted hover:bg-surface-2 hover:text-content"
                >
                  {x}
                </button>
              </li>
            ))}
          </ul>
        )}

        {q && (
          <section className="mt-6 pb-10" aria-live="polite" aria-busy={results.isFetching}>
            {results.isPending && (
              <div className="space-y-2">
                {[0, 1, 2, 3].map((i) => (
                  <Skeleton key={i} className="h-14 rounded-2xl" />
                ))}
              </div>
            )}
            {results.error && <ErrorState error={results.error} onRetry={() => results.refetch()} />}
            {results.data && results.data.length === 0 && (
              <div className="rounded-2xl border border-border bg-surface-2 px-5 py-6 text-center">
                <p className="font-medium">Nothing you can see matches “{q}”</p>
                <p className="mt-1 text-sm text-muted">
                  The graph only holds what documents you can open support. Try another name, or{" "}
                  <Link to={`/search?q=${encodeURIComponent(q)}`} className="text-accent underline underline-offset-2">
                    search documents
                  </Link>
                  .
                </p>
              </div>
            )}
            {results.data && results.data.length > 0 && (
              <ul className={cn("divide-y divide-border rounded-2xl border border-border", results.isPlaceholderData && "opacity-50")}>
                {results.data.map((e) => (
                  <li key={e.id}>
                    <Link to={`/entities/${e.id}`} className="flex items-center gap-3 px-4 py-3 hover:bg-surface-2">
                      <span aria-hidden className="flex size-9 shrink-0 items-center justify-center rounded-full bg-surface-3 text-xs font-semibold">
                        {e.type === "PERSON" ? initials(e.name) : (TYPE_LABELS[e.type] ?? e.type).slice(0, 2).toUpperCase()}
                      </span>
                      <span className="min-w-0 flex-1">
                        <span className="block truncate font-medium">{e.name}</span>
                        <span className="block truncate text-sm text-muted">{[TYPE_LABELS[e.type] ?? e.type, e.detail].filter(Boolean).join(" · ")}</span>
                      </span>
                    </Link>
                  </li>
                ))}
              </ul>
            )}
          </section>
        )}
      </div>
    </div>
  );
}

function FilterChip({ active, onClick, children }: { active: boolean; onClick: () => void; children: string }) {
  return (
    <button
      onClick={onClick}
      aria-pressed={active}
      className={cn("rounded-full border px-3 py-1 text-sm", active ? "border-ink bg-ink text-ink-contrast" : "border-border text-muted hover:bg-surface-2 hover:text-content")}
    >
      {children}
    </button>
  );
}
