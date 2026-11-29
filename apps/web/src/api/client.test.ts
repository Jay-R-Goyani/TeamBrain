import { afterEach, describe, expect, it, vi } from "vitest";
import { stream, type StreamEvent } from "./client";

vi.mock("@/auth/oidc", () => ({ userManager: { getUser: async () => ({ expired: false, access_token: "tok" }) } }));

function sse(chunks: string[]) {
  const body = new ReadableStream<Uint8Array>({
    start(controller) {
      const enc = new TextEncoder();
      chunks.forEach((c) => controller.enqueue(enc.encode(c)));
      controller.close();
    },
  });
  return new Response(body, { status: 200, headers: { "Content-Type": "text/event-stream" } });
}

afterEach(() => vi.restoreAllMocks());

describe("stream", () => {
  it("parses events split across network chunks and sends the token", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(
      sse(['event:stage\ndata:{"stage":"retrieving"}\n\nevent:del', 'ta\ndata:{"text":"Hel"}\n\nevent:delta\ndata:{"text":"lo"}\n\n', 'event:answer\ndata:{"status":"ANSWERED"}\n\n']),
    );
    const events: StreamEvent[] = [];
    await stream("/api/v1/answers/stream", { question: "q" }, (e) => events.push(e));
    expect(events.map((e) => e.type)).toEqual(["stage", "delta", "delta", "answer"]);
    expect(events.filter((e) => e.type === "delta").map((e) => (e as { text: string }).text).join("")).toBe("Hello");
    expect((fetchMock.mock.calls[0][1]!.headers as Record<string, string>).Authorization).toBe("Bearer tok");
  });

  it("reports a stream that ends without an answer instead of waiting forever", async () => {
    vi.spyOn(globalThis, "fetch").mockResolvedValue(sse(['event:stage\ndata:{"stage":"generating"}\n\nevent:delta\ndata:{"text":"The al"}\n\n']));
    const events: StreamEvent[] = [];
    await stream("/api/v1/answers/stream", { question: "q" }, (e) => events.push(e));
    expect(events.at(-1)).toMatchObject({ type: "error", status: 0 });
  });

  it("stays quiet when the user aborts", async () => {
    vi.spyOn(globalThis, "fetch").mockResolvedValue(sse(['event:delta\ndata:{"text":"x"}\n\n']));
    const controller = new AbortController();
    controller.abort();
    const events: StreamEvent[] = [];
    await stream("/api/v1/answers/stream", { question: "q" }, (e) => events.push(e), controller.signal);
    expect(events.some((e) => e.type === "error")).toBe(false);
  });

  it("turns HTTP errors into ApiError with the server's detail", async () => {
    vi.spyOn(globalThis, "fetch").mockResolvedValue(new Response(JSON.stringify({ detail: "too many questions" }), { status: 429 }));
    await expect(stream("/x", {}, () => {})).rejects.toMatchObject({ status: 429, message: "too many questions" });
  });
});
