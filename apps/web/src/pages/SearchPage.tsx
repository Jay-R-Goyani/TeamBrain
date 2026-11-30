import { ChevronLeft, ChevronRight, ExternalLink, ThumbsDown, ThumbsUp } from "lucide-react";
import { useState } from "react";
import { useNavigate, useSearchParams } from "react-router";
import { useFacets, useSearch, useSearchFeedback } from "@/api/hooks";
import type { SearchResult } from "@/api/schemas";
import { useAuth } from "@/auth/context";
import { Highlight } from "@/components/Highlight";
import { PreviewPanel } from "@/components/PreviewPanel";
import { SearchBox } from "@/components/SearchBox";
import { SourceIcon } from "@/components/SourceIcon";
import { sourceLabel } from "@/lib/sources";
import { EmptyState, ErrorState } from "@/components/States";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Sheet } from "@/components/ui/sheet";
import { Skeleton } from "@/components/ui/skeleton";
import { cn, formatDate, safeUrl } from "@/lib/utils";

const DATES: [string, string, number | null][] = [
  ["any", "Any time", null],
  ["30d", "Past 30 days", 30],
  ["1y", "Past year", 365],
];

export function SearchPage() {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const q = params.get("q") ?? "";
  const page = Number(params.get("page") ?? "0") || 0;
  const source = params.getAll("source");
  const type = params.getAll("type");
  const date = params.get("date") ?? "any";
  const [today] = useState(() => Date.now());
  const days = DATES.find((d) => d[0] === date)?.[2] ?? null;
  const updatedAfter = days ? new Date(today - days * 86_400_000).toISOString().slice(0, 10) + "T00:00:00Z" : undefined;
  const offset = params.get("offset");
  const search = useSearch({ q, page, offset: offset === null ? undefined : Number(offset), source, type, updatedAfter }, sub);
  const facets = useFacets(sub);
  const [preview, setPreview] = useState<SearchResult | null>(null);

  const update = (mut: (p: URLSearchParams) => void) => {
    const next = new URLSearchParams(params);
    mut(next);
    next.delete("page");
    next.delete("offset");
    next.delete("trail");
    setParams(next);
  };
  const toggle = (key: string, value: string) =>
    update((p) => {
      const all = p.getAll(key);
      p.delete(key);
      (all.includes(value) ? all.filter((v) => v !== value) : [...all, value]).forEach((v) => p.append(key, v));
    });

  const box = <SearchBox key={q} initial={q} shortcut size={q ? "md" : "lg"} autoFocus={!q} onSearch={(next) => navigate(`/search?q=${encodeURIComponent(next)}`)} />;

  if (!q) {
    return (
      <div className="flex flex-1 flex-col items-center justify-center px-4 pb-[12vh]">
        <h1 className="mb-2 text-center text-[28px] font-semibold tracking-tight">Search company knowledge</h1>
        <p className="mb-8 text-center text-muted">Documents, pages, tickets and conversations from your connected sources, that you can access.</p>
        <div className="w-full max-w-2xl">{box}</div>
      </div>
    );
  }

  return (
    <div className="flex-1 overflow-y-auto">
    <div className="mx-auto max-w-6xl px-4 pt-2">{box}</div>
    <div className="mx-auto grid max-w-6xl gap-8 px-4 py-8 md:grid-cols-[200px_minmax(0,1fr)]">
      <aside aria-label="Filters" className="space-y-6 text-sm">
        {facets.isPending && (
          <div className="space-y-2" aria-busy>
            <Skeleton className="h-4 w-24" />
            <Skeleton className="h-4 w-32" />
            <Skeleton className="h-4 w-28" />
          </div>
        )}
        {facets.isError && (
          <p role="alert" className="text-danger">
            Source and type filters couldn't be loaded.{" "}
            <button onClick={() => facets.refetch()} className="underline underline-offset-2">
              Try again
            </button>
          </p>
        )}
        {facets.data && (
        <>
        <fieldset>
          <legend className="mb-2 font-semibold">Source</legend>
          {(facets.data?.sources ?? []).map((s) => (
            <label key={s} className="flex min-h-8 cursor-pointer items-center gap-2">
              <input type="checkbox" className="size-4 accent-[var(--accent)]" checked={source.includes(s)} onChange={() => toggle("source", s)} />
              {sourceLabel(s)}
            </label>
          ))}
        </fieldset>
        <fieldset>
          <legend className="mb-2 font-semibold">Type</legend>
          {(facets.data?.docTypes ?? []).slice(0, 10).map((t) => (
            <label key={t} className="flex min-h-8 cursor-pointer items-center gap-2">
              <input type="checkbox" className="size-4 accent-[var(--accent)]" checked={type.includes(t)} onChange={() => toggle("type", t)} />
              {t.replace("_", " ")}
            </label>
          ))}
        </fieldset>
        </>
        )}
        <fieldset>
          <legend className="mb-2 font-semibold">Updated</legend>
          {DATES.map(([key, label]) => (
            <label key={key} className="flex min-h-8 cursor-pointer items-center gap-2">
              <input type="radio" name="date" className="size-4 accent-[var(--accent)]" checked={date === key} onChange={() => update((p) => (key === "any" ? p.delete("date") : p.set("date", key)))} />
              {label}
            </label>
          ))}
        </fieldset>
      </aside>

      <section aria-labelledby="results-heading" aria-busy={search.isFetching}>
        <div className="flex flex-wrap items-baseline justify-between gap-3">
          <h1 id="results-heading" className="text-lg font-semibold">
            Results for “{q}”
          </h1>
          <Button variant="link" size="sm" onClick={() => navigate(`/?q=${encodeURIComponent(q)}`)}>
            Ask TeamBrain about this
          </Button>
        </div>
        {search.data && (
          <p className="mt-1 text-xs text-muted" role="status">
            {search.data.results.length === 0 ? "No results" : `Page ${page + 1}`} · {search.data.mode === "hybrid" ? "keyword + meaning" : "keyword only"} · {search.data.tookMs} ms
          </p>
        )}
        {search.isPending && (
          <div className="mt-6 space-y-6">
            {[0, 1, 2].map((i) => (
              <div key={i} className="space-y-2">
                <Skeleton className="h-5 w-2/3" />
                <Skeleton className="h-4 w-full" />
                <Skeleton className="h-4 w-5/6" />
              </div>
            ))}
          </div>
        )}
        {search.error && <ErrorState error={search.error} onRetry={() => search.refetch()} />}
        {search.data && search.data.results.length === 0 && (
          <EmptyState title="Nothing you can access matches that">
            Try fewer or different words, remove filters, or ask a question instead. Documents you don't have access to never appear.
          </EmptyState>
        )}
        {/* the previous results stay on screen while the next page loads; say so and dim them */}
        <ol className={cn("mt-6 space-y-7 transition-opacity", search.isPlaceholderData && "opacity-50")} aria-busy={search.isPlaceholderData}>
          {search.data?.results.map((r) => (
            <ResultItem key={r.documentId} r={r} query={q} onPreview={() => setPreview(r)} />
          ))}
        </ol>
        {search.data && (page > 0 || search.data.hasMore) && (
          <nav aria-label="Pages" className="mt-10 flex items-center gap-3">
            <Button size="sm" disabled={page === 0} onClick={() => setParams((p) => previousPage(p, page))}>
              <ChevronLeft aria-hidden /> Previous
            </Button>
            <span className="text-sm text-muted">Page {page + 1}</span>
            <Button
              size="sm"
              disabled={!search.data.hasMore}
              onClick={() => setParams((p) => nextPage(p, page, search.data!.nextOffset))}
            >
              Next <ChevronRight aria-hidden />
            </Button>
          </nav>
        )}
      </section>

      <Sheet open={!!preview} onOpenChange={(o) => !o && setPreview(null)} title={preview?.title ?? "Preview"}>
        {preview && <PreviewPanel documentId={preview.documentId} passage={preview.passage} query={q} />}
      </Sheet>
    </div>
    </div>
  );
}

function ResultItem({ r, query, onPreview }: { r: SearchResult; query: string; onPreview: () => void }) {
  const feedback = useSearchFeedback();
  return (
    <li>
      <div className="flex items-center gap-2 text-xs text-muted">
        <SourceIcon docType={r.docType} />
        <span>{sourceLabel(r.source)}</span>
        {r.section && <span className="truncate">· {r.section}</span>}
      </div>
      <h2 className="mt-1 text-base font-semibold leading-snug">
        <button onClick={onPreview} className="text-left text-accent hover:underline">
          {r.title ?? "Untitled"}
        </button>
      </h2>
      <p className="mt-1 text-sm leading-relaxed">
        <Highlight segments={r.snippet} />
      </p>
      <div className="mt-2 flex flex-wrap items-center gap-x-3 gap-y-1 text-xs text-muted">
        {r.docType && <Badge>{r.docType.replace("_", " ")}</Badge>}
        {r.author && <span>{r.author}</span>}
        {r.updatedAt && <span>Updated {formatDate(r.updatedAt)}</span>}
        {r.source !== "kayzen" && safeUrl(r.url) && (
          <a href={safeUrl(r.url)!} target="_blank" rel="noopener noreferrer" className="inline-flex items-center gap-1 hover:text-content">
            Open in {sourceLabel(r.source)} <ExternalLink className="size-3" aria-hidden />
          </a>
        )}
        <span className="ml-auto inline-flex items-center gap-1">
          {feedback.isError && (
            <span role="alert" className="text-danger">
              Feedback wasn't saved. Try again.
            </span>
          )}
          {feedback.isSuccess ? (
            <span role="status">Thanks for the feedback</span>
          ) : (
            <>
              <button className="rounded p-1.5 hover:bg-surface-2 disabled:opacity-50" disabled={feedback.isPending} aria-label="Good result" onClick={() => feedback.mutate({ query, documentId: r.documentId, rating: "helpful" })}>
                <ThumbsUp className="size-3.5" />
              </button>
              <button className="rounded p-1.5 hover:bg-surface-2 disabled:opacity-50" disabled={feedback.isPending} aria-label="Not relevant" onClick={() => feedback.mutate({ query, documentId: r.documentId, rating: "not_helpful", reason: "not_relevant" })}>
                <ThumbsDown className="size-3.5" />
              </button>
            </>
          )}
        </span>
      </div>
    </li>
  );
}

// Each page starts where the previous one stopped in the ranking (results the user can't read are
// skipped, so page × size would repeat or miss results). The start of every earlier page is kept in
// the URL so Previous works from a shared link too, not just from browser history.
function nextPage(p: URLSearchParams, page: number, nextOffset: number) {
  const trail = p.get("trail");
  p.set("trail", [trail, p.get("offset") ?? "0"].filter((x) => x !== null && x !== "").join(","));
  p.set("page", String(page + 1));
  p.set("offset", String(nextOffset));
  return p;
}

function previousPage(p: URLSearchParams, page: number) {
  const trail = (p.get("trail") ?? "").split(",").filter(Boolean);
  const offset = trail.pop();
  if (page <= 1 || offset === undefined) {
    p.delete("page");
    p.delete("offset");
    p.delete("trail");
  } else {
    p.set("page", String(page - 1));
    p.set("offset", offset);
    if (trail.length) p.set("trail", trail.join(","));
    else p.delete("trail");
  }
  return p;
}
