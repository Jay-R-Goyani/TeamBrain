import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { z } from "zod";
import { api } from "./client";
import { Answer } from "./schemas";

// The agent: bounded runs that gather evidence as the signed-in user and may propose actions.
// Nothing is executed until the person approves exactly the payload they see (its hash travels
// with the approval), so a payload edited since makes the approval miss.

export const Activity = z.object({ text: z.string(), status: z.enum(["running", "done", "failed", "skipped"]).catch("done") });
export type Activity = z.infer<typeof Activity>;

export const ActionStatus = z
  .enum(["awaiting_approval", "approved", "executing", "completed", "rejected", "cancelled", "failed", "expired"])
  .catch("failed");
export type ActionStatus = z.infer<typeof ActionStatus>;

export const EvidenceRef = z.object({ documentId: z.string(), title: z.string().nullish() });

export const Action = z.object({
  id: z.string(),
  taskId: z.string(),
  conversationId: z.string().nullish(),
  messageId: z.string().nullish(),
  type: z.string(),
  label: z.string(),
  targetSystem: z.string(),
  risk: z.enum(["low", "medium", "high"]).catch("medium"),
  title: z.string(),
  reason: z.string(),
  impact: z.string().nullish(),
  payload: z.record(z.string(), z.unknown()),
  payloadHash: z.string(),
  evidence: z.array(EvidenceRef).default([]),
  status: ActionStatus,
  approvedBy: z.string().nullish(),
  approvedAt: z.string().nullish(),
  executedAt: z.string().nullish(),
  executionMode: z.string().nullish(),
  result: z.record(z.string(), z.unknown()).nullish(),
  error: z.string().nullish(),
  expiresAt: z.string(),
  createdAt: z.string(),
  updatedAt: z.string(),
  canDecide: z.boolean().default(false),
});
export type Action = z.infer<typeof Action>;

/** Body of POST /api/v1/agent/tasks(/stream). */
export type AgentRequest = { request: string; conversationId?: string };

/** What the agent stream ends with: the answer, the run it came from and any proposals. */
export const AgentAnswer = Answer.extend({
  taskId: z.string(),
  activities: z.array(Activity).default([]),
  actions: z.array(Action).default([]),
});
export type AgentAnswer = z.infer<typeof AgentAnswer>;

export const Step = z.object({
  ordinal: z.number(),
  tool: z.string(),
  activity: z.string(),
  status: z.string(),
  summary: z.record(z.string(), z.unknown()).default({}),
  durationMs: z.number().nullish(),
  error: z.string().nullish(),
});

export const Task = z.object({
  id: z.string(),
  status: z.string(),
  intent: z.string(),
  request: z.string(),
  activities: z.array(Activity).default([]),
  toolCalls: z.number(),
  conversationId: z.string().nullish(),
  messageId: z.string().nullish(),
  startedAt: z.string(),
  finishedAt: z.string().nullish(),
  error: z.string().nullish(),
  steps: z.array(Step).default([]),
  actions: z.array(Action).default([]),
});
export type Task = z.infer<typeof Task>;

// Actions are permission-checked and change state server-side: never served from cache.
export const useConversationActions = (conversationId: string | undefined, user: string) =>
  useQuery({
    queryKey: [user, "actions", conversationId],
    queryFn: () => api(`/api/v1/agent/actions?conversationId=${encodeURIComponent(conversationId!)}`, Action.array()),
    enabled: !!conversationId,
    staleTime: 0,
    gcTime: 0,
  });

function useActionMutation<V>(fn: (v: V) => Promise<Action>, user: string) {
  const qc = useQueryClient();
  return useMutation({ mutationFn: fn, onSettled: () => qc.invalidateQueries({ queryKey: [user, "actions"] }) });
}

export const useApprove = (user: string) =>
  useActionMutation(
    (v: { id: string; payloadHash: string }) =>
      api(`/api/v1/agent/actions/${encodeURIComponent(v.id)}/approve`, Action, {
        method: "POST",
        body: JSON.stringify({ payloadHash: v.payloadHash }),
      }),
    user,
  );

export const useReject = (user: string) =>
  useActionMutation(
    (v: { id: string; reason?: string }) =>
      api(`/api/v1/agent/actions/${encodeURIComponent(v.id)}/reject`, Action, {
        method: "POST",
        body: JSON.stringify({ reason: v.reason }),
      }),
    user,
  );

export const useCancelAction = (user: string) =>
  useActionMutation((id: string) => api(`/api/v1/agent/actions/${encodeURIComponent(id)}/cancel`, Action, { method: "POST" }), user);

export const useEditPayload = (user: string) =>
  useActionMutation(
    (v: { id: string; payload: Record<string, unknown> }) =>
      api(`/api/v1/agent/actions/${encodeURIComponent(v.id)}/payload`, Action, {
        method: "PUT",
        body: JSON.stringify({ payload: v.payload }),
      }),
    user,
  );

export const cancelTask = (taskId: string) =>
  api(`/api/v1/agent/tasks/${encodeURIComponent(taskId)}/cancel`, z.object({ status: z.string() }).optional(), { method: "POST" });
