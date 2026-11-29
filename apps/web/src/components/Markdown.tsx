import ReactMarkdown, { defaultUrlTransform } from "react-markdown";
import remarkGfm from "remark-gfm";
import type { Citation } from "@/api/schemas";
import { safeUrl } from "@/lib/utils";

// "[2]" written by the server after validation; anything else that looks like a marker is dropped
const MARKER = /\[(\d{1,2})\](?!\()/g;

/**
 * An answer as Markdown, with citation markers turned into small numbered chips. Only numbers
 * the server validated become chips. Raw HTML in the text is never rendered.
 */
export function Markdown({ text, citations = [], onCite }: {
  text: string;
  citations?: Citation[];
  onCite?: (c: Citation) => void;
}) {
  const byNumber = new Map(citations.map((c) => [c.n, c]));
  const source = text.replace(MARKER, (_, n: string) => (byNumber.has(Number(n)) ? `[${n}](cite:${n})` : ""));
  return (
    <div className="answer">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        urlTransform={(url) => (url.startsWith("cite:") ? url : defaultUrlTransform(url))}
        components={{
          a: ({ href, children }) => {
            const cited = href?.startsWith("cite:") ? byNumber.get(Number(href.slice(5))) : undefined;
            if (cited) {
              return (
                <button
                  type="button"
                  onClick={() => onCite?.(cited)}
                  title={cited.title ?? undefined}
                  aria-label={`Source ${cited.n}: ${cited.title ?? "untitled"}`}
                  className="mx-0.5 inline-flex h-[1.35em] min-w-[1.35em] -translate-y-px items-center justify-center rounded-full bg-surface-3 px-1.5 align-middle text-[11px] font-semibold text-muted transition-colors hover:bg-accent hover:text-accent-contrast"
                >
                  {cited.n}
                </button>
              );
            }
            const url = safeUrl(href);
            return url ? (
              <a href={url} target="_blank" rel="noopener noreferrer">
                {children}
              </a>
            ) : (
              <>{children}</>
            );
          },
        }}
      >
        {source}
      </ReactMarkdown>
    </div>
  );
}
