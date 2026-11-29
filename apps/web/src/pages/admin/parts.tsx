import { BookOpen, Database, GitBranch, Hash, HardDrive, Loader2, SquareCheckBig, type LucideIcon } from "lucide-react";
import type { ConnectorStatus } from "@/api/workspace";
import { cn } from "@/lib/utils";

const ICONS: Record<string, { icon: LucideIcon; tint: string }> = {
  gdrive: { icon: HardDrive, tint: "bg-emerald-500/12 text-emerald-700 dark:text-emerald-300" },
  slack: { icon: Hash, tint: "bg-fuchsia-500/12 text-fuchsia-700 dark:text-fuchsia-300" },
  confluence: { icon: BookOpen, tint: "bg-blue-500/12 text-blue-700 dark:text-blue-300" },
  jira: { icon: SquareCheckBig, tint: "bg-sky-500/12 text-sky-700 dark:text-sky-300" },
  github: { icon: GitBranch, tint: "bg-neutral-500/12 text-neutral-700 dark:text-neutral-300" },
  "gitlab-handbook": { icon: BookOpen, tint: "bg-orange-500/12 text-orange-700 dark:text-orange-300" },
  kayzen: { icon: Database, tint: "bg-amber-500/15 text-amber-700 dark:text-amber-300" },
};

export function IntegrationIcon({ type, className }: { type: string; className?: string }) {
  const { icon: Icon, tint } = ICONS[type] ?? { icon: Database, tint: "bg-surface-3 text-muted" };
  return (
    <span aria-hidden className={cn("flex size-10 shrink-0 items-center justify-center rounded-xl", tint, className)}>
      <Icon className="size-5" />
    </span>
  );
}

const STATUS: Record<ConnectorStatus, { label: string; className: string }> = {
  connected: { label: "Connected", className: "bg-ok-soft text-ok" },
  syncing: { label: "Syncing", className: "bg-accent-soft text-accent" },
  failed: { label: "Sync failed", className: "bg-danger-soft text-danger" },
  needs_authorization: { label: "Finish connecting", className: "bg-warn-soft text-warn" },
  reauthorization_required: { label: "Reconnect needed", className: "bg-warn-soft text-warn" },
  disabled: { label: "Paused", className: "bg-surface-2 text-muted" },
};

export function ConnectorStatusBadge({ status }: { status: ConnectorStatus }) {
  const { label, className } = STATUS[status];
  return (
    <span className={cn("inline-flex shrink-0 items-center gap-1.5 rounded-full px-2.5 py-1 text-xs font-medium", className)}>
      {status === "syncing" ? <Loader2 className="size-3 animate-spin" aria-hidden /> : <span aria-hidden className="size-1.5 rounded-full bg-current" />}
      {label}
    </span>
  );
}
