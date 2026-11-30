import { fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ErrorBoundary } from "./ErrorBoundary";

function Boom({ fail }: { fail: boolean }) {
  if (fail) throw new Error("render failed");
  return <p>All good</p>;
}

afterEach(() => vi.restoreAllMocks());

describe("ErrorBoundary", () => {
  it("shows a readable message and a reload button instead of a blank page", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const reload = vi.fn();
    vi.stubGlobal("location", { ...window.location, reload });
    render(
      <ErrorBoundary>
        <Boom fail />
      </ErrorBoundary>,
    );
    expect(screen.getByRole("alert")).toHaveTextContent("This page couldn't be shown");
    expect(screen.queryByText("render failed")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "Reload" }));
    expect(reload).toHaveBeenCalled();
    vi.unstubAllGlobals();
  });

  it("explains a page that failed to download", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    function Chunk(): never {
      throw new TypeError("Failed to fetch dynamically imported module: /assets/SearchPage.js");
    }
    render(
      <ErrorBoundary>
        <Chunk />
      </ErrorBoundary>,
    );
    expect(screen.getByRole("alert")).toHaveTextContent(/TeamBrain was updated/);
  });

  it("starts fresh when the route changes", () => {
    vi.spyOn(console, "error").mockImplementation(() => {});
    const { rerender } = render(
      <ErrorBoundary resetKey="/search">
        <Boom fail />
      </ErrorBoundary>,
    );
    expect(screen.getByRole("alert")).toBeInTheDocument();
    rerender(
      <ErrorBoundary resetKey="/people">
        <Boom fail={false} />
      </ErrorBoundary>,
    );
    expect(screen.getByText("All good")).toBeInTheDocument();
  });
});
