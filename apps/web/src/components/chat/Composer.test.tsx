import { fireEvent, render, screen } from "@testing-library/react";
import { useState } from "react";
import { describe, expect, it, vi } from "vitest";
import { Composer } from "./Composer";

function Harness({ busy = false, onSend = vi.fn(), onStop }: { busy?: boolean; onSend?: (v: string) => void; onStop?: () => void }) {
  const [value, setValue] = useState("");
  return <Composer value={value} onChange={setValue} onSend={onSend} onStop={onStop} busy={busy} placeholder="Ask" />;
}

describe("Composer", () => {
  it("sends on Enter and keeps Shift+Enter for new lines", () => {
    const onSend = vi.fn();
    render(<Harness onSend={onSend} />);
    const box = screen.getByLabelText("Message TeamBrain");
    fireEvent.change(box, { target: { value: "  leave policy  " } });
    fireEvent.keyDown(box, { key: "Enter", shiftKey: true });
    expect(onSend).not.toHaveBeenCalled();
    fireEvent.keyDown(box, { key: "Enter" });
    expect(onSend).toHaveBeenCalledWith("leave policy");
  });

  it("won't send empty text, and offers Stop while an answer is written", () => {
    const onSend = vi.fn();
    const onStop = vi.fn();
    const { rerender } = render(<Harness onSend={onSend} />);
    expect(screen.getByRole("button", { name: "Send message" })).toBeDisabled();
    fireEvent.keyDown(screen.getByLabelText("Message TeamBrain"), { key: "Enter" });
    expect(onSend).not.toHaveBeenCalled();
    rerender(<Harness busy onSend={onSend} onStop={onStop} />);
    fireEvent.click(screen.getByRole("button", { name: "Stop generating" }));
    expect(onStop).toHaveBeenCalled();
  });
});
