import type { Citation } from "@/api/schemas";
import { SourceIcon } from "@/components/SourceIcon";
import { sourceLabel } from "@/lib/sources";

/**
 * The documents an answer used, as compact chips. One chip per document even when several of its
 * passages were cited ("1, 3"); a chip opens the first cited passage.
 */
export function SourceChips({ citations, onOpen }: { citations: Citation[]; onOpen: (c: Citation) => void }) {
  const byDocument = new Map<string, Citation[]>();
  for (const c of citations) byDocument.set(c.documentId, [...(byDocument.get(c.documentId) ?? []), c]);
  if (byDocument.size === 0) return null;
  return (
    <div>
      <h3 className="mb-2 text-xs font-medium text-muted">Sources</h3>
      <ul className="flex flex-wrap gap-2">
        {[...byDocument.values()].map((group) => {
          const c = group[0];
          return (
            <li key={c.documentId} className="min-w-0 max-w-full">
              <button
                onClick={() => onOpen(c)}
                className="flex max-w-full items-center sm:max-w-[22rem] gap-2 rounded-full border border-border bg-surface py-1.5 pl-2 pr-3 text-left text-sm transition-colors hover:border-muted/40 hover:bg-surface-2"
                title={c.section ? `${c.title} › ${c.section}` : (c.title ?? undefined)}
              >
                <span className="flex h-5 min-w-5 shrink-0 items-center justify-center rounded-full bg-surface-3 px-1.5 text-[11px] font-semibold text-muted">
                  {group.map((g) => g.n).join(", ")}
                </span>
                <SourceIcon docType={c.docType} />
                <span className="truncate">{c.title ?? "Untitled"}</span>
                <span className="shrink-0 text-xs text-muted">· {sourceLabel(c.source)}</span>
              </button>
            </li>
          );
        })}
      </ul>
    </div>
  );
}
