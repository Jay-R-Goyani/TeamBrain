import { render, screen } from "@testing-library/react";
import { MemoryRouter } from "react-router";
import { describe, expect, it } from "vitest";
import { Neighborhood } from "./Neighborhood";

describe("Neighborhood", () => {
  it("draws the centre, its connections and marks limited evidence", () => {
    render(
      <MemoryRouter>
        <Neighborhood
          data={{
            center: { id: "atlas", type: "PROJECT", name: "Project Atlas", detail: null, depth: 0 },
            nodes: [
              { id: "kafka", type: "TECHNOLOGY", name: "Kafka", detail: null, depth: 1 },
              { id: "shaurya", type: "PERSON", name: "Shaurya Loke", detail: "Platform Engineer", depth: 1 },
              { id: "k8s", type: "TECHNOLOGY", name: "Kubernetes", detail: null, depth: 2 },
            ],
            edges: [
              { source: "atlas", type: "USES", target: "kafka", strength: "strong", evidenceCount: 3 },
              { source: "shaurya", type: "OWNS", target: "atlas", strength: "good", evidenceCount: 1 },
              { source: "shaurya", type: "WORKED_WITH", target: "k8s", strength: "limited", evidenceCount: 1 },
            ],
            truncated: true,
          }}
        />
      </MemoryRouter>,
    );
    expect(screen.getByRole("img", { name: /Project Atlas and 3 connected entities/ })).toBeInTheDocument();
    const list = screen.getByRole("list", { name: "Connections" });
    expect(list).toHaveTextContent("Kafka");
    expect(list).toHaveTextContent("uses");
    expect(list).toHaveTextContent("owns (incoming)");
    expect(list).toHaveTextContent("limited evidence");
    expect(list).toHaveTextContent("2 hops");
    expect(screen.getByText(/strongest connections only/)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Shaurya Loke" })).toHaveAttribute("href", "/entities/shaurya");
  });
});
