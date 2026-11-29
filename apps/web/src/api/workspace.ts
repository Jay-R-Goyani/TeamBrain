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

// while anything is syncing, keep the list fresh so progress shows without reloading
export const useConnectors = () =>
  useQuery({
    queryKey: [...KEY, "connectors"],
    queryFn: () => api("/api/v1/workspace/connectors", Connector.array()),
    refetchInterval: (q) => (q.state.data?.some((c) => c.status === "syncing") ? 3000 : false),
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
  useWorkspaceMutation((id: string) =>
    api(`/api/v1/workspace/connectors/${encodeURIComponent(id)}/sync`, Ack.partial().optional(), { method: "POST" }),
  );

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
