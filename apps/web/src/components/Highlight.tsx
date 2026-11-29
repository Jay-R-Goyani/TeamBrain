import type { Segment } from "@/api/schemas";

/** Server-marked matches rendered as <mark>; plain text only, never HTML from the server. */
export function Highlight({ segments, fallback }: { segments: Segment[]; fallback?: string }) {
  if (segments.length === 0) return <>{fallback}</>;
  return (
    <>
      {segments.map((s, i) => (s.match ? <mark key={i}>{s.text}</mark> : <span key={i}>{s.text}</span>))}
    </>
  );
}
