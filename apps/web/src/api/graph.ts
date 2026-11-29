import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { z } from "zod";
import { api } from "./client";
import { EntityRef, Expert, Strength } from "./schemas";

// The knowledge graph as the signed-in user may see it: every fact comes with the documents that
// support it, and the server only counts documents this user can open.

export const ExpertResult = z.object({
  query: z.string(),
  topics: z.array(EntityRef).default([]),
  experts: z.array(Expert),
  insufficient: z.boolean(),
  message: z.string().nullish(),
});
export type ExpertResult = z.infer<typeof ExpertResult>;

export const Evidence = z.object({
  kind: z.string(),
  documentId: z.string().nullish(),
  title: z.string().nullish(),
  source: z.string().nullish(),
  docType: z.string().nullish(),
  snippet: z.string().nullish(),
  passage: z.number().nullish(),
  updatedAt: z.string().nullish(),
});
export type Evidence = z.infer<typeof Evidence>;

export const Relationship = z.object({
  type: z.string(),
  direction: z.enum(["out", "in"]),
  other: EntityRef,
  strength: Strength,
  evidenceCount: z.number(),
  evidence: z.array(Evidence),
});
export type Relationship = z.infer<typeof Relationship>;

export const EntityDetail = EntityRef.extend({ relationships: z.array(Relationship) });
export type EntityDetail = z.infer<typeof EntityDetail>;

export const Related = z.object({ entity: EntityRef, reasons: z.array(z.string()), score: z.number() });

export const useExperts = (q: string, user: string) =>
  useQuery({
    queryKey: [user, "experts", q],
    queryFn: () => api(`/api/v1/experts?q=${encodeURIComponent(q)}&limit=6`, ExpertResult),
    enabled: q.trim().length > 0,
    placeholderData: keepPreviousData,
  });

// like previews, entity pages are permission-checked on every request: never served from cache
export const useEntity = (id: string | undefined, user: string) =>
  useQuery({
    queryKey: [user, "entity", id],
    queryFn: () => api(`/api/v1/graph/entities/${encodeURIComponent(id!)}`, EntityDetail),
    enabled: !!id,
    gcTime: 0,
    staleTime: 0,
    retry: false,
  });

export const useRelated = (id: string | undefined, enabled: boolean, user: string) =>
  useQuery({
    queryKey: [user, "related", id],
    queryFn: () => api(`/api/v1/graph/entities/${encodeURIComponent(id!)}/related`, Related.array()),
    enabled: !!id && enabled,
    gcTime: 0,
  });
