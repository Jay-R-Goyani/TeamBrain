import { ChevronDown } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router";
import type { Expert, Reason, Strength } from "@/api/schemas";
import { SourceIcon } from "@/components/SourceIcon";
import { cn, formatDate, initials } from "@/lib/utils";

export type SourceRef = { documentId: string; passage?: number; title: string };

const STRENGTH: Record<Strength, { label: string; className: string; hint: string }> = {
  strong: { label: "Strong evidence", className: "bg-ok-soft text-ok", hint: "Owns or directly worked on this, in several sources" },
  good: { label: "Good evidence", className: "bg-accent-soft text-accent", hint: "Worked on or wrote about this" },
  limited: { label: "Limited evidence", className: "bg-surface-2 text-muted", hint: "Only a little evidence so far" },
};

export function StrengthBadge({ strength }: { strength: Strength }) {
  const s = STRENGTH[strength];
  return (
    <span title={s.hint} className={cn("inline-flex shrink-0 items-center rounded-full px-2.5 py-0.5 text-xs font-medium", s.className)}>
      {s.label}
    </span>
  );
}

/** A person who may help, why (each reason points at the document it came from), and what else they're linked to. */
export function ExpertCard({ expert: e, onOpenSource }: { expert: Expert; onOpenSource: (s: SourceRef) => void }) {
  const [all, setAll] = useState(false);
  const reasons = all ? e.reasons : e.reasons.slice(0, 3);
  return (
    <article className="rounded-2xl border border-border p-4 sm:p-5">
      <div className="flex items-start gap-3">
        <span aria-hidden className="flex size-10 shrink-0 items-center justify-center rounded-full bg-surface-3 text-sm font-semibold">
          {initials(e.name)}
        </span>
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-x-2 gap-y-1">
            <Link to={`/entities/${e.personId}`} className="font-semibold hover:underline">
              {e.name}
            </Link>
            <StrengthBadge strength={e.strength} />
          </div>
          {(e.title || e.team) && <p className="text-sm text-muted">{[e.title, e.team].filter(Boolean).join(" · ")}</p>}
        </div>
      </div>

      <ul className="mt-3 space-y-1.5 text-[15px]">
        {reasons.map((r, i) => (
          <ReasonItem key={i} reason={r} onOpenSource={onOpenSource} />
        ))}
      </ul>
      {e.reasons.length > 3 && (
        <button onClick={() => setAll(!all)} className="mt-2 inline-flex items-center gap-1 text-sm text-muted hover:text-content">
          <ChevronDown className={cn("size-4 transition-transform", all && "rotate-180")} />
          {all ? "Show less" : `${e.reasons.length - 3} more`}
        </button>
      )}

      {e.related.length > 0 && (
        <div className="mt-3 flex flex-wrap gap-1.5">
          {e.related.slice(0, 6).map((r) => (
            <Link key={r.id} to={`/entities/${r.id}`} className="rounded-full bg-surface-2 px-2.5 py-0.5 text-xs hover:bg-surface-3">
              {r.name}
            </Link>
          ))}
        </div>
      )}
    </article>
  );
}

function ReasonItem({ reason: r, onOpenSource }: { reason: Reason; onOpenSource: (s: SourceRef) => void }) {
  return (
    <li className="flex gap-2">
      <span aria-hidden className="mt-2.5 size-1 shrink-0 rounded-full bg-muted" />
      <span className="min-w-0">
        {r.text}
        {r.documentId && (
          <button
            onClick={() => onOpenSource({ documentId: r.documentId!, passage: r.passage ?? undefined, title: r.title ?? "Source" })}
            className="ml-1.5 inline-flex max-w-full items-center gap-1 align-baseline text-sm text-accent hover:underline"
          >
            <SourceIcon docType={r.docType} className="size-3.5 text-accent" />
            <span className="truncate">{r.title ?? "Source"}</span>
            {r.updatedAt && <span className="shrink-0 text-muted">· {formatDate(r.updatedAt)}</span>}
          </button>
        )}
      </span>
    </li>
  );
}
