import { Check, Copy, RotateCcw, ThumbsDown, ThumbsUp } from "lucide-react";
import { useState, type ReactNode } from "react";
import { Link } from "react-router";
import { useAnswerFeedback } from "@/api/hooks";
import type { Answer, Citation } from "@/api/schemas";
import { Markdown } from "@/components/Markdown";
import { ExpertCard, type SourceRef } from "@/components/people/ExpertCard";
import { ErrorState } from "@/components/States";
import { cn } from "@/lib/utils";
import { Logo } from "./Logo";
import { SourceChips } from "./SourceChips";

export type Turn = { question: string; answer?: Answer; draft: string; stage?: string; error?: unknown; stopped?: boolean };

const STAGES: Record<string, string> = {
  retrieving: "Searching your company's sources…",
  generating: "Writing an answer from what it found…",
};

export function UserMessage({ text }: { text: string }) {
  return (
    <div className="flex justify-end">
      <div className="max-w-[85%] whitespace-pre-wrap rounded-3xl bg-surface-2 px-5 py-2.5 text-base leading-7">{text}</div>
    </div>
  );
}

export function AssistantMessage({ turn, onCite, onOpenSource, onRetry, last }: {
  turn: Turn;
  onCite: (c: Citation) => void;
  onOpenSource: (s: SourceRef) => void;
  onRetry: () => void;
  last: boolean;
}) {
  const a = turn.answer;
  return (
    <div className="flex gap-4">
      <Logo className="mt-1 size-7 shrink-0" />
      <div className="min-w-0 flex-1 space-y-4">
        {turn.stage && (
          <>
            <p role="status" className="flex items-center gap-2 text-sm text-muted">
              <span className="size-2 animate-pulse rounded-full bg-accent" aria-hidden />
              {STAGES[turn.stage] ?? "Working…"}
            </p>
            {turn.draft && (
              <div className="caret">
                <Markdown text={turn.draft} />
              </div>
            )}
          </>
        )}
        {turn.stopped && (
          <>
            {turn.draft && <Markdown text={turn.draft} />}
            <p className="text-sm text-muted">
              Stopped.{" "}
              <button onClick={onRetry} className="underline underline-offset-2 hover:text-content">
                Ask again
              </button>
            </p>
          </>
        )}
        {turn.error !== undefined && <ErrorState error={turn.error} onRetry={onRetry} />}
        {a?.status === "ANSWERED" && (
          <>
            <Markdown text={a.text} citations={a.citations} onCite={onCite} />
            {a.experts.length > 0 && (
              <section aria-label="People who may help" className="space-y-3">
                <h3 className="text-sm font-semibold">People who may help</h3>
                {a.experts.map((e) => (
                  <ExpertCard key={e.personId} expert={e} onOpenSource={onOpenSource} />
                ))}
              </section>
            )}
            <SourceChips citations={a.citations} onOpen={onCite} />
            <Actions answer={a} onRetry={onRetry} last={last} />
          </>
        )}
        {a?.status === "INSUFFICIENT_EVIDENCE" && (
          <>
            <div className="rounded-2xl border border-border bg-surface-2 px-5 py-4">
              <p className="text-base">{a.text}</p>
              <p className="mt-2 text-sm text-muted">
                TeamBrain only answers from your company's sources that you can access. Try naming the project, team or
                document, or{" "}
                <Link to={`/search?q=${encodeURIComponent(turn.question)}`} className="text-accent underline underline-offset-2">
                  search for it
                </Link>
                .
              </p>
            </div>
            <Actions answer={a} onRetry={onRetry} last={last} />
          </>
        )}
        {a?.status === "ERROR" && (
          <div role="alert" className="rounded-2xl border border-border bg-warn-soft px-5 py-4">
            <p>{a.text}</p>
            <button onClick={onRetry} className="mt-3 inline-flex items-center gap-1.5 text-sm font-medium underline underline-offset-2">
              <RotateCcw className="size-4" /> Try again
            </button>
          </div>
        )}
      </div>
    </div>
  );
}

function Actions({ answer, onRetry, last }: { answer: Answer; onRetry: () => void; last: boolean }) {
  const feedback = useAnswerFeedback();
  const [copied, setCopied] = useState(false);
  const [askingWhy, setAskingWhy] = useState(false);
  const rated = feedback.variables?.rating;

  const copy = async () => {
    // the copied text keeps the [n] markers; the titles follow so they still mean something
    const sources = answer.citations.map((c) => `[${c.n}] ${c.title ?? "Untitled"}`).join("\n");
    await navigator.clipboard.writeText(sources ? `${answer.text}\n\n${sources}` : answer.text);
    setCopied(true);
    setTimeout(() => setCopied(false), 1500);
  };

  return (
    <div className="space-y-2">
      <div className="-ml-2 flex items-center gap-0.5 text-muted">
        <IconButton label={copied ? "Copied" : "Copy answer"} onClick={copy}>
          {copied ? <Check /> : <Copy />}
        </IconButton>
        <IconButton
          label="Good answer"
          pressed={rated === "helpful"}
          disabled={feedback.isSuccess}
          onClick={() => feedback.mutate({ messageId: answer.messageId, rating: "helpful" })}
        >
          <ThumbsUp />
        </IconButton>
        <IconButton label="Bad answer" pressed={rated === "not_helpful" || askingWhy} disabled={feedback.isSuccess} onClick={() => setAskingWhy(true)}>
          <ThumbsDown />
        </IconButton>
        {last && (
          <IconButton label="Ask again" onClick={onRetry}>
            <RotateCcw />
          </IconButton>
        )}
        {feedback.isSuccess && <span className="ml-2 text-xs">Thanks for the feedback.</span>}
        {feedback.isError && (
          <span role="alert" className="ml-2 text-xs text-danger">
            Feedback wasn't saved. Try again.
          </span>
        )}
      </div>
      {askingWhy && !feedback.isSuccess && (
        <div className="flex flex-wrap items-center gap-2 text-sm">
          <span className="text-muted">What was wrong?</span>
          {[
            ["incorrect", "Incorrect"],
            ["incomplete", "Incomplete"],
            ["wrong_sources", "Wrong sources"],
            ["outdated", "Outdated"],
          ].map(([reason, label]) => (
            <button
              key={reason}
              onClick={() => feedback.mutate({ messageId: answer.messageId, rating: "not_helpful", reason })}
              className="rounded-full border border-border px-3 py-1 hover:bg-surface-2"
            >
              {label}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

function IconButton({ label, onClick, children, pressed, disabled }: {
  label: string;
  onClick: () => void;
  children: ReactNode;
  pressed?: boolean;
  disabled?: boolean;
}) {
  return (
    <button
      onClick={onClick}
      disabled={disabled}
      aria-label={label}
      aria-pressed={pressed}
      title={label}
      className={cn("rounded-lg p-2 hover:bg-surface-2 hover:text-content disabled:pointer-events-none [&_svg]:size-4", pressed && "text-content")}
    >
      {children}
    </button>
  );
}
