import { Search } from "lucide-react";
import { useEffect, useId, useRef, useState, type FormEvent, type KeyboardEvent } from "react";
import { useSuggestions } from "@/api/hooks";
import { useAuth } from "@/auth/context";
import { cn } from "@/lib/utils";

/**
 * The one place to search everything. A WAI-ARIA combobox: arrows move through title suggestions,
 * Enter searches (or opens the highlighted suggestion), Escape closes the list, "/" focuses it.
 */
export function SearchBox({ initial = "", onSearch, size = "md", autoFocus, shortcut }: {
  initial?: string;
  onSearch: (q: string) => void;
  size?: "md" | "lg";
  autoFocus?: boolean;
  /** Owns the "/" shortcut; only one box on a page should. */
  shortcut?: boolean;
}) {
  const { user } = useAuth();
  const [value, setValue] = useState(initial);
  const [debounced, setDebounced] = useState(initial);
  const [open, setOpen] = useState(false);
  const [active, setActive] = useState(-1);
  const input = useRef<HTMLInputElement>(null);
  const listId = useId();
  const suggestions = useSuggestions(debounced, user?.profile.sub ?? "");
  const items = open ? (suggestions.data?.suggestions ?? []).filter((s) => s.toLowerCase() !== value.toLowerCase()) : [];

  useEffect(() => {
    const t = setTimeout(() => setDebounced(value), 150);
    return () => clearTimeout(t);
  }, [value]);
  useEffect(() => {
    if (!shortcut) return;
    const onKey = (e: globalThis.KeyboardEvent) => {
      const target = e.target as HTMLElement;
      if (e.key === "/" && !["INPUT", "TEXTAREA"].includes(target.tagName)) {
        e.preventDefault();
        input.current?.focus();
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [shortcut]);

  const submit = (q: string) => {
    const text = q.trim();
    if (!text) return;
    setValue(text);
    setOpen(false);
    setActive(-1);
    onSearch(text);
  };

  const onKeyDown = (e: KeyboardEvent<HTMLInputElement>) => {
    if (e.key === "ArrowDown" && items.length) {
      e.preventDefault();
      setOpen(true);
      setActive((a) => (a + 1) % items.length);
    } else if (e.key === "ArrowUp" && items.length) {
      e.preventDefault();
      setActive((a) => (a <= 0 ? items.length - 1 : a - 1));
    } else if (e.key === "Escape") {
      setOpen(false);
      setActive(-1);
    } else if (e.key === "Enter" && active >= 0 && items[active]) {
      e.preventDefault();
      submit(items[active]);
    }
  };

  return (
    <form
      role="search"
      className="relative w-full"
      onSubmit={(e: FormEvent) => {
        e.preventDefault();
        submit(value);
      }}
    >
      <label htmlFor={`${listId}-input`} className="sr-only">
        Search company knowledge
      </label>
      <Search aria-hidden className={cn("pointer-events-none absolute left-3 top-1/2 -translate-y-1/2 text-muted", size === "lg" ? "size-5" : "size-4")} />
      <input
        id={`${listId}-input`}
        ref={input}
        role="combobox"
        aria-expanded={items.length > 0}
        aria-controls={listId}
        aria-autocomplete="list"
        aria-activedescendant={active >= 0 ? `${listId}-${active}` : undefined}
        autoComplete="off"
        autoFocus={autoFocus}
        value={value}
        placeholder="Search documents, pages, tickets and messages you can access"
        onChange={(e) => {
          setValue(e.target.value);
          setOpen(true);
          setActive(-1);
        }}
        onFocus={() => setOpen(true)}
        onBlur={() => setTimeout(() => setOpen(false), 120)}
        onKeyDown={onKeyDown}
        className={cn(
          "w-full rounded-xl border border-border bg-surface pl-10 pr-16 text-content placeholder:text-muted focus:border-accent focus:outline-none",
          size === "lg" ? "h-14 text-base" : "h-10 text-sm",
        )}
      />
      <kbd className="pointer-events-none absolute right-3 top-1/2 hidden -translate-y-1/2 rounded border border-border px-1.5 text-xs text-muted sm:block">/</kbd>
      {items.length > 0 && (
        <ul id={listId} role="listbox" aria-label="Matching titles" className="absolute z-30 mt-1 w-full overflow-hidden rounded-xl border border-border bg-surface py-1 shadow-lg">
          {items.map((s, i) => (
            <li
              key={s}
              id={`${listId}-${i}`}
              role="option"
              aria-selected={i === active}
              onMouseDown={(e) => {
                e.preventDefault();
                submit(s);
              }}
              className={cn("cursor-pointer px-4 py-2 text-sm", i === active && "bg-surface-2")}
            >
              {s}
            </li>
          ))}
        </ul>
      )}
    </form>
  );
}
