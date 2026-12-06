import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { z } from "zod";
import { api } from "./client";
import { Ack } from "./schemas";

// The workspace admin API: the tenant always comes from the admin's token, never from the page.

export const Overview = z.object({
  workspace: z.object({ slug: z.string(), name: z.string(), demo: z.boolean() }),
  users: z.object({ active: z.number(), disabled: z.number() }),
  groups: z.number(),
  sources: z.object({ total: z.number(), healthy: z.number(), failing: z.number(), needsAttention: z.number() }),
  documents: z.object({ indexed: z.number(), pending: z.number(), failed: z.number() }),
  chunks: z.number(),
  embeddedChunks: z.number(),
  lastSuccessfulSyncAt: z.string().nullable(),
  failedSyncsLast24h: z.number(),
  models: z.object({ embeddings: z.string().nullable(), answers: z.string().nullable() }),
});
export type Overview = z.infer<typeof Overview>;

export const Field = z.object({
  key: z.string(),
  label: z.string(),
  required: z.boolean(),
  secret: z.boolean(),
  help: z.string().nullish(),
  placeholder: z.string().nullish(),
  type: z.enum(["text", "list", "select"]).catch("text").default("text"),
  options: z.array(z.string()).nullish(),
  // the sign-in method this field belongs to (null: always shown)
  mode: z.string().nullish(),
});
export type Field = z.infer<typeof Field>;

export const Integration = z.object({
  type: z.string(),
  name: z.string(),
  description: z.string(),
  status: z.enum(["available", "coming_soon", "unavailable"]).catch("unavailable"),
  authModes: z.array(z.string()),
  fields: z.array(Field),
  docsUrl: z.string().nullish(),
});
export type Integration = z.infer<typeof Integration>;

export const ConnectorStatus = z
  .enum(["connected", "syncing", "failed", "needs_authorization", "reauthorization_required", "disabled"])
  .catch("failed");
export type ConnectorStatus = z.infer<typeof ConnectorStatus>;

export const Connector = z.object({
  id: z.string(),
  type: z.string(),
  name: z.string(),
  enabled: z.boolean(),
  status: ConnectorStatus,
  authState: z.string().nullish(),
  account: z.string().nullish(),
  lastAttemptAt: z.string().nullish(),
  lastSuccessAt: z.string().nullish(),
  lastError: z.string().nullish(),
  consecutiveFailures: z.number().default(0),
  documents: z.object({ live: z.number(), indexed: z.number(), failed: z.number() }),
  lastRun: z.record(z.string(), z.unknown()).nullish(),
  createdAt: z.string(),
});
export type Connector = z.infer<typeof Connector>;

export const Created = z.object({ connector: Connector, authorizeUrl: z.string().nullish() });

export const WorkspaceUser = z.object({
  id: z.string(),
  email: z.string(),
  displayName: z.string(),
  status: z.string(),
  groups: z.array(z.string()),
});
export type WorkspaceUser = z.infer<typeof WorkspaceUser>;

export const Group = z.object({ key: z.string(), name: z.string(), memberCount: z.number() });

const KEY = ["workspace"];

export const useOverview = () => useQuery({ queryKey: [...KEY, "overview"], queryFn: () => api("/api/v1/workspace/overview", Overview) });

export const useIntegrations = () =>
  useQuery({ queryKey: [...KEY, "integrations"], queryFn: () => api("/api/v1/workspace/integrations", Integration.array()), staleTime: 5 * 60_000 });

// After "Sync now" the run can take a moment to show as syncing; until it does (or for a minute at
// most) the list keeps checking. Keyed by connector id, shared by every view of the list.
const WATCH_MS = 60_000;
const watching = new Map<string, number>();

export function watchSync(id: string, now = Date.now()) {
  watching.set(id, now + WATCH_MS);
}

/** How often to refresh the connector list: while anything syncs, or a requested sync hasn't shown up yet. */
export function connectorsRefetchInterval(data: Connector[] | undefined, now = Date.now()): number | false {
  for (const c of data ?? []) if (c.status === "syncing") watching.delete(c.id);
  for (const [id, until] of watching) if (until <= now) watching.delete(id);
  return data?.some((c) => c.status === "syncing") || watching.size > 0 ? 3000 : false;
}

// while anything is syncing, keep the list fresh so progress shows without reloading
export const useConnectors = () =>
  useQuery({
    queryKey: [...KEY, "connectors"],
    queryFn: () => api("/api/v1/workspace/connectors", Connector.array()),
    refetchInterval: (q) => connectorsRefetchInterval(q.state.data),
  });

export const SyncRun = z.object({
  id: z.string(),
  mode: z.string().nullish(),
  trigger: z.string().nullish(),
  status: z.string(),
  startedAt: z.string().nullish(),
  finishedAt: z.string().nullish(),
  durationMs: z.number().nullish(),
  stats: z.record(z.string(), z.unknown()).nullish(),
  error: z.string().nullish(),
});
export type SyncRun = z.infer<typeof SyncRun>;

// recent syncs of one source; refreshed with the list while it syncs
export const useConnectorRuns = (id: string, enabled: boolean, syncing: boolean) =>
  useQuery({
    queryKey: [...KEY, "runs", id],
    queryFn: () => api(`/api/v1/workspace/connectors/${encodeURIComponent(id)}/runs?limit=10`, SyncRun.array()),
    enabled,
    refetchInterval: syncing ? 5000 : false,
  });

export const useUsers = (q: string) =>
  useQuery({
    queryKey: [...KEY, "users", q],
    queryFn: () => api(`/api/v1/workspace/users?q=${encodeURIComponent(q)}`, WorkspaceUser.array()),
  });

export const useGroups = () => useQuery({ queryKey: [...KEY, "groups"], queryFn: () => api("/api/v1/workspace/groups", Group.array()) });

function useWorkspaceMutation<T, R>(fn: (v: T) => Promise<R>) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: fn, onSettled: () => qc.invalidateQueries({ queryKey: KEY }) });
}

export const useConnect = () =>
  useWorkspaceMutation((v: { type: string; name?: string; config: Record<string, unknown>; secrets: Record<string, string> }) =>
    api("/api/v1/workspace/connectors", Created, { method: "POST", body: JSON.stringify(v) }),
  );

export const useSyncNow = () =>
  useWorkspaceMutation(async (id: string) => {
    const ack = await api(`/api/v1/workspace/connectors/${encodeURIComponent(id)}/sync`, Ack.partial().optional(), { method: "POST" });
    watchSync(id);
    return ack;
  });

export const useAuthorize = () =>
  useWorkspaceMutation((id: string) =>
    api(`/api/v1/workspace/connectors/${encodeURIComponent(id)}/authorize`, z.object({ url: z.string() }), { method: "POST" }),
  );

export const useSetEnabled = () =>
  useWorkspaceMutation((v: { id: string; enabled: boolean }) =>
    api(`/api/v1/workspace/connectors/${encodeURIComponent(v.id)}`, Connector, { method: "PATCH", body: JSON.stringify({ enabled: v.enabled }) }),
  );

export const useDisconnect = () =>
  useWorkspaceMutation((id: string) =>
    api(`/api/v1/workspace/connectors/${encodeURIComponent(id)}`, Ack.partial().optional(), { method: "DELETE" }),
  );

export const useSetUserStatus = () =>
  useWorkspaceMutation((v: { id: string; status: "active" | "disabled" }) =>
    api(`/api/v1/workspace/users/${encodeURIComponent(v.id)}/status`, Ack.partial().optional(), {
      method: "PUT",
      body: JSON.stringify({ status: v.status }),
    }),
  );

export const DirectoryResult = z.object({
  people: z.number(),
  created: z.number(),
  teams: z.number(),
  memberships: z.number(),
  membershipsAdded: z.number(),
  membershipsRemoved: z.number(),
  disabled: z.number(),
});
export type DirectoryResult = z.infer<typeof DirectoryResult>;

/** Uploads the company directory (CSV with email, name, title, teams); returns what changed. */
export const useImportDirectory = () =>
  useWorkspaceMutation((v: { csv: string; disableMissing: boolean }) =>
    api(`/api/v1/workspace/directory?disableMissing=${v.disableMissing}`, DirectoryResult, {
      method: "POST",
      body: v.csv,
      headers: { "Content-Type": "text/csv" },
    }),
  );

export const GraphStatus = z.object({
  entities: z.record(z.string(), z.number()),
  relationships: z.number(),
  evidence: z.number(),
  documents: z.object({ processed: z.number(), pending: z.number(), failed: z.number() }),
  lastProcessedAt: z.string().nullish(),
  extractorVersion: z.string().nullish(),
  unresolvedMentions: z.number().default(0),
  recentFailures: z
    .array(z.object({ documentId: z.string(), title: z.string().nullish(), error: z.string().nullish(), updatedAt: z.string().nullish() }))
    .default([]),
});
export type GraphStatus = z.infer<typeof GraphStatus>;

// while documents are still being processed, keep the numbers moving
export const useGraphStatus = () =>
  useQuery({
    queryKey: [...KEY, "graph"],
    queryFn: () => api("/api/v1/workspace/graph", GraphStatus),
    refetchInterval: (q) => (q.state.data && q.state.data.documents.pending > 0 ? 5000 : false),
  });

export const useReprocessGraph = () =>
  useWorkspaceMutation(() => api("/api/v1/workspace/graph/reprocess", Ack.partial().optional(), { method: "POST" }));

// what the sensitive-data scanner found: types, counts and passage numbers, never the values;
// title and url only for documents the admin can open themselves
const Severity = z.enum(["high", "medium", "low"]).catch("low");

export const SensitiveFinding = z.object({
  type: z.string(),
  category: z.string(),
  severity: Severity,
  count: z.number(),
  passages: z.array(z.number()).default([]),
  inTitle: z.boolean().default(false),
});
export type SensitiveFinding = z.infer<typeof SensitiveFinding>;

export const SensitiveData = z.object({
  scannedDocuments: z.number(),
  documentsWithFindings: z.number(),
  lastScannedAt: z.string().nullish(),
  documents: z.array(
    z.object({
      documentId: z.string(),
      readable: z.boolean(),
      title: z.string().nullish(),
      url: z.string().nullish(),
      source: z.string(),
      severity: Severity,
      scannedAt: z.string(),
      findings: z.array(SensitiveFinding),
    }),
  ),
});
export type SensitiveData = z.infer<typeof SensitiveData>;

export const useSensitiveData = () =>
  useQuery({ queryKey: [...KEY, "sensitive"], queryFn: () => api("/api/v1/workspace/sensitive-findings?limit=50", SensitiveData) });

export const AgentsStatus = z.object({
  tasksLast24h: z.record(z.string(), z.number()).default({}),
  running: z.number().default(0),
  actions: z.record(z.string(), z.number()).default({}),
  limits: z.object({ maxToolCalls: z.number(), toolTimeoutMs: z.number(), taskTimeoutMs: z.number(), actionMode: z.string() }),
});
export type AgentsStatus = z.infer<typeof AgentsStatus>;

export const useAgentsStatus = () => useQuery({ queryKey: [...KEY, "agents"], queryFn: () => api("/api/v1/workspace/agents", AgentsStatus) });

export const AuditEntry = z.object({
  id: z.number(),
  occurredAt: z.string(),
  actor: z.string(),
  actorName: z.string().nullish(),
  action: z.string(),
  subjectType: z.string().nullish(),
  subjectId: z.string().nullish(),
  details: z.record(z.string(), z.unknown()).default({}),
});
export type AuditEntry = z.infer<typeof AuditEntry>;

export const useAudit = (category: string) =>
  useQuery({
    queryKey: [...KEY, "audit", category],
    queryFn: () => api(`/api/v1/workspace/audit?category=${encodeURIComponent(category)}&limit=200`, AuditEntry.array()),
  });

// model calls and tokens over the last days; counts only, never questions or answers
export const Usage = z.object({
  since: z.string(),
  calls: z.number(),
  promptTokens: z.number(),
  completionTokens: z.number(),
  activeUsers: z.number(),
  byModel: z
    .object({
      model: z.string(),
      calls: z.number(),
      promptTokens: z.number(),
      completionTokens: z.number(),
      estimatedCalls: z.number(),
      averageLatencyMs: z.number(),
    })
    .array(),
});
export type Usage = z.infer<typeof Usage>;

export const useUsage = (days = 30) =>
  useQuery({ queryKey: [...KEY, "usage", days], queryFn: () => api(`/api/v1/workspace/usage?days=${days}`, Usage) });

// Admin → Requests: each request's steps down to every model call (timings, tokens, outcomes; never content)
export const TracedRequest = z.object({
  traceId: z.string(),
  requestId: z.string().nullish(),
  userId: z.string().nullish(),
  name: z.string(),
  method: z.string().nullish(),
  route: z.string().nullish(),
  status: z.number().nullish(),
  startedAt: z.string(),
  durationMs: z.number(),
  error: z.boolean(),
  spans: z.number(),
  llmCalls: z.number(),
  llmMs: z.number(),
  promptTokens: z.number(),
  completionTokens: z.number(),
  firstTokenMs: z.number().nullish(),
  models: z.string().array(),
});
export type TracedRequest = z.infer<typeof TracedRequest>;

export const RequestRow = z.object({ request: TracedRequest, userName: z.string().nullish() });
export type RequestRow = z.infer<typeof RequestRow>;

export const TraceSpan = z.object({
  spanId: z.string(),
  parentId: z.string().nullish(),
  name: z.string(),
  startMs: z.number(),
  durationMs: z.number(),
  error: z.boolean(),
  attributes: z.record(z.string(), z.unknown()).default({}),
});
export type TraceSpan = z.infer<typeof TraceSpan>;

export const RequestTrace = z.object({ request: TracedRequest, userName: z.string().nullish(), spans: TraceSpan.array() });
export type RequestTrace = z.infer<typeof RequestTrace>;

export const RequestStats = z.object({
  since: z.string(),
  requests: z.number(),
  failedRequests: z.number(),
  p95Ms: z.number(),
  llmCalls: z.number(),
  models: z
    .object({
      model: z.string(),
      calls: z.number(),
      failed: z.number(),
      p50Ms: z.number(),
      p95Ms: z.number(),
      firstTokenP95Ms: z.number().nullish(),
      promptTokens: z.number(),
      completionTokens: z.number(),
    })
    .array(),
});
export type RequestStats = z.infer<typeof RequestStats>;

export type RequestFilter = { llm: boolean; errors: boolean; slow: boolean; id: string };

export const useRequests = (f: RequestFilter, live: boolean) => {
  const q = new URLSearchParams({ limit: "100", llm: String(f.llm), errors: String(f.errors) });
  if (f.slow) q.set("minMs", "5000");
  if (f.id.trim()) q.set("id", f.id.trim());
  return useQuery({
    queryKey: [...KEY, "requests", f],
    queryFn: () => api(`/api/v1/workspace/requests?${q}`, RequestRow.array()),
    refetchInterval: live ? 5000 : false,
  });
};

export const useRequestStats = (hours: number, live: boolean) =>
  useQuery({
    queryKey: [...KEY, "requests", "stats", hours],
    queryFn: () => api(`/api/v1/workspace/requests/stats?hours=${hours}`, RequestStats),
    refetchInterval: live ? 15000 : false,
  });

export const useRequestTrace = (traceId: string) =>
  useQuery({
    queryKey: [...KEY, "requests", "trace", traceId],
    queryFn: () => api(`/api/v1/workspace/requests/${encodeURIComponent(traceId)}`, RequestTrace),
  });
