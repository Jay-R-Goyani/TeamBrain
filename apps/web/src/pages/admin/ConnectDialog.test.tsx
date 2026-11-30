import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { Integration } from "@/api/workspace";
import { ConnectDialog } from "./ConnectDialog";

vi.mock("@/auth/oidc", () => ({ userManager: { getUser: async () => ({ access_token: "t", expired: false }) } }));

const jira: Integration = {
  type: "jira",
  name: "Jira",
  description: "Issues and comments.",
  status: "available",
  authModes: ["api_token"],
  fields: [
    { key: "baseUrl", label: "Site URL", required: true, secret: false, type: "text" },
    { key: "deployment", label: "Deployment", required: false, secret: false, type: "select", options: ["cloud", "server"] },
    { key: "apiToken", label: "API token", required: true, secret: true, type: "text" },
  ],
};

afterEach(() => vi.restoreAllMocks());

describe("ConnectDialog", () => {
  it("sends a select's default even when nobody touched it", async () => {
    const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(new Response("", { status: 500 }));
    render(
      <QueryClientProvider client={new QueryClient({ defaultOptions: { mutations: { retry: false } } })}>
        <ConnectDialog integration={jira} onClose={vi.fn()} />
      </QueryClientProvider>,
    );
    expect(screen.getByLabelText(/Deployment/)).toHaveValue("cloud");
    fireEvent.change(screen.getByLabelText(/Site URL/), { target: { value: "https://acme.atlassian.net" } });
    fireEvent.change(screen.getByLabelText(/API token/), { target: { value: "secret" } });
    fireEvent.click(screen.getByRole("button", { name: "Connect and sync" }));
    await waitFor(() => expect(fetchMock).toHaveBeenCalled());
    const body = JSON.parse(String((fetchMock.mock.calls[0][1] as RequestInit).body));
    expect(body.config).toEqual({ baseUrl: "https://acme.atlassian.net", deployment: "cloud" });
    expect(body.secrets).toEqual({ apiToken: "secret" });
  });
});
