import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { afterEach, describe, expect, it, vi } from "vitest";
import { SensitiveDataSection } from "./SensitiveDataSection";
import { findingLabel } from "./sensitive";

vi.mock("@/auth/oidc", () => ({ userManager: { getUser: async () => ({ access_token: "t", expired: false }) } }));

afterEach(() => vi.restoreAllMocks());

const doc = (id: string, readable: boolean, severity = "high") => ({
  documentId: id,
  readable,
  title: readable ? `Runbook ${id}` : null,
  url: readable ? `https://wiki.example.com/${id}` : null,
  source: "confluence",
  severity,
  scannedVersion: 3,
  scannedAt: new Date().toISOString(),
  findings: [
    { type: "aws_access_key_id", category: "secret", severity: "high", count: 2, passages: [4, 1], inTitle: false },
    { type: "email", category: "pii", severity: "low", count: 1, passages: [0], inTitle: true },
  ],
});

function renderWith(body: unknown) {
  const fetchMock = vi.spyOn(globalThis, "fetch").mockResolvedValue(new Response(JSON.stringify(body), { status: 200 }));
  render(
    <QueryClientProvider client={new QueryClient({ defaultOptions: { queries: { retry: false } } })}>
      <MemoryRouter>
        <SensitiveDataSection />
      </MemoryRouter>
    </QueryClientProvider>,
  );
  return fetchMock;
}

describe("SensitiveDataSection", () => {
  it("lists documents with what was found, linking only to documents the admin can open", async () => {
    const fetchMock = renderWith({
      scannedDocuments: 40,
      documentsWithFindings: 2,
      lastScannedAt: new Date().toISOString(),
      documents: [doc("a", true), doc("b", false, "medium")],
    });
    expect(await screen.findByText(/2 of 40 scanned documents contain credentials or personal data/)).toBeInTheDocument();
    expect(String(fetchMock.mock.calls[0][0])).toBe("/api/v1/workspace/sensitive-findings?limit=50");

    const link = screen.getByRole("link", { name: "Runbook a" });
    // the preview opens at the first passage with a finding
    expect(link).toHaveAttribute("href", "/documents/a?passage=0");
    expect(screen.getByRole("link", { name: "Open in the source" })).toHaveAttribute("href", "https://wiki.example.com/a");
    expect(screen.getByText("A document you don't have access to")).toBeInTheDocument();
    expect(screen.queryByText(/Runbook b/)).toBeNull();
    expect(screen.getAllByText(/2 AWS access keys, 1 email address \(also in the title\)/)).toHaveLength(2);
    expect(screen.getByText("High")).toBeInTheDocument();
    expect(screen.getByText("Medium")).toBeInTheDocument();
  });

  it("shows five documents until asked for all", async () => {
    renderWith({
      scannedDocuments: 7,
      documentsWithFindings: 7,
      lastScannedAt: null,
      documents: ["1", "2", "3", "4", "5", "6", "7"].map((id) => doc(id, true)),
    });
    expect(await screen.findAllByRole("link", { name: /Runbook/ })).toHaveLength(5);
    fireEvent.click(screen.getByRole("button", { name: "Show all 7" }));
    expect(screen.getAllByRole("link", { name: /Runbook/ })).toHaveLength(7);
  });

  it("says so when nothing has been scanned or nothing was found", async () => {
    renderWith({ scannedDocuments: 0, documentsWithFindings: 0, lastScannedAt: null, documents: [] });
    expect(await screen.findByText(/No documents scanned yet/)).toBeInTheDocument();
  });

  it("names finding types in words, with plurals", () => {
    expect(findingLabel({ type: "credit_card", count: 1 })).toBe("1 card number");
    expect(findingLabel({ type: "us_ssn", count: 3 })).toBe("3 Social Security numbers");
    expect(findingLabel({ type: "employee_id", count: 2 })).toBe("2 employee id");
  });
});
