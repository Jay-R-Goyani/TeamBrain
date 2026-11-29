import { useMemo, useState } from "react";
import { Link } from "react-router";
import type { GraphEdge, GraphNode, Neighborhood as NeighborhoodData } from "@/api/graph";
import { cn } from "@/lib/utils";

const COLORS: Record<string, string> = {
  PERSON: "fill-sky-500/15 stroke-sky-600",
  TEAM: "fill-violet-500/15 stroke-violet-600",
  PROJECT: "fill-amber-500/15 stroke-amber-600",
  SERVICE: "fill-emerald-500/15 stroke-emerald-600",
  TECHNOLOGY: "fill-rose-500/15 stroke-rose-600",
  TOPIC: "fill-neutral-500/15 stroke-neutral-500",
  DECISION: "fill-indigo-500/15 stroke-indigo-600",
  INCIDENT: "fill-orange-500/20 stroke-orange-600",
};

// how an edge reads, by its type, from the source to the target
const LABELS: Record<string, string> = {
  MEMBER_OF: "member of",
  WORKED_ON: "worked on",
  OWNS: "owns",
  MENTIONED: "mentioned in",
  WORKED_WITH: "worked with",
  DISCUSSED: "discussed",
  MADE: "made",
  RESOLVED: "resolved",
  USES: "uses",
  INVOLVES: "involves",
  OWNED_BY: "owned by",
  AFFECTS: "affects",
};

function edgeLabel(type: string) {
  return LABELS[type] ?? type.toLowerCase().replace(/_/g, " ");
}

type Positioned = GraphNode & { x: number; y: number };

/**
 * The neighbourhood of one entity as a small map: the entity in the middle, its connections in a
 * ring (a second ring for two hops). Dashed lines mean limited evidence. Click a node to make it
 * the centre; the list below mirrors the map for keyboard and screen-reader users.
 */
export function Neighborhood({ data, onExpand }: { data: NeighborhoodData; onExpand?: (id: string) => void }) {
  const [hover, setHover] = useState<string | null>(null);
  const width = 640;
  const height = 420;
  const cx = width / 2;
  const cy = height / 2;

  const positioned = useMemo(() => {
    const out = new Map<string, Positioned>();
    out.set(data.center.id, { ...data.center, x: cx, y: cy });
    const rings = [1, 2].map((d) => data.nodes.filter((n) => n.depth === d));
    rings.forEach((ring, i) => {
      const r = i === 0 ? 135 : 195;
      ring.forEach((n, k) => {
        const angle = (2 * Math.PI * k) / ring.length - Math.PI / 2 + (i === 1 ? Math.PI / ring.length : 0);
        out.set(n.id, { ...n, x: cx + r * Math.cos(angle), y: cy + r * Math.sin(angle) });
      });
    });
    return out;
  }, [data, cx, cy]);

  const edges = data.edges.filter((e) => positioned.has(e.source) && positioned.has(e.target));
  const connected = (id: string) => edges.filter((e) => e.source === id || e.target === id);
  const active = hover ?? data.center.id;

  return (
    <div>
      <svg
        viewBox={`0 0 ${width} ${height}`}
        role="img"
        aria-label={`${data.center.name} and ${data.nodes.length} connected entities`}
        className="w-full rounded-2xl border border-border bg-surface-2/40 text-[11px]"
      >
        {edges.map((e) => {
          const a = positioned.get(e.source)!;
          const b = positioned.get(e.target)!;
          const lit = e.source === active || e.target === active;
          return (
            <g key={`${e.source}-${e.type}-${e.target}`} className={cn("transition-opacity", lit ? "opacity-100" : "opacity-30")}>
              <line
                x1={a.x}
                y1={a.y}
                x2={b.x}
                y2={b.y}
                className={cn("stroke-muted", e.strength === "strong" && "stroke-[1.8]")}
                strokeDasharray={e.strength === "limited" ? "4 4" : undefined}
              />
              {lit && (
                <text x={(a.x + b.x) / 2} y={(a.y + b.y) / 2 - 4} textAnchor="middle" className="fill-muted">
                  {edgeLabel(e.type)}
                </text>
              )}
            </g>
          );
        })}
        {[...positioned.values()].map((n) => {
          const centre = n.id === data.center.id;
          const r = centre ? 30 : n.depth === 1 ? 22 : 17;
          const label = n.name.length > 22 ? `${n.name.slice(0, 21)}…` : n.name;
          return (
            <g
              key={n.id}
              transform={`translate(${n.x} ${n.y})`}
              onMouseEnter={() => setHover(n.id)}
              onMouseLeave={() => setHover(null)}
              onClick={() => !centre && onExpand?.(n.id)}
              className={cn(!centre && onExpand && "cursor-pointer")}
            >
              <circle r={r} className={cn("stroke-[1.5]", COLORS[n.type] ?? COLORS.TOPIC, centre && "stroke-[2.5]")} />
              <text y={r + 12} textAnchor="middle" className={cn("fill-content", centre && "font-semibold")}>
                {label}
              </text>
            </g>
          );
        })}
      </svg>
      <ul className="mt-3 grid gap-1 text-sm sm:grid-cols-2" aria-label="Connections">
        {data.nodes.map((n) => {
          const rel = connected(n.id).find((e) => e.source === data.center.id || e.target === data.center.id) ?? connected(n.id)[0];
          return (
            <li key={n.id} className="flex items-center gap-2 rounded-lg px-2 py-1 hover:bg-surface-2" onMouseEnter={() => setHover(n.id)} onMouseLeave={() => setHover(null)}>
              <span aria-hidden className={cn("size-2.5 shrink-0 rounded-full border", (COLORS[n.type] ?? "").replace(/fill-|stroke-/g, "bg-").split(" ")[0])} />
              <Link to={`/entities/${n.id}`} className="min-w-0 truncate font-medium hover:underline">
                {n.name}
              </Link>
              {rel && <Relation edge={rel} center={data.center.id} other={n.id} />}
              {n.depth === 2 && <span className="ml-auto shrink-0 text-xs text-muted">2 hops</span>}
            </li>
          );
        })}
      </ul>
      {data.truncated && <p className="mt-2 text-xs text-muted">Showing the strongest connections only; open an entity to see all of its own.</p>}
    </div>
  );
}

function Relation({ edge, center, other }: { edge: GraphEdge; center: string; other: string }) {
  const out = edge.source === center || (edge.source !== other && edge.target === other);
  return (
    <span className="truncate text-xs text-muted">
      {out ? edgeLabel(edge.type) : `${edgeLabel(edge.type)} (incoming)`}
      {edge.strength === "limited" && " · limited evidence"}
    </span>
  );
}
