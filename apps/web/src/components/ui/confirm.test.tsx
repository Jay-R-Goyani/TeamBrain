import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { useState } from "react";
import { describe, expect, it, vi } from "vitest";
import { Confirm } from "./confirm";

function Harness({ onConfirm }: { onConfirm: () => void | Promise<unknown> }) {
  const [open, setOpen] = useState(true);
  return (
    <Confirm open={open} onOpenChange={setOpen} title="Delete chat?" action="Delete" pendingLabel="Deleting…" onConfirm={onConfirm}>
      Gone for good.
    </Confirm>
  );
}

describe("Confirm", () => {
  it("stays open while the work runs and shows why it failed", async () => {
    let fail: (e: Error) => void = () => {};
    render(<Harness onConfirm={() => new Promise((_, reject) => (fail = reject))} />);
    fireEvent.click(screen.getByRole("button", { name: "Delete" }));
    expect(await screen.findByRole("button", { name: "Deleting…" })).toBeDisabled();
    fail(new Error("TeamBrain can't be reached."));
    expect(await screen.findByRole("alert")).toHaveTextContent("TeamBrain can't be reached.");
    expect(screen.getByRole("dialog")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Delete" })).toBeEnabled();
  });

  it("closes once the work succeeds", async () => {
    const onConfirm = vi.fn().mockResolvedValue(undefined);
    render(<Harness onConfirm={onConfirm} />);
    fireEvent.click(screen.getByRole("button", { name: "Delete" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).toBeNull());
    expect(onConfirm).toHaveBeenCalledOnce();
  });
});
