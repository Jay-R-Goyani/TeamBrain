import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { api } from "./client";
import * as S from "./schemas";
import type { components } from "./schema";

// request bodies come from the API contract (docs/api/openapi.json); responses are checked by the zod schemas
type AnswerFeedback = components["schemas"]["AnswerFeedback"];
type SearchFeedback = components["schemas"]["SearchFeedback"];

export type SearchParams = {
  q: string;
  page: number;
  offset?: number;
  source: string[];
  type: string[];
  author?: string;
  updatedAfter?: string;
};

function searchQuery(p: SearchParams) {
  const qs = new URLSearchParams({ q: p.q, page: String(p.page), size: "10" });
  if (p.offset !== undefined) qs.set("offset", String(p.offset));
  p.source.forEach((s) => qs.append("source", s));
  p.type.forEach((t) => qs.append("type", t));
  if (p.author) qs.set("author", p.author);
  if (p.updatedAfter) qs.set("updatedAfter", p.updatedAfter);
  return qs.toString();
}

// Every key starts with the signed-in user's subject, so cached results never cross users.
export const useMe = (enabled: boolean) =>
  useQuery({ queryKey: ["me"], queryFn: () => api("/api/v1/me", S.Me), enabled, retry: false, staleTime: 5 * 60_000 });

export const useSearch = (p: SearchParams, user: string) =>
  useQuery({
    queryKey: [user, "search", p],
    queryFn: () => api(`/api/v1/search?${searchQuery(p)}`, S.SearchResponse),
    enabled: p.q.trim().length > 0,
    placeholderData: keepPreviousData,
  });

export const useSuggestions = (q: string, user: string) =>
  useQuery({
    queryKey: [user, "suggest", q],
    queryFn: () => api(`/api/v1/search/suggest?q=${encodeURIComponent(q)}`, S.Suggestions),
    enabled: q.trim().length >= 2,
    staleTime: 30_000,
  });

export const useFacets = (user: string) =>
  useQuery({ queryKey: [user, "facets"], queryFn: () => api("/api/v1/search/filters", S.Facets), staleTime: 60_000 });

// previews are permission-checked on every request: never cached
export const usePreview = (id: string | null, user: string, passage?: number, q?: string) =>
  useQuery({
    queryKey: [user, "preview", id, passage, q],
    queryFn: () => {
      const qs = new URLSearchParams();
      if (passage !== undefined) qs.set("passage", String(passage));
      if (q) qs.set("q", q);
      return api(`/api/v1/documents/${encodeURIComponent(id!)}?${qs}`, S.Preview);
    },
    enabled: !!id,
    gcTime: 0,
    staleTime: 0,
    retry: false,
  });

// the server's maximum; older chats beyond it stay reachable by link
export const useConversations = (user: string) =>
  useQuery({ queryKey: [user, "conversations"], queryFn: () => api("/api/v1/conversations?limit=100", S.ConversationSummary.array()) });

export const useConversation = (id: string | undefined, user: string) =>
  useQuery({
    queryKey: [user, "conversation", id],
    queryFn: () => api(`/api/v1/conversations/${encodeURIComponent(id!)}`, S.Conversation),
    enabled: !!id,
    retry: false,
  });

export const useDeleteConversation = (user: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (id: string) => api(`/api/v1/conversations/${encodeURIComponent(id)}`, S.Ack.optional(), { method: "DELETE" }),
    onSuccess: () => qc.invalidateQueries({ queryKey: [user, "conversations"] }),
  });
};

export const useRenameConversation = (user: string) => {
  const qc = useQueryClient();
  return useMutation({
    mutationFn: (v: { id: string; title: string }) =>
      api(`/api/v1/conversations/${encodeURIComponent(v.id)}`, S.ConversationSummary, {
        method: "PATCH",
        body: JSON.stringify({ title: v.title }),
      }),
    onSuccess: () => qc.invalidateQueries({ queryKey: [user, "conversations"] }),
  });
};

export const useAnswerFeedback = () =>
  useMutation({
    mutationFn: (v: { messageId: string } & AnswerFeedback) =>
      api(`/api/v1/answers/${encodeURIComponent(v.messageId)}/feedback`, S.Ack, {
        method: "POST",
        body: JSON.stringify({ rating: v.rating, reason: v.reason, comment: v.comment } satisfies AnswerFeedback),
      }),
  });

export const useSearchFeedback = () =>
  useMutation({
    mutationFn: (v: SearchFeedback) =>
      api("/api/v1/search/feedback", S.Ack, { method: "POST", body: JSON.stringify(v) }),
  });
