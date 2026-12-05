import type { TraceSpan } from "@/api/workspace";

/** A span placed in the waterfall: depth for indentation, in the order a reader follows the request. */
export type SpanRow = TraceSpan & { depth: number };

/**
 * Parents before children, siblings by start time. Spans whose parent wasn't kept (dropped over the
 * per-request limit) are shown at the top level rather than lost.
 */
export function spanTree(spans: TraceSpan[]): SpanRow[] {
  const ids = new Set(spans.map((s) => s.spanId));
  const children = new Map<string | null, TraceSpan[]>();
  for (const s of spans) {
    const parent = s.parentId && ids.has(s.parentId) ? s.parentId : null;
    children.set(parent, [...(children.get(parent) ?? []), s]);
  }
  const out: SpanRow[] = [];
  const walk = (parent: string | null, depth: number) => {
    const list = [...(children.get(parent) ?? [])].sort((a, b) => a.startMs - b.startMs || b.durationMs - a.durationMs);
    for (const s of list) {
      out.push({ ...s, depth });
      walk(s.spanId, depth + 1);
    }
  };
  walk(null, 0);
  return out;
}

// what a route is, for someone scanning the list
const ROUTES: [RegExp, string][] = [
  [/^\/api\/v1\/answers\/stream$/, "Ask (streaming)"],
  [/^\/api\/v1\/answers$/, "Ask"],
  [/^\/api\/v1\/agent\/tasks\/stream$/, "Agent run (streaming)"],
  [/^\/api\/v1\/agent\/tasks$/, "Agent run"],
  [/^\/api\/v1\/agent\/actions/, "Action"],
  [/^\/api\/v1\/search\/suggest$/, "Search suggestions"],
  [/^\/api\/v1\/search/, "Search"],
  [/^\/api\/v1\/documents/, "Document"],
  [/^\/api\/v1\/conversations/, "Conversations"],
  [/^\/api\/v1\/people|^\/api\/v1\/graph/, "People & graph"],
  [/^\/api\/v1\/workspace/, "Workspace admin"],
  [/^\/api\/v1\/me$/, "Profile"],
];

export function requestLabel(route: string | null | undefined, name: string): string {
  if (!route) return name;
  return ROUTES.find(([re]) => re.test(route))?.[1] ?? route;
}

export function ms(value: number | null | undefined): string {
  if (value == null) return "–";
  if (value < 1) return "<1 ms";
  if (value < 1000) return `${Math.round(value)} ms`;
  if (value < 60_000) return `${(value / 1000).toFixed(value < 10_000 ? 2 : 1)} s`;
  return `${Math.floor(value / 60_000)} min ${Math.round((value % 60_000) / 1000)} s`;
}

export function tokens(n: number): string {
  return n >= 10_000 ? `${(n / 1000).toFixed(1)}k` : n.toLocaleString();
}

/** Output speed of one model call, from its completion tokens and the time after the first token. */
export function tokensPerSecond(span: TraceSpan): number | null {
  const out = Number(span.attributes["llm.completion_tokens"]);
  const first = Number(span.attributes["llm.first_token_ms"] ?? 0);
  const generating = span.durationMs - first;
  if (!out || !Number.isFinite(out) || generating <= 0) return null;
  return out / (generating / 1000);
}

// readable step names; spans not listed keep their own
const STEPS: Record<string, string> = {
  "llm call": "LLM call",
  "model http": "Model HTTP request",
  "model http stream": "Model HTTP stream",
  "embed query": "Embed the question",
  "search evidence": "Find passages",
  "permission checks": "Permission checks",
  "source permission check": "Ask the source for permissions",
  "graph context": "Knowledge graph context",
  "expert finder": "Find experts",
  retrieve: "Retrieve evidence",
  answer: "Answer",
  summary: "Summary",
  "computed answer": "Computed answer (no model)",
  "agent run": "Agent run",
  plan: "Plan",
  count: "Count",
  search: "Search",
  "jira create issue": "Create Jira issue",
  "directory import": "Directory import",
};

export function stepLabel(name: string): string {
  if (name.startsWith("tool ")) return `Tool: ${name.slice(5)}`;
  if (name.startsWith("http ")) {
    const [method, ...path] = name.slice(5).split(" ");
    return `${method.toUpperCase()} ${path.join(" ")}`.trim();
  }
  return STEPS[name] ?? name;
}
