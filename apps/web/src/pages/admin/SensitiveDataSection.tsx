import { ExternalLink } from "lucide-react";
import { useState } from "react";
import { Link } from "react-router";
import { type SensitiveData, useSensitiveData } from "@/api/workspace";
import { ErrorState } from "@/components/States";
import { Skeleton } from "@/components/ui/skeleton";
import { relativeTime } from "@/lib/dates";
import { sourceLabel } from "@/lib/sources";
import { cn, safeUrl } from "@/lib/utils";
import { findingLabel } from "./sensitive";

const SEVERITY = {
  high: { label: "High", className: "bg-danger-soft text-danger" },
  medium: { label: "Medium", className: "bg-warn-soft text-warn" },
  low: { label: "Low", className: "bg-surface-2 text-muted" },
};

const SHOWN = 5;

// documents where the sensitive-data worker found secrets or personal data
export function SensitiveDataSection() {
  const sensitive = useSensitiveData();
  const [all, setAll] = useState(false);
  const d = sensitive.data;
  return (
    <section className="mt-10">
      <h2 className="mb-3 text-lg font-semibold">Sensitive data</h2>
      {sensitive.error ? (
        <ErrorState error={sensitive.error} onRetry={() => sensitive.refetch()} />
      ) : !d ? (
        <Skeleton className="h-24 rounded-2xl" />
      ) : d.scannedDocuments === 0 ? (
        <p className="rounded-2xl border border-border px-5 py-4 text-sm text-muted">
          No documents scanned yet. The sensitive-data worker checks documents for credentials and personal data once they're
          indexed.
        </p>
      ) : (
        <div className="rounded-2xl border border-border text-sm">
          <p className="px-5 py-4">
            {d.documentsWithFindings === 0
              ? `No credentials or personal data found in ${d.scannedDocuments.toLocaleString()} scanned documents`
              : `${d.documentsWithFindings.toLocaleString()} of ${d.scannedDocuments.toLocaleString()} scanned documents contain credentials or personal data`}
            <span className="text-muted"> · last scan {relativeTime(d.lastScannedAt)}</span>
          </p>
          {d.documents.length > 0 && (
            <ul className="divide-y divide-border border-t border-border">
              {(all ? d.documents : d.documents.slice(0, SHOWN)).map((doc) => (
                <DocumentRow key={doc.documentId} doc={doc} />
              ))}
            </ul>
          )}
          {d.documents.length > SHOWN && (
            <button type="button" className="w-full border-t border-border px-5 py-2.5 text-left text-accent hover:underline" onClick={() => setAll(!all)}>
              {all ? "Show fewer" : `Show all ${d.documents.length}`}
            </button>
          )}
        </div>
      )}
    </section>
  );
}

function DocumentRow({ doc }: { doc: SensitiveData["documents"][number] }) {
  const severity = SEVERITY[doc.severity];
  const first = doc.findings.flatMap((f) => f.passages).sort((a, b) => a - b)[0];
  const href = safeUrl(doc.url);
  return (
    <li className="flex items-start gap-3 px-5 py-3">
      <span className={cn("mt-0.5 shrink-0 rounded-full px-2 py-0.5 text-xs font-medium", severity.className)}>{severity.label}</span>
      <div className="min-w-0 flex-1">
        {doc.readable ? (
          // the preview re-checks access and scrolls to the first passage with a finding
          <Link to={`/documents/${encodeURIComponent(doc.documentId)}${first !== undefined ? `?passage=${first}` : ""}`} className="block truncate font-medium hover:underline">
            {doc.title || "Untitled document"}
          </Link>
        ) : (
          <p className="truncate text-muted" title="You can't open this document yourself, so its title isn't shown">
            A document you don't have access to
          </p>
        )}
        <p className="truncate text-muted">
          {sourceLabel(doc.source)} · {doc.findings.map(findingLabel).join(", ")}
          {doc.findings.some((f) => f.inTitle) && " (also in the title)"} · scanned {relativeTime(doc.scannedAt)}
        </p>
      </div>
      {href && (
        <a href={href} target="_blank" rel="noopener noreferrer" className="shrink-0 text-muted hover:text-ink" aria-label="Open in the source">
          <ExternalLink className="size-4" />
        </a>
      )}
    </li>
  );
}
