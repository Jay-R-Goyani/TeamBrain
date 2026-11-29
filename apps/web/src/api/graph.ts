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

export const GraphNode = EntityRef.extend({ depth: z.number() });
export type GraphNode = z.infer<typeof GraphNode>;
export const GraphEdge = z.object({ source: z.string(), type: z.string(), target: z.string(), strength: Strength, evidenceCount: z.number() });
export type GraphEdge = z.infer<typeof GraphEdge>;
export const Neighborhood = z.object({ center: GraphNode, nodes: z.array(GraphNode), edges: z.array(GraphEdge), truncated: z.boolean() });
export type Neighborhood = z.infer<typeof Neighborhood>;

export const useEntitySearch = (q: string, type: string | undefined, user: string) =>
  useQuery({
    queryKey: [user, "entities", q, type ?? ""],
    queryFn: () => api(`/api/v1/graph/entities?q=${encodeURIComponent(q)}${type ? `&type=${encodeURIComponent(type)}` : ""}&limit=25`, EntityRef.array()),
    enabled: q.trim().length > 0,
    placeholderData: keepPreviousData,
  });

// the neighbourhood is permission-checked per request: never cached across users or revisits
export const useNeighborhood = (id: string | undefined, depth: 1 | 2, user: string) =>
  useQuery({
    queryKey: [user, "neighborhood", id, depth],
    queryFn: () => api(`/api/v1/graph/entities/${encodeURIComponent(id!)}/graph?depth=${depth}&maxNodes=${depth === 1 ? 24 : 40}`, Neighborhood),
    enabled: !!id,
    gcTime: 0,
    staleTime: 0,
    retry: false,
    placeholderData: keepPreviousData,
  });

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
