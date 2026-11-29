import { ChevronRight } from "lucide-react";
import { useState } from "react";
import { Link, useParams } from "react-router";
import { ApiError } from "@/api/client";
import { useEntity, useRelated, type Relationship } from "@/api/graph";
import { useAuth } from "@/auth/context";
import { StrengthBadge, type SourceRef } from "@/components/people/ExpertCard";
import { PreviewPanel } from "@/components/PreviewPanel";
import { SourceIcon } from "@/components/SourceIcon";
import { EmptyState, ErrorState } from "@/components/States";
import { Sheet } from "@/components/ui/sheet";
import { Skeleton } from "@/components/ui/skeleton";
import { cn, formatDate, initials, UUID_RE } from "@/lib/utils";

const TYPE_LABELS: Record<string, string> = {
  PERSON: "Person",
  TEAM: "Team",
  PROJECT: "Project",
  SERVICE: "Service",
  TECHNOLOGY: "Technology",
  TOPIC: "Topic",
  DECISION: "Decision",
};

// how a relationship reads from this entity's side
const OUT: Record<string, string> = {
  MEMBER_OF: "Member of",
  WORKED_ON: "Worked on",
  CONTRIBUTED_TO: "Contributed to",
  OWNS: "Owns",
  AUTHORED: "Wrote",
  DISCUSSED: "Discussed",
  MENTIONED: "Mentioned",
  MADE: "Decisions made",
  USES: "Uses",
  OWNED_BY: "Owned by",
  DESCRIBES: "Describes",
  AFFECTS: "Affects",
  RELATED_TO: "Related to",
};
const IN: Record<string, string> = {
  MEMBER_OF: "Members",
  WORKED_ON: "People who worked on it",
  CONTRIBUTED_TO: "Contributors",
  OWNS: "Owners",
  AUTHORED: "Written by",
  DISCUSSED: "Discussed by",
  MENTIONED: "Mentioned by",
  MADE: "Made by",
  USES: "Used by",
  OWNED_BY: "Owns",
  DESCRIBES: "Described in",
  AFFECTS: "Affected by",
  RELATED_TO: "Related to",
};

/** One person, project, technology, ... and what it's connected to, each link with its evidence. */
export function EntityPage() {
  const { id } = useParams();
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const valid = !!id && UUID_RE.test(id);
  const entity = useEntity(valid ? id : undefined, sub);
  const related = useRelated(id, entity.data?.type === "PROJECT", sub);
  const [preview, setPreview] = useState<SourceRef | null>(null);

  if (!valid || (entity.error instanceof ApiError && entity.error.status === 404)) {
    return (
      <EmptyState title="This isn't available">
        It doesn't exist, or nothing you can access mentions it.{" "}
        <Link to="/people" className="text-accent underline underline-offset-2">
          Find people
        </Link>
      </EmptyState>
    );
  }
  if (entity.error) return <ErrorState error={entity.error} onRetry={() => entity.refetch()} />;

  const e = entity.data;
  const groups = new Map<string, Relationship[]>();
  for (const r of e?.relationships ?? []) {
    const key = `${r.direction}:${r.type}`;
    groups.set(key, [...(groups.get(key) ?? []), r]);
  }

  return (
    <div className="flex-1 overflow-y-auto">
      <div className="mx-auto max-w-3xl px-4 py-6">
        {!e ? (
          <div className="space-y-3">
            <Skeleton className="h-10 w-1/2" />
            <Skeleton className="h-40 rounded-2xl" />
          </div>
        ) : (
          <>
            <header className="flex items-center gap-4">
              {e.type === "PERSON" && (
                <span aria-hidden className="flex size-14 shrink-0 items-center justify-center rounded-full bg-surface-3 text-lg font-semibold">
                  {initials(e.name)}
                </span>
              )}
              <div className="min-w-0">
                <p className="text-sm text-muted">{TYPE_LABELS[e.type] ?? e.type}</p>
                <h1 className="text-2xl font-semibold tracking-tight">{e.name}</h1>
                {e.detail && <p className="text-muted">{e.detail}</p>}
              </div>
            </header>

            {groups.size === 0 && <p className="mt-8 text-muted">Nothing you can access connects anything else to {e.name} yet.</p>}
            {[...groups].map(([key, rels]) => {
              const [direction, type] = key.split(":");
              return (
                <section key={key} className="mt-8">
                  <h2 className="mb-2 text-sm font-semibold text-muted">{(direction === "out" ? OUT : IN)[type] ?? type}</h2>
                  <ul className="divide-y divide-border rounded-2xl border border-border">
                    {rels.map((r) => (
                      <RelationshipRow key={r.other.id} relationship={r} onOpenSource={setPreview} />
                    ))}
                  </ul>
                </section>
              );
            })}

            {e.type === "PROJECT" && related.data && related.data.length > 0 && (
              <section className="mt-8">
                <h2 className="mb-2 text-sm font-semibold text-muted">Similar projects</h2>
                <ul className="divide-y divide-border rounded-2xl border border-border">
                  {related.data.map((r) => (
                    <li key={r.entity.id} className="px-4 py-3">
                      <Link to={`/entities/${r.entity.id}`} className="font-medium hover:underline">
                        {r.entity.name}
                      </Link>
                      <p className="text-sm text-muted">{r.reasons.join(" · ")}</p>
                    </li>
                  ))}
                </ul>
              </section>
            )}
          </>
        )}
      </div>

      <Sheet open={!!preview} onOpenChange={(o) => !o && setPreview(null)} title={preview?.title ?? "Source"}>
        {preview && <PreviewPanel documentId={preview.documentId} passage={preview.passage} />}
      </Sheet>
    </div>
  );
}

function RelationshipRow({ relationship: r, onOpenSource }: { relationship: Relationship; onOpenSource: (s: SourceRef) => void }) {
  const [open, setOpen] = useState(false);
  return (
    <li>
      <div className="flex items-center gap-3 px-4 py-3">
        <button
          onClick={() => setOpen(!open)}
          aria-expanded={open}
          aria-label={`${open ? "Hide" : "Show"} evidence for ${r.other.name}`}
          className="rounded p-0.5 text-muted hover:text-content"
        >
          <ChevronRight className={cn("size-4 transition-transform", open && "rotate-90")} />
        </button>
        <div className="min-w-0 flex-1">
          <Link to={`/entities/${r.other.id}`} className="font-medium hover:underline">
            {r.other.name}
          </Link>
          {r.other.detail && <span className="ml-2 text-sm text-muted">{r.other.detail}</span>}
        </div>
        <span className="hidden text-xs text-muted sm:inline">
          {r.evidenceCount} source{r.evidenceCount === 1 ? "" : "s"}
        </span>
        <StrengthBadge strength={r.strength} />
      </div>
      {open && (
        <ul className="space-y-2 border-t border-border bg-surface-2/50 px-4 py-3 pl-11 text-sm">
          {r.evidence.map((ev, i) => (
            <li key={i}>
              {ev.documentId ? (
                <button
                  onClick={() => onOpenSource({ documentId: ev.documentId!, passage: ev.passage ?? undefined, title: ev.title ?? "Source" })}
                  className="inline-flex items-center gap-1.5 font-medium text-accent hover:underline"
                >
                  <SourceIcon docType={ev.docType} className="size-3.5 text-accent" /> {ev.title ?? "Source"}
                </button>
              ) : (
                <span className="font-medium">Company directory</span>
              )}
              {ev.updatedAt && <span className="text-muted"> · {formatDate(ev.updatedAt)}</span>}
              {ev.snippet && <p className="mt-0.5 text-muted">“{ev.snippet}”</p>}
            </li>
          ))}
        </ul>
      )}
    </li>
  );
}
