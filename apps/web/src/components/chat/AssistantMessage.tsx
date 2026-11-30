import { Check, CircleAlert, Copy, RotateCcw, ThumbsDown, ThumbsUp } from "lucide-react";
import { useState, type ReactNode } from "react";
import { Link } from "react-router";
import type { Action, Activity } from "@/api/agent";
import { useAnswerFeedback } from "@/api/hooks";
import type { Answer, Citation } from "@/api/schemas";
import { Markdown } from "@/components/Markdown";
import { ExpertCard, type SourceRef } from "@/components/people/ExpertCard";
import { ErrorState } from "@/components/States";
import { cn } from "@/lib/utils";
import { ActionCard } from "./ActionCard";
import { Logo } from "./Logo";
import { SourceChips } from "./SourceChips";
import { STAGES } from "./stages";

/** An answer, possibly with the proposals the agent made for it. */
export type ChatAnswer = Answer & { actions?: Action[]; activities?: Activity[] };

export type Turn = {
  question: string;
  answer?: ChatAnswer;
  draft: string;
  stage?: string;
  // the agent's concise progress lines while it works ("Searching company sources")
  activities?: Activity[];
  error?: unknown;
  stopped?: boolean;
};


export function UserMessage({ text }: { text: string }) {
  return (
    <div className="flex justify-end">
      <div className="max-w-[85%] whitespace-pre-wrap break-words rounded-3xl [overflow-wrap:anywhere] bg-surface-2 px-5 py-2.5 text-base leading-7">{text}</div>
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
            <ActivityList activities={turn.activities ?? []} fallback={STAGES[turn.stage] ?? "Working…"} />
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
            <Proposals answer={a} onOpenSource={onOpenSource} />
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
            <Proposals answer={a} onOpenSource={onOpenSource} />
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

/**
 * What the agent is doing right now: one short line per step, the running one pulsing. Not a live
 * region itself: the chat announces step changes once, in its own screen-reader-only status.
 */
export function ActivityList({ activities, fallback }: { activities: Activity[]; fallback: string }) {
  if (activities.length === 0) {
    return (
      <p className="flex items-center gap-2 text-sm text-muted">
        <span className="size-2 animate-pulse rounded-full bg-accent" aria-hidden />
        {fallback}
      </p>
    );
  }
  return (
    <ol aria-label="What TeamBrain is doing" className="space-y-1 text-sm text-muted">
      {activities.map((a) => (
        <li key={a.text} className="flex items-center gap-2">
          {a.status === "running" ? (
            <span className="size-2 animate-pulse rounded-full bg-accent" aria-hidden />
          ) : a.status === "failed" ? (
            <CircleAlert className="size-3.5 text-warn" aria-hidden />
          ) : (
            <Check className={cn("size-3.5", a.status === "skipped" ? "text-muted/50" : "text-ok")} aria-hidden />
          )}
          <span className={cn(a.status === "running" && "text-content")}>{a.text}</span>
          {a.status === "failed" && <span className="text-xs">(skipped)</span>}
        </li>
      ))}
    </ol>
  );
}

/** Actions the agent proposed for this answer: each waits for the person's explicit decision. */
function Proposals({ answer, onOpenSource }: { answer: ChatAnswer; onOpenSource: (s: SourceRef) => void }) {
  if (!answer.actions || answer.actions.length === 0) return null;
  return (
    <section aria-label="Proposed actions" className="space-y-3">
      {answer.actions.map((a) => (
        <ActionCard key={a.id} action={a} onOpenSource={onOpenSource} />
      ))}
    </section>
  );
}

function Actions({ answer, onRetry, last }: { answer: Answer; onRetry: () => void; last: boolean }) {
  const feedback = useAnswerFeedback();
  const [copied, setCopied] = useState(false);
  const [copyFailed, setCopyFailed] = useState(false);
  const [askingWhy, setAskingWhy] = useState(false);
  // a rating only stays pressed while it's being sent or once it's saved; a failed one is undone
  const rated = feedback.isError ? undefined : feedback.variables?.rating;

  const copy = async () => {
    // the copied text keeps the [n] markers; the titles follow so they still mean something
    const sources = answer.citations.map((c) => `[${c.n}] ${c.title ?? "Untitled"}`).join("\n");
    try {
      await navigator.clipboard.writeText(sources ? `${answer.text}\n\n${sources}` : answer.text);
      setCopyFailed(false);
      setCopied(true);
      setTimeout(() => setCopied(false), 1500);
    } catch {
      // no permission, or not a secure context
      setCopyFailed(true);
    }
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
          disabled={feedback.isSuccess || feedback.isPending}
          onClick={() => feedback.mutate({ messageId: answer.messageId, rating: "helpful" })}
        >
          <ThumbsUp />
        </IconButton>
        <IconButton label="Bad answer" pressed={rated === "not_helpful" || askingWhy} disabled={feedback.isSuccess || feedback.isPending} onClick={() => setAskingWhy(true)}>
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
        {copyFailed && (
          <span role="alert" className="ml-2 text-xs text-danger">
            Couldn't copy. Select the text and copy it instead.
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
              disabled={feedback.isPending}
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
