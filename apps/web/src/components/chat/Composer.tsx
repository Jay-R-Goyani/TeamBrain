import { ArrowUp, Square } from "lucide-react";
import { useEffect, useRef, type FormEvent, type KeyboardEvent } from "react";
import { cn } from "@/lib/utils";

/**
 * The message box: grows with the text, Enter sends, Shift+Enter adds a line. While an answer is
 * being written the send button becomes a stop button.
 */
export function Composer({ value, onChange, onSend, onStop, busy, placeholder, autoFocus }: {
  value: string;
  onChange: (v: string) => void;
  onSend: (v: string) => void;
  onStop?: () => void;
  busy: boolean;
  placeholder: string;
  autoFocus?: boolean;
}) {
  const box = useRef<HTMLTextAreaElement>(null);

  useEffect(() => {
    const el = box.current;
    if (!el) return;
    el.style.height = "auto";
    el.style.height = `${Math.min(el.scrollHeight, 220)}px`;
  }, [value]);

  const send = () => {
    if (!busy && value.trim()) onSend(value.trim());
  };
  const submit = (e: FormEvent) => {
    e.preventDefault();
    send();
  };
  const onKey = (e: KeyboardEvent<HTMLTextAreaElement>) => {
    // not while an input method is composing (Japanese, Chinese, ...)
    if (e.key === "Enter" && !e.shiftKey && !e.nativeEvent.isComposing) {
      e.preventDefault();
      send();
    }
  };

  return (
    <form onSubmit={submit} className="rounded-[26px] border border-border bg-surface p-2 shadow-[0_2px_12px_rgba(0,0,0,0.06)] focus-within:border-muted/40 has-[textarea:focus-visible]:ring-2 has-[textarea:focus-visible]:ring-accent/60">
      <label htmlFor="composer" className="sr-only">
        Message TeamBrain
      </label>
      <div className="flex items-end gap-2">
        <textarea
          id="composer"
          ref={box}
          rows={1}
          autoFocus={autoFocus}
          value={value}
          maxLength={2000}
          onChange={(e) => onChange(e.target.value)}
          onKeyDown={onKey}
          placeholder={placeholder}
          className="max-h-[220px] min-h-10 flex-1 resize-none bg-transparent px-3 py-2 text-base leading-6 placeholder:text-muted focus:outline-none focus-visible:outline-none"
        />
        {busy && onStop ? (
          <button type="button" onClick={onStop} className="mb-0.5 flex size-9 shrink-0 items-center justify-center rounded-full bg-ink text-ink-contrast hover:opacity-85" aria-label="Stop generating">
            <Square className="size-3.5 fill-current" />
          </button>
        ) : (
          <button
            type="submit"
            disabled={busy || !value.trim()}
            className={cn(
              "mb-0.5 flex size-9 shrink-0 items-center justify-center rounded-full bg-ink text-ink-contrast transition-opacity hover:opacity-85",
              "disabled:cursor-not-allowed disabled:bg-surface-3 disabled:text-muted",
            )}
            aria-label="Send message"
          >
            <ArrowUp className="size-5" />
          </button>
        )}
      </div>
    </form>
  );
}
