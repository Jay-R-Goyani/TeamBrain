import { fireEvent, render, screen } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { Markdown } from "./Markdown";

const citation = { n: 1, documentId: "d1", passage: 0, title: "Leave Policy", url: null, source: "kayzen", section: null, snippet: "" };

describe("Markdown", () => {
  it("renders lists and turns validated markers into source buttons", () => {
    const onCite = vi.fn();
    render(<Markdown text={"You get:\n\n- **24 days** of leave [1]\n- sick days [7]"} citations={[citation]} onCite={onCite} />);
    expect(screen.getAllByRole("listitem")).toHaveLength(2);
    expect(screen.getByText("24 days").tagName).toBe("STRONG");
    fireEvent.click(screen.getByRole("button", { name: "Source 1: Leave Policy" }));
    expect(onCite).toHaveBeenCalledWith(citation);
    // [7] wasn't validated by the server: no chip, no text
    expect(screen.queryByText("7")).toBeNull();
  });

  it("never renders HTML or unsafe links from the answer", () => {
    const { container } = render(<Markdown text={'<img src=x onerror="alert(1)"> [click](javascript:alert(1)) [ok](https://example.com)'} />);
    expect(container.querySelector("img")).toBeNull();
    expect(container.querySelector('a[href^="javascript"]')).toBeNull();
    expect(screen.getByRole("link", { name: "ok" })).toHaveAttribute("rel", "noopener noreferrer");
  });
});
