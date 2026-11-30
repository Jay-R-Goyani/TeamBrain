import { useQueryClient } from "@tanstack/react-query";
import { useEffect, useRef, useState } from "react";
import { Link, useLocation, useNavigate, useParams, useSearchParams } from "react-router";
import { type Action, Activity, AgentAnswer as AgentAnswerSchema, type AgentRequest, cancelTask, useConversationActions } from "@/api/agent";
import { ApiError, stream } from "@/api/client";
import { useConversation, useMe } from "@/api/hooks";
import type { Answer, Citation, Message } from "@/api/schemas";
import { useAuth } from "@/auth/context";
import { AssistantMessage, UserMessage, type Turn } from "@/components/chat/AssistantMessage";
import { STAGES } from "@/components/chat/stages";
import { Composer } from "@/components/chat/Composer";
import type { SourceRef } from "@/components/people/ExpertCard";
import { PreviewPanel } from "@/components/PreviewPanel";
import { EmptyState, ErrorState } from "@/components/States";
import { Sheet } from "@/components/ui/sheet";
import { isNearBottom } from "@/lib/scroll";
import { UUID_RE } from "@/lib/utils";

type Ask = AgentRequest;
const status = (s: string) => Activity.shape.status.parse(s);

// Questions about the kinds of things companies keep in their tools; they don't promise an answer
const SUGGESTIONS = [
  "What are our current product priorities?",
  "Who can help me debug Kafka consumer lag?",
  "Investigate why the reporting pipeline is delayed and who can help",
  "What is our leave policy?",
];

export function ChatPage() {
  const { conversationId } = useParams();
  const location = useLocation();
  const id = conversationId && UUID_RE.test(conversationId) ? conversationId : undefined;
  // Every visit to the home screen is a fresh chat (location.key is new each time). A chat started
  // there keeps its component when its URL becomes /c/<id>, so the answer on screen isn't re-mounted.
  const key = (location.state as { started?: string } | null)?.started ?? id ?? location.key;
  return <Conversation key={key} instance={key} conversationId={id} />;
}

function Conversation({ conversationId, instance }: { conversationId?: string; instance: string }) {
  const [params, setParams] = useSearchParams();
  const navigate = useNavigate();
  const { user } = useAuth();
  const sub = user?.profile.sub ?? "";
  const me = useMe(!!user);
  const qc = useQueryClient();
  const history = useConversation(conversationId, sub);
  // proposals made in this chat (the agent's), with their live status
  const actions = useConversationActions(conversationId, sub);
  const [turns, setTurns] = useState<Turn[]>([]);
  const [input, setInput] = useState("");
  const [busy, setBusy] = useState(false);
  const [preview, setPreview] = useState<SourceRef | null>(null);
  const cite = (c: Citation) => setPreview({ documentId: c.documentId, passage: c.passage, title: c.title ?? "Source" });
  const abort = useRef<AbortController | null>(null);
  // the run in progress, so Stop can tell the server too (not just drop the connection)
  const task = useRef<string | undefined>(undefined);
  const bottom = useRef<HTMLDivElement>(null);
  // follow new text only while the reader is at the end; scrolling up to read stops that
  const following = useRef(true);
  const started = useRef(false);
  const mounted = useRef(false);
  // the id of a chat created here, before the URL (and the prop) catch up
  const created = useRef<string | undefined>(undefined);

  useEffect(() => {
    if (following.current) bottom.current?.scrollIntoView({ block: "end" });
  }, [turns, history.data]);

  // Leaving the chat stops the answer being written (the server stops generating it too). The abort
  // waits a tick: React's development double-mount runs this cleanup and remounts straight away,
  // and that must not cancel a question asked on arrival (?q=).
  useEffect(() => {
    mounted.current = true;
    return () => {
      mounted.current = false;
      setTimeout(() => {
        if (!mounted.current) abort.current?.abort();
      }, 0);
    };
  }, []);

  const ask = async (question: string) => {
    const text = question.trim();
    if (!text || busy) return;
    setInput("");
    setBusy(true);
    // asking something means wanting to see the answer
    following.current = true;
    const index = turns.length;
    setTurns((t) => [...t, { question: text, draft: "", stage: "retrieving", activities: [] }]);
    const patch = (p: Partial<Turn>) => setTurns((t) => t.map((x, i) => (i === index ? { ...x, ...p } : x)));
    abort.current = new AbortController();
    task.current = undefined;
    try {
      await stream(
        "/api/v1/agent/tasks/stream",
        { request: text, conversationId: conversationId ?? created.current } satisfies Ask,
        (e) => {
          if (e.type === "task") task.current = e.taskId;
          else if (e.type === "activity") {
            // one line per step: a later status for the same line replaces it
            setTurns((t) =>
              t.map((x, i) => {
                if (i !== index) return x;
                const list = [...(x.activities ?? [])];
                const at = list.findIndex((a) => a.text === e.text);
                if (at >= 0) list[at] = { text: e.text, status: status(e.status) };
                else list.push({ text: e.text, status: status(e.status) });
                return { ...x, activities: list, stage: e.text === "Writing the answer" && e.status === "running" ? "generating" : x.stage };
              }),
            );
          } else if (e.type === "stage") patch({ stage: e.stage });
          else if (e.type === "delta") setTurns((t) => t.map((x, i) => (i === index ? { ...x, draft: x.draft + e.text } : x)));
          else if (e.type === "answer") {
            const answer = AgentAnswerSchema.parse(e.data);
            patch({ answer, stage: undefined, draft: "" });
            qc.invalidateQueries({ queryKey: [sub, "conversations"] });
            qc.invalidateQueries({ queryKey: [sub, "actions"] });
            if (!conversationId && !created.current) {
              created.current = answer.conversationId;
              navigate(`/c/${answer.conversationId}`, { replace: true, state: { started: instance } });
            }
          } else if (e.type === "cancelled") patch({ stage: undefined, stopped: true });
          else if (e.type === "error") patch({ error: new ApiError(e.status, e.detail), stage: undefined });
        },
        abort.current.signal,
      );
      if (abort.current.signal.aborted) patch({ stage: undefined, stopped: true });
    } catch (e) {
      patch({ error: e, stage: undefined });
    } finally {
      setBusy(false);
      task.current = undefined;
      // however it ended, a chat the server created (or retitled) shows up in the history
      qc.invalidateQueries({ queryKey: [sub, "conversations"] });
    }
  };

  const stop = () => {
    const id = task.current;
    // tell the server first (it stops between steps), then drop the stream
    if (id) cancelTask(id).catch(() => undefined);
    abort.current?.abort();
  };

  // arriving with ?q= (from search, or a link): ask straight away
  useEffect(() => {
    const q = params.get("q");
    if (q && !started.current) {
      started.current = true;
      setParams({}, { replace: true });
      ask(q);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  // what's stored plus what was asked here; a local turn goes once the server's copy arrives
  const stored = conversationId && history.data ? pair(history.data.messages, actions.data ?? []) : [];
  const storedIds = new Set(stored.map((t) => t.answer?.messageId));
  const shown = [...stored, ...turns.filter((t) => !t.answer || !storedIds.has(t.answer.messageId))];
  const workspace = me.data?.workspaceName || "your company";
  const loading = !!conversationId && history.isPending && turns.length === 0;
  const announcement = announce(turns.at(-1));

  if (history.error && turns.length === 0) {
    if (history.error instanceof ApiError && history.error.status === 404) {
      return (
        <EmptyState title="This chat isn't available">
          It may have been deleted, or it belongs to someone else. <Link to="/" className="text-accent underline underline-offset-2">Start a new chat</Link>
        </EmptyState>
      );
    }
    return <ErrorState error={history.error} />;
  }

  return (
    <>
      {/* the one live region: step changes and "Answer ready", not every word as it streams */}
      <p className="sr-only" role="status" aria-live="polite">
        {announcement}
      </p>
      {shown.length === 0 && !loading ? (
        <div className="flex flex-1 flex-col items-center justify-center px-4 pb-[12vh]">
          <h1 className="mb-8 text-center text-[28px] font-semibold tracking-tight">What would you like to know about {workspace}?</h1>
          <div className="w-full max-w-3xl">
            <Composer value={input} onChange={setInput} onSend={ask} busy={busy} placeholder={`Ask anything about ${workspace}…`} autoFocus />
            <ul className="mt-4 flex flex-wrap justify-center gap-2" aria-label="Suggested questions">
              {SUGGESTIONS.map((s) => (
                <li key={s}>
                  <button onClick={() => ask(s)} className="rounded-full border border-border px-4 py-2 text-sm text-muted transition-colors hover:bg-surface-2 hover:text-content">
                    {s}
                  </button>
                </li>
              ))}
            </ul>
            <p className="mt-6 text-center text-xs text-muted">
              Answers come only from {workspace}'s connected sources that you're allowed to see, with links to each source.
            </p>
          </div>
        </div>
      ) : (
        <>
          <div
            className="flex-1 overflow-y-auto"
            aria-busy={busy}
            onScroll={(e) => {
              following.current = isNearBottom(e.currentTarget);
            }}
          >
            <div className="mx-auto w-full max-w-3xl space-y-8 px-4 pb-8 pt-4">
              {/* for the heading outline only; the question text itself appears once, in the transcript */}
              <h1 className="sr-only">Conversation with TeamBrain</h1>
              {loading && <p className="text-sm text-muted">Loading the conversation…</p>}
              {actions.isError && (
                <p role="alert" className="rounded-xl bg-warn-soft px-4 py-3 text-sm text-warn">
                  The actions proposed in this chat couldn't be loaded.{" "}
                  <button onClick={() => actions.refetch()} className="font-medium underline underline-offset-2">
                    Try again
                  </button>
                </p>
              )}
              {shown.map((t, i) => (
                <article key={t.answer?.messageId ?? `local-${i}`} className="space-y-6">
                  <UserMessage text={t.question} />
                  <AssistantMessage
                    turn={t}
                    onCite={cite}
                    onOpenSource={setPreview}
                    onRetry={() => ask(t.question)}
                    last={i === shown.length - 1 && !busy}
                  />
                </article>
              ))}
              <div ref={bottom} />
            </div>
          </div>
          <div className="mx-auto w-full max-w-3xl px-4 pb-3">
            <Composer
              value={input}
              onChange={setInput}
              onSend={ask}
              onStop={stop}
              busy={busy}
              placeholder="Ask a follow-up…"
              autoFocus
            />
            <p className="mt-2 text-center text-xs text-muted">TeamBrain can be wrong. Check the sources for anything important.</p>
          </div>
        </>
      )}

      <Sheet open={!!preview} onOpenChange={(o) => !o && setPreview(null)} title={preview?.title ?? "Source"}>
        {preview && <PreviewPanel documentId={preview.documentId} passage={preview.passage} />}
      </Sheet>
    </>
  );
}

/** What a screen reader hears about the latest turn: the current step, then the outcome. */
function announce(t: Turn | undefined): string {
  if (!t) return "";
  if (t.stage) {
    const running = t.activities?.findLast((a) => a.status === "running");
    return running?.text ?? STAGES[t.stage] ?? "Working…";
  }
  if (t.answer) return "Answer ready";
  if (t.stopped) return "Stopped";
  if (t.error !== undefined) return "The answer couldn't be finished";
  return "";
}

function pair(messages: Message[], actions: Action[]): Turn[] {
  const out: Turn[] = [];
  for (const m of messages) {
    if (m.role === "user") out.push({ question: m.content, draft: "" });
    else if (out.length) {
      out[out.length - 1].answer = {
        conversationId: "",
        messageId: m.id,
        status: (m.status?.toUpperCase() ?? "ANSWERED") as Answer["status"],
        text: m.content,
        citations: m.citations,
        model: m.model ?? "",
        latencyMs: m.latencyMs ?? 0,
        experts: m.experts,
        actions: actions.filter((a) => a.messageId === m.id),
      };
    }
  }
  return out;
}
