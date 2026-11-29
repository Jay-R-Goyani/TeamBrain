import type { HTMLAttributes } from "react";
import { cn } from "@/lib/utils";

export function Badge({ className, ...props }: HTMLAttributes<HTMLSpanElement>) {
  return (
    <span
      className={cn("inline-flex items-center gap-1 rounded-md bg-surface-2 px-2 py-0.5 text-xs font-medium text-muted", className)}
      {...props}
    />
  );
}

/** Shown wherever the workspace is a sample one, so its data is never mistaken for a real company's. */
export function DemoBadge({ className }: { className?: string }) {
  return (
    <Badge className={cn("bg-warn-soft text-warn", className)} title="This workspace holds generated sample data, not a real company's">
      Demo
    </Badge>
  );
}
