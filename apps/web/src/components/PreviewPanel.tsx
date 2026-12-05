import { ExternalLink } from "lucide-react";
import { useEffect, useRef } from "react";
import { usePreview } from "@/api/hooks";
import { ApiError } from "@/api/client";
import { useAuth } from "@/auth/context";
import { formatDate, safeUrl } from "@/lib/utils";
import { Highlight } from "./Highlight";
import { Markdown } from "./Markdown";
import { sourceLabel, sourceType } from "@/lib/sources";
import { SourceIcon } from "./SourceIcon";
import { EmptyState, ErrorState } from "./States";
import { Button } from "./ui/button";
import { Skeleton } from "./ui/skeleton";

/**
 * A document's text inside TeamBrain. Fetched fresh every time it opens: the API re-checks
 * access on each request, so a revoked document can't be previewed from an old result.
 */
export function PreviewPanel({ documentId, passage, query, showTitle }: { documentId: string; passage?: number; query?: string; showTitle?: boolean }) {
  const { user } = useAuth();
  const preview = usePreview(documentId, user?.profile.sub ?? "", passage, query);
  const focus = useRef<HTMLElement | null>(null);

  useEffect(() => {
    focus.current?.scrollIntoView({ block: "center" });
  }, [preview.data]);

  if (preview.isPending) {
    return (
      <div className="space-y-3" aria-busy>
        <Skeleton className="h-5 w-1/2" />
        <Skeleton className="h-24 w-full" />
        <Skeleton className="h-24 w-full" />
      </div>
    );
  }
  if (preview.error) {
    if (preview.error instanceof ApiError && preview.error.status === 404) {
      return (
        <EmptyState title="This document isn't available">
          It may have been deleted, or you no longer have access to it in its source tool.
        </EmptyState>
      );
    }
    return <ErrorState error={preview.error} onRetry={() => preview.refetch()} />;
  }
  const d = preview.data!;
  return (
    <article>
      {showTitle && <h1 className="mb-3 text-2xl font-semibold leading-tight">{d.title ?? "Untitled"}</h1>}
      <div className="flex flex-wrap items-center gap-x-3 gap-y-1 text-sm text-muted">
        <span className="inline-flex items-center gap-1.5">
          <SourceIcon docType={d.docType} /> {sourceLabel(d.source)}
        </span>
        {d.docType && <span>{d.docType.replace("_", " ")}</span>}
        {d.author && <span>by {d.author}</span>}
        {d.updatedAt && <span>updated {formatDate(d.updatedAt)}</span>}
      </div>
      {sourceType(d.source) === "kayzen" ? (
        // generated sample documents have made-up links; there's no original to open
        <p className="mt-4 text-sm text-muted">Sample document from the demo workspace. There's no original to open.</p>
      ) : safeUrl(d.url) && (
        <Button asChild variant="ink" size="sm" className="mt-4 rounded-full px-4">
          <a href={safeUrl(d.url)!} target="_blank" rel="noopener noreferrer">
            Open in {sourceLabel(d.source)} <ExternalLink aria-hidden />
          </a>
        </Button>
      )}
      <div className="mt-6 space-y-5">
        {d.passages.map((p) => {
          const focused = d.focus === p.passage;
          return (
            <section
              key={p.passage}
              ref={focused ? (el) => { focus.current = el; } : undefined}
              aria-current={focused ? "true" : undefined}
              className={focused ? "rounded-lg border-l-4 border-accent bg-accent-soft p-4" : "px-1"}
            >
              {p.section && <h3 className="mb-1 text-sm font-semibold">{p.section}</h3>}
              {p.highlight.some((s) => s.match) ? (
                // search terms highlighted: show the passage as text so the marks line up
                <p className="whitespace-pre-line text-[15px] leading-relaxed">
                  <Highlight segments={p.highlight} fallback={p.text} />
                </p>
              ) : (
                <div className="text-[15px] [&_.answer]:text-[15px]">
                  <Markdown text={p.text} />
                </div>
              )}
            </section>
          );
        })}
      </div>
    </article>
  );
}
