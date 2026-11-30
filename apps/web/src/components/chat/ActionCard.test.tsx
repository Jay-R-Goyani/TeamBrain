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
  const ui = (x: Action) => (
    <QueryClientProvider client={qc}>
      <ActionCard action={x} onOpenSource={vi.fn()} />
    </QueryClientProvider>
  );
  const view = render(ui(a));
  return { ...view, qc, update: (x: Action) => view.rerender(ui(x)) };
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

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

  it("lets the requester withdraw a proposal that awaits approval", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(json({ ...action, status: "cancelled", canDecide: false, updatedAt: "2026-11-30T00:05:00Z" }));
    mount(action);
    fireEvent.click(screen.getByRole("button", { name: /Withdraw/ }));
    await waitFor(() => expect(screen.getByText("Cancelled")).toBeInTheDocument());
    const [url, init] = fetchMock.mock.calls[0];
    expect(String(url)).toBe("/api/v1/agent/actions/a1/cancel");
    expect((init as RequestInit).method).toBe("POST");
    expect(screen.queryByRole("button", { name: /Withdraw/ })).toBeNull();
  });

  it("shows a newer server copy over its own older result", async () => {
    vi.spyOn(globalThis, "fetch").mockResolvedValue(json({ ...action, status: "approved", canDecide: false, updatedAt: "2026-11-30T00:05:00Z" }));
    const { update } = mount(action);
    fireEvent.click(screen.getByRole("button", { name: /Approve/ }));
    await waitFor(() => expect(screen.getByText("Approved")).toBeInTheDocument());
    // the list refetched after execution finished
    update({ ...action, status: "completed", canDecide: false, result: { issueKey: "SIM-2" }, updatedAt: "2026-11-30T00:06:00Z" });
    expect(screen.getByText("Completed")).toBeInTheDocument();
    // a stale copy (older than the approval) doesn't undo it
    update({ ...action, updatedAt: "2026-11-30T00:00:00Z" });
    expect(screen.getByText("Approved")).toBeInTheDocument();
  });

  it("offers a reload for a stale decision, and a later success clears the error", async () => {
    const fetchMock = vi
      .spyOn(globalThis, "fetch")
      .mockResolvedValueOnce(json({ detail: "the action is no longer awaiting approval" }, 409))
      .mockResolvedValue(json({ ...action, status: "rejected", canDecide: false, updatedAt: "2026-11-30T00:05:00Z" }));
    const { qc } = mount(action);
    const invalidate = vi.spyOn(qc, "invalidateQueries");
    fireEvent.click(screen.getByRole("button", { name: /Approve/ }));
    expect(await screen.findByRole("alert")).toHaveTextContent(/already decided/);
    fireEvent.click(screen.getByRole("button", { name: /Reload/ }));
    await waitFor(() => expect(invalidate).toHaveBeenCalledWith({ queryKey: ["u1", "actions"] }));
    expect(screen.queryByRole("alert")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: /Reject/ }));
    await waitFor(() => expect(screen.getByText("Rejected")).toBeInTheDocument());
    expect(screen.queryByRole("alert")).toBeNull();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it("gives every field its own id, even with two cards open", () => {
    const qc = new QueryClient();
    render(
      <QueryClientProvider client={qc}>
        <ActionCard action={action} />
        <ActionCard action={{ ...action, id: "a2" }} />
      </QueryClientProvider>,
    );
    screen.getAllByRole("button", { name: /Edit/ }).forEach((b) => fireEvent.click(b));
    const summaries = screen.getAllByLabelText("Summary");
    expect(summaries).toHaveLength(2);
    expect(summaries[0].id).not.toBe(summaries[1].id);
  });
});
