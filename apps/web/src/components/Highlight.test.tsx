import { render } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { Highlight } from "./Highlight";

describe("Highlight", () => {
  it("renders matches as <mark> and never interprets HTML", () => {
    const { container } = render(<Highlight segments={[{ text: "<b>bold</b> ", match: false }, { text: "leave", match: true }]} />);
    expect(container.querySelector("mark")?.textContent).toBe("leave");
    expect(container.querySelector("b")).toBeNull();
    expect(container.textContent).toContain("<b>bold</b>");
  });
});
