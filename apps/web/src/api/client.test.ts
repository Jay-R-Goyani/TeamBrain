import { afterEach, describe, expect, it, vi } from "vitest";
import { z } from "zod";
import { api, stream, type StreamEvent } from "./client";

const session = vi.hoisted(() => ({ token: "tok" }));
const signinSilent = vi.hoisted(() => vi.fn());
vi.mock("@/auth/oidc", () => ({
  userManager: { getUser: async () => ({ expired: false, access_token: session.token }), signinSilent },
}));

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

  it("gives up on an answer that goes silent, with a readable error", async () => {
    const body = new ReadableStream<Uint8Array>({
      start(controller) {
        controller.enqueue(new TextEncoder().encode('event:stage\ndata:{"stage":"generating"}\n\n'));
        // ...and then nothing, but the connection stays open
      },
    });
    vi.spyOn(globalThis, "fetch").mockResolvedValue(new Response(body, { status: 200 }));
    const events: StreamEvent[] = [];
    await stream("/x", {}, (e) => events.push(e), undefined, 30);
    expect(events.at(-1)).toMatchObject({ type: "error", status: 0 });
    expect((events.at(-1) as { detail: string }).detail).toMatch(/stopped responding/);
  });
});

describe("api", () => {
  it("renews an expired token once and retries", async () => {
    signinSilent.mockImplementation(async () => {
      session.token = "fresh";
      return { expired: false, access_token: "fresh" };
    });
    const fetchMock = vi
      .spyOn(globalThis, "fetch")
      .mockResolvedValueOnce(new Response("", { status: 401 }))
      .mockResolvedValueOnce(new Response(JSON.stringify({ status: "ok" }), { status: 200 }));
    await expect(api("/api/v1/me", z.object({ status: z.string() }))).resolves.toEqual({ status: "ok" });
    expect(signinSilent).toHaveBeenCalledOnce();
    expect((fetchMock.mock.calls[1][1]!.headers as Record<string, string>).Authorization).toBe("Bearer fresh");
    session.token = "tok";
  });

  it("reports the 401 when the session can't be renewed", async () => {
    signinSilent.mockRejectedValue(new Error("login_required"));
    vi.spyOn(globalThis, "fetch").mockResolvedValue(new Response("", { status: 401, statusText: "Unauthorized" }));
    await expect(api("/api/v1/me", z.object({}))).rejects.toMatchObject({ status: 401 });
  });
});
