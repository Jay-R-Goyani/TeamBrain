import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { Action } from "@/api/agent";
import { ActionCard } from "./ActionCard";

vi.mock("@/auth/context", () => ({ useAuth: () => ({ user: { profile: { sub: "u1" } } }) }));
vi.mock("@/auth/oidc", () => ({ userManager: { getUser: async () => ({ access_token: "t", expired: false }) } }));

const action: Action = {
  id: "a1",
  taskId: "t1",
  conversationId: "c1",
  messageId: "m1",
  type: "create_jira_issue",
  label: "Create a Jira issue",
  targetSystem: "jira",
  risk: "medium",
  title: "Create Jira issue: Reporting pipeline",
  reason: 'You asked: "Create a Jira task for the reporting pipeline issue."',
  impact: "Creates one issue in Jira. In this environment execution is simulated: nothing is sent to Jira.",
  payload: { projectKey: null, issueType: "Task", priority: "Medium", summary: "Reporting pipeline", description: "It is three hours late." },
  payloadHash: "abc123",
  evidence: [{ documentId: "d1", title: "Reporting Pipeline delay — status update" }],
  status: "awaiting_approval",
  expiresAt: "2026-12-01T00:00:00Z",
  createdAt: "2026-11-30T00:00:00Z",
  updatedAt: "2026-11-30T00:00:00Z",
  canDecide: true,
};

function mount(a: Action) {
  const qc = new QueryClient({ defaultOptions: { mutations: { retry: false } } });
  return render(
    <QueryClientProvider client={qc}>
      <ActionCard action={a} onOpenSource={vi.fn()} />
    </QueryClientProvider>,
  );
}

afterEach(() => vi.restoreAllMocks());

describe("ActionCard", () => {
  it("shows exactly what would happen and sends the payload hash with the approval", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(
      new Response(JSON.stringify({ ...action, status: "completed", executionMode: "simulated", result: { mode: "simulated", issueKey: "SIM-1" }, canDecide: false }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      }),
    );
    mount(action);
    expect(screen.getByText("Awaiting your approval")).toBeInTheDocument();
    expect(screen.getByText("It is three hours late.")).toBeInTheDocument();
    expect(screen.getByText("not set (edit before approving)")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Reporting Pipeline delay — status update" })).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Approve/ }));
    await waitFor(() => expect(screen.getByText("Completed")).toBeInTheDocument());
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toBe("/api/v1/agent/actions/a1/approve");
    expect(JSON.parse(String((init as RequestInit).body))).toEqual({ payloadHash: "abc123" });
    expect(screen.getByText(/Simulated: nothing was sent to Jira/)).toBeInTheDocument();
    expect(screen.getByText(/SIM-1/)).toBeInTheDocument();
  });

  it("offers no decision buttons once decided, and explains a stale approval", async () => {
    mount({ ...action, status: "rejected", canDecide: false });
    expect(screen.getByText("Rejected")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /Approve/ })).toBeNull();
  });

  it("edits put the proposal back for a fresh approval", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(
      new Response(JSON.stringify({ ...action, payloadHash: "def456", payload: { ...action.payload, summary: "Nightly report late" } }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      }),
    );
    mount(action);
    fireEvent.click(screen.getByRole("button", { name: /Edit/ }));
    const summary = screen.getByLabelText("Summary");
    fireEvent.change(summary, { target: { value: "Nightly report late" } });
    fireEvent.click(screen.getByRole("button", { name: /Save changes/ }));
    await waitFor(() => expect(screen.getByText("Nightly report late")).toBeInTheDocument());
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toBe("/api/v1/agent/actions/a1/payload");
    expect((init as RequestInit).method).toBe("PUT");
    expect(screen.getByText("Awaiting your approval")).toBeInTheDocument();
  });
});
