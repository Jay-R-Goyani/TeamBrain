import { z } from "zod";

// Runtime checks on what the API returns: a contract drift shows up as a clear error, not as a
// half-rendered page. Types come from these schemas (the generated schema.d.ts covers requests).

export const Me = z.object({
  tenant: z.string(),
  email: z.string(),
  displayName: z.string(),
  workspaceName: z.string().default(""),
  // the workspace holds generated sample data, not a real company's
  demo: z.boolean().default(false),
  admin: z.boolean().default(false),
});
export type Me = z.infer<typeof Me>;

export const Segment = z.object({ text: z.string(), match: z.boolean() });
export type Segment = z.infer<typeof Segment>;

export const SearchResult = z.object({
  documentId: z.string(),
  title: z.string().nullable(),
  source: z.string(),
  docType: z.string().nullable(),
  url: z.string().nullable(),
  author: z.string().nullable(),
  updatedAt: z.string().nullable(),
  section: z.string().nullable(),
  passage: z.number(),
  snippet: z.array(Segment),
  matchedBy: z.string(),
  score: z.number(),
});
export type SearchResult = z.infer<typeof SearchResult>;

export const SearchResponse = z.object({
  query: z.string(),
  results: z.array(SearchResult),
  page: z.number(),
  pageSize: z.number(),
  hasMore: z.boolean(),
  nextOffset: z.number(),
  mode: z.string(),
  reranker: z.string(),
  tookMs: z.number(),
});
export type SearchResponse = z.infer<typeof SearchResponse>;

export const Suggestions = z.object({ suggestions: z.array(z.string()) });

export const Facets = z.object({ sources: z.array(z.string()), docTypes: z.array(z.string()), authors: z.array(z.string()) });
export type Facets = z.infer<typeof Facets>;

export const PreviewPassage = z.object({
  passage: z.number(),
  section: z.string().nullable(),
  text: z.string(),
  highlight: z.array(Segment),
});
export const Preview = z.object({
  documentId: z.string(),
  title: z.string().nullable(),
  source: z.string(),
  docType: z.string().nullable(),
  url: z.string().nullable(),
  author: z.string().nullable(),
  updatedAt: z.string().nullable(),
  passages: z.array(PreviewPassage),
  focus: z.number().nullable(),
});
export type Preview = z.infer<typeof Preview>;

export const Citation = z.object({
  n: z.number(),
  documentId: z.string(),
  passage: z.number(),
  title: z.string().nullable(),
  url: z.string().nullable(),
  source: z.string(),
  section: z.string().nullable(),
  snippet: z.string(),
  docType: z.string().nullish(),
  updatedAt: z.string().nullish(),
});
export type Citation = z.infer<typeof Citation>;

export const AnswerStatus = z.enum(["ANSWERED", "INSUFFICIENT_EVIDENCE", "ERROR"]);
export const EntityRef = z.object({ id: z.string(), type: z.string(), name: z.string(), detail: z.string().nullish() });
export type EntityRef = z.infer<typeof EntityRef>;

export const Strength = z.enum(["strong", "good", "limited"]).catch("limited");
export type Strength = z.infer<typeof Strength>;

// why someone is suggested: one piece of evidence, pointing at the document it came from
export const Reason = z.object({
  text: z.string(),
  kind: z.string(),
  documentId: z.string().nullish(),
  title: z.string().nullish(),
  source: z.string().nullish(),
  docType: z.string().nullish(),
  passage: z.number().nullish(),
  updatedAt: z.string().nullish(),
});
export type Reason = z.infer<typeof Reason>;

export const Expert = z.object({
  personId: z.string(),
  name: z.string(),
  title: z.string().nullish(),
  team: z.string().nullish(),
  email: z.string().nullish(),
  strength: Strength,
  score: z.number(),
  reasons: z.array(Reason),
  related: z.array(EntityRef).default([]),
});
export type Expert = z.infer<typeof Expert>;

export const Answer = z.object({
  conversationId: z.string(),
  messageId: z.string(),
  status: AnswerStatus,
  text: z.string(),
  citations: z.array(Citation),
  model: z.string(),
  latencyMs: z.number(),
  // people suggested for a "who knows…" question
  experts: z.array(Expert).default([]),
});
export type Answer = z.infer<typeof Answer>;

export const Message = z.object({
  id: z.string(),
  role: z.enum(["user", "assistant"]),
  content: z.string(),
  status: z.string().nullable(),
  citations: z.array(Citation),
  model: z.string().nullable(),
  latencyMs: z.number().nullable(),
  createdAt: z.string(),
  experts: z.array(Expert).default([]),
});
export type Message = z.infer<typeof Message>;

export const ConversationSummary = z.object({ id: z.string(), title: z.string(), createdAt: z.string(), updatedAt: z.string() });
export type ConversationSummary = z.infer<typeof ConversationSummary>;

export const Conversation = ConversationSummary.extend({ messages: z.array(Message) });
export type Conversation = z.infer<typeof Conversation>;

export const Ack = z.object({ status: z.string() });
