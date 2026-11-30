import { Search, UserRoundSearch } from "lucide-react";
import { useState, type FormEvent } from "react";
import { Link, useSearchParams } from "react-router";
import { useExperts } from "@/api/graph";
import { useMe } from "@/api/hooks";
import { useAuth } from "@/auth/context";
import { ExpertCard, type SourceRef } from "@/components/people/ExpertCard";
import { PreviewPanel } from "@/components/PreviewPanel";
import { ErrorState } from "@/components/States";
import { Sheet } from "@/components/ui/sheet";
import { Skeleton } from "@/components/ui/skeleton";
import { cn } from "@/lib/utils";

// topics, not claims: whether anyone qualifies depends on the evidence found
const EXAMPLES = ["Who knows Kafka?", "Who worked on Project Atlas?", "Who can help debug Kafka consumer lag?", "Who owns the Checkout API?"];

/** Find people by what they've demonstrably worked on, with the evidence for each suggestion. */
export function PeoplePage() {
  const { user } = useAuth();
  const me = useMe(!!user);
  const [params, setParams] = useSearchParams();
  const q = params.get("q") ?? "";
  const [input, setInput] = useState(q);
  const experts = useExperts(q, user?.profile.sub ?? "");
  const [preview, setPreview] = useState<SourceRef | null>(null);

  const search = (value: string) => {
    const next = value.trim();
    if (next) setParams({ q: next });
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
            <UserRoundSearch className="mx-auto size-8 text-accent" aria-hidden />
            <h1 className="mt-4 text-[28px] font-semibold tracking-tight">Find people who can help</h1>
            <p className="mt-2 text-muted">
              Based on what people at {me.data?.workspaceName || "your company"} have actually worked on, written and discussed,
              in sources you can see.
            </p>
          </div>
        )}
        <form onSubmit={submit} role="search" className="flex items-center gap-2 rounded-full border border-border bg-surface px-4 py-2 shadow-[0_2px_12px_rgba(0,0,0,0.05)] focus-within:border-muted/40 has-[input:focus-visible]:ring-2 has-[input:focus-visible]:ring-accent/60">
          <Search className="size-5 shrink-0 text-muted" aria-hidden />
          <label htmlFor="people-q" className="sr-only">
            Topic, technology or project
          </label>
          <input
            id="people-q"
            value={input}
            onChange={(e) => setInput(e.target.value)}
            placeholder="A technology, project or problem, e.g. Kafka consumer lag"
            className="h-9 flex-1 bg-transparent text-base placeholder:text-muted focus:outline-none focus-visible:outline-none"
            autoFocus={!q}
          />
          <button type="submit" disabled={!input.trim()} className="rounded-full bg-ink px-4 py-1.5 text-sm font-medium text-ink-contrast disabled:bg-surface-3 disabled:text-muted">
            Find
          </button>
        </form>
        {!q && (
          <ul className="mt-4 flex flex-wrap justify-center gap-2" aria-label="Examples">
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
          <section className="mt-6 pb-10" aria-live="polite" aria-busy={experts.isFetching}>
            {experts.isPending && (
              <div className="space-y-3">
                {[0, 1, 2].map((i) => (
                  <Skeleton key={i} className="h-36 rounded-2xl" />
                ))}
              </div>
            )}
            {experts.error && <ErrorState error={experts.error} onRetry={() => experts.refetch()} />}
            {experts.data && (
              <>
                {experts.data.topics.length > 0 && (
                  <p className="mb-4 text-sm text-muted">
                    Looking for evidence about{" "}
                    {experts.data.topics.map((t, i) => (
                      <span key={t.id}>
                        {i > 0 && ", "}
                        <Link to={`/entities/${t.id}`} className="font-medium text-content hover:underline">
                          {t.name}
                        </Link>
                      </span>
                    ))}
                  </p>
                )}
                {experts.data.insufficient && (
                  <div className="mb-4 rounded-2xl border border-border bg-surface-2 px-5 py-4">
                    <p className="font-medium">{experts.data.message ?? "We couldn't find enough evidence to confidently identify an expert."}</p>
                    <p className="mt-1 text-sm text-muted">
                      {experts.data.experts.length > 0
                        ? "Below is what little evidence there is. Treat it as a lead, not a recommendation."
                        : "Try a more specific technology or project, or ask in chat to search documents instead."}
                    </p>
                  </div>
                )}
                <div className={cn("space-y-3", experts.isPlaceholderData && "opacity-50")}>
                  {experts.data.experts.map((e) => (
                    <ExpertCard key={e.personId} expert={e} onOpenSource={setPreview} />
                  ))}
                </div>
                {experts.data.experts.length > 0 && (
                  <p className="mt-6 text-center text-xs text-muted">
                    Suggestions come from documents, tickets and discussions you can access. They're leads, not a verdict on anyone's skills.
                  </p>
                )}
              </>
            )}
          </section>
        )}
      </div>

      <Sheet open={!!preview} onOpenChange={(o) => !o && setPreview(null)} title={preview?.title ?? "Source"}>
        {preview && <PreviewPanel documentId={preview.documentId} passage={preview.passage} />}
      </Sheet>
    </div>
  );
}
