import { useParams, useSearchParams } from "react-router";
import { PreviewPanel } from "@/components/PreviewPanel";
import { EmptyState } from "@/components/States";
import { UUID_RE } from "@/lib/utils";

export function DocumentPage() {
  const { id } = useParams();
  const [params] = useSearchParams();
  const passage = Number(params.get("passage") ?? "");
  if (!id || !UUID_RE.test(id)) {
    return <EmptyState title="This document isn't available" />;
  }
  return (
    <div className="flex-1 overflow-y-auto">
      <div className="mx-auto max-w-3xl px-4 py-8">
      <PreviewPanel showTitle documentId={id!} passage={params.has("passage") && Number.isInteger(passage) && passage >= 0 ? passage : undefined} query={params.get("q") ?? undefined} />
      </div>
    </div>
  );
}
