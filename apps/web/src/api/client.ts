import type { z } from "zod";
import { userManager } from "@/auth/oidc";

/** An error the UI can explain: status 0 means the network or server didn't answer. */
export class ApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

async function authHeader(): Promise<Record<string, string>> {
  const user = await userManager.getUser();
  return user && !user.expired ? { Authorization: `Bearer ${user.access_token}` } : {};
}

async function failure(res: Response): Promise<ApiError> {
  let detail = res.statusText;
  try {
    const body = await res.json();
    detail = body.detail ?? body.title ?? detail;
  } catch {
    // not JSON
  }
  return new ApiError(res.status, detail);
}

export async function api<T>(path: string, schema: z.ZodType<T>, init: RequestInit = {}): Promise<T> {
  let res: Response;
  try {
    res = await fetch(path, {
      ...init,
      headers: { Accept: "application/json", ...(init.body ? { "Content-Type": "application/json" } : {}), ...(await authHeader()), ...init.headers },
    });
  } catch {
    throw new ApiError(0, "TeamBrain can't be reached. Check your connection and try again.");
  }
  if (!res.ok) throw await failure(res);
  // 202/204 and other empty answers have no body to check
  const text = await res.text();
  if (!text) return undefined as T;
  return schema.parse(JSON.parse(text));
}

export type StreamEvent =
  | { type: "task"; taskId: string }
  | { type: "activity"; text: string; status: string }
  | { type: "stage"; stage: string }
  | { type: "delta"; text: string }
  | { type: "answer"; data: unknown }
  | { type: "cancelled"; detail: string }
  | { type: "error"; status: number; detail: string };

/**
 * POSTs and reads Server-Sent Events (EventSource can't send a body or an Authorization header).
 */
export async function stream(path: string, body: unknown, onEvent: (e: StreamEvent) => void, signal?: AbortSignal) {
  let res: Response;
  try {
    res = await fetch(path, {
      method: "POST",
      headers: { Accept: "text/event-stream", "Content-Type": "application/json", ...(await authHeader()) },
      body: JSON.stringify(body),
      signal,
    });
  } catch (e) {
    if ((e as Error).name === "AbortError") return;
    throw new ApiError(0, "TeamBrain can't be reached. Check your connection and try again.");
  }
  if (!res.ok || !res.body) throw await failure(res);
  const reader = res.body.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = "";
  let finished = false;
  for (;;) {
    let chunk: ReadableStreamReadResult<string>;
    try {
      chunk = await reader.read();
    } catch (e) {
      if ((e as Error).name === "AbortError") return;
      break;
    }
    const { value, done } = chunk;
    if (done) break;
    buffer += value;
    let end: number;
    while ((end = buffer.indexOf("\n\n")) >= 0) {
      const block = buffer.slice(0, end);
      buffer = buffer.slice(end + 2);
      let name = "message";
      const data: string[] = [];
      for (const line of block.split("\n")) {
        if (line.startsWith("event:")) name = line.slice(6).trim();
        else if (line.startsWith("data:")) data.push(line.slice(5).replace(/^ /, ""));
      }
      if (data.length === 0) continue;
      const parsed = JSON.parse(data.join("\n"));
      if (name === "stage") onEvent({ type: "stage", stage: parsed.stage });
      else if (name === "task") onEvent({ type: "task", taskId: parsed.taskId });
      else if (name === "activity") onEvent({ type: "activity", text: parsed.text, status: parsed.status });
      else if (name === "cancelled") {
        finished = true;
        onEvent({ type: "cancelled", detail: parsed.detail });
      } else if (name === "delta") onEvent({ type: "delta", text: parsed.text });
      else if (name === "answer") {
        finished = true;
        onEvent({ type: "answer", data: parsed });
      } else if (name === "error") {
        finished = true;
        onEvent({ type: "error", status: parsed.status, detail: parsed.detail });
      }
    }
  }
  // the connection ended without a final answer (server restart, proxy timeout)
  if (!finished && !signal?.aborted) {
    onEvent({ type: "error", status: 0, detail: "The answer stopped before it finished. Try again." });
  }
}
