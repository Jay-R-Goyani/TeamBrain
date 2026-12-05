import { describe, expect, it } from "vitest";
import type { TraceSpan } from "@/api/workspace";
import { ms, requestLabel, spanTree, stepLabel, tokensPerSecond } from "./traces";

const span = (spanId: string, parentId: string | null, startMs: number, durationMs = 1, attributes = {}): TraceSpan => ({
  spanId,
  parentId,
  name: spanId,
  startMs,
  durationMs,
  error: false,
  attributes,
});

describe("spanTree", () => {
  it("puts children under their parent, in start order, with depth", () => {
    const rows = spanTree([span("llm", "answer", 50), span("root", null, 0, 100), span("answer", "root", 5), span("search", "answer", 6)]);
    expect(rows.map((r) => [r.spanId, r.depth])).toEqual([
      ["root", 0],
      ["answer", 1],
      ["search", 2],
      ["llm", 2],
    ]);
  });

  it("keeps a span whose parent was dropped, at the top level", () => {
    const rows = spanTree([span("root", null, 0), span("orphan", "missing", 3)]);
    expect(rows.map((r) => [r.spanId, r.depth])).toEqual([
      ["root", 0],
      ["orphan", 0],
    ]);
  });
});

describe("labels and numbers", () => {
  it("names routes and steps", () => {
    expect(requestLabel("/api/v1/answers/stream", "x")).toBe("Ask (streaming)");
    expect(requestLabel("/api/v1/agent/tasks/stream", "x")).toBe("Agent run (streaming)");
    expect(requestLabel("/api/v1/other", "x")).toBe("/api/v1/other");
    expect(requestLabel(null, "http post")).toBe("http post");
    expect(stepLabel("llm call")).toBe("LLM call");
    expect(stepLabel("tool search_documents")).toBe("Tool: search_documents");
    expect(stepLabel("http post /api/v1/answers")).toBe("POST /api/v1/answers");
  });

  it("formats durations", () => {
    expect(ms(0.4)).toBe("<1 ms");
    expect(ms(250)).toBe("250 ms");
    expect(ms(1234)).toBe("1.23 s");
    expect(ms(18_400)).toBe("18.4 s");
    expect(ms(null)).toBe("–");
  });

  it("measures output speed after the first token", () => {
    expect(tokensPerSecond(span("llm", null, 0, 3000, { "llm.completion_tokens": 100, "llm.first_token_ms": 1000 }))).toBe(50);
    expect(tokensPerSecond(span("llm", null, 0, 3000, {}))).toBeNull();
  });
});
