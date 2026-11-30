import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { ActivityList } from "./AssistantMessage";

describe("ActivityList", () => {
  it("falls back to the stage text when the agent hasn't reported anything yet", () => {
    render(<ActivityList activities={[]} fallback="Searching your company's sources…" />);
    expect(screen.getByText("Searching your company's sources…")).toBeInTheDocument();
    // the chat page announces progress once; the list itself isn't a live region
    expect(screen.queryByRole("status")).toBeNull();
  });

  it("shows one concise line per step with its state, never tool internals", () => {
    render(
      <ActivityList
        activities={[
          { text: "Understanding your request", status: "done" },
          { text: "Looking for related incidents", status: "failed" },
          { text: "Finding people with relevant experience", status: "running" },
        ]}
        fallback="Working…"
      />,
    );
    const items = screen.getAllByRole("listitem");
    expect(items).toHaveLength(3);
    expect(items[1]).toHaveTextContent("Looking for related incidents");
    expect(items[1]).toHaveTextContent("(skipped)");
    expect(items[2]).toHaveTextContent("Finding people with relevant experience");
    expect(screen.queryByText(/SearchDocuments|\{/)).toBeNull();
  });
});
