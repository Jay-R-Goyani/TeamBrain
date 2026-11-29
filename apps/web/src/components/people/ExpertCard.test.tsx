import { fireEvent, render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it, vi } from "vitest";
import type { Expert } from "@/api/schemas";
import { ExpertCard } from "./ExpertCard";

const reason = (n: number) => ({
  text: `Reason ${n}`,
  kind: "authored",
  documentId: `d${n}`,
  title: `Doc ${n}`,
  source: "kayzen",
  docType: "technical_doc",
  passage: 0,
  updatedAt: null,
});

const expert: Expert = {
  personId: "p1",
  name: "Aadi Naik",
  title: "Data Engineer",
  team: "Data",
  email: null,
  strength: "strong",
  score: 9.5,
  reasons: [1, 2, 3, 4].map(reason),
  related: [{ id: "e1", type: "TECHNOLOGY", name: "Kafka", detail: null }],
};

describe("ExpertCard", () => {
  it("shows who, how strong the evidence is, and opens the source behind a reason", () => {
    const onOpen = vi.fn();
    render(
      <MemoryRouter>
        <ExpertCard expert={expert} onOpenSource={onOpen} />
      </MemoryRouter>,
    );
    expect(screen.getByRole("link", { name: "Aadi Naik" })).toHaveAttribute("href", "/entities/p1");
    expect(screen.getByText("Strong evidence")).toBeInTheDocument();
    expect(screen.getByText("Data Engineer · Data")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: /Doc 2/ }));
    expect(onOpen).toHaveBeenCalledWith({ documentId: "d2", passage: 0, title: "Doc 2" });
  });

  it("shows three reasons at first and the rest on request", () => {
    render(
      <MemoryRouter>
        <ExpertCard expert={expert} onOpenSource={() => {}} />
      </MemoryRouter>,
    );
    expect(screen.queryByText("Reason 4")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "1 more" }));
    expect(screen.getByText("Reason 4")).toBeInTheDocument();
  });
});
