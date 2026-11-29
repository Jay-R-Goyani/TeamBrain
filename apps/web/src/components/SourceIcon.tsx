import { FileText, MessageSquare, SquareCheckBig, File } from "lucide-react";
import { documentKind } from "@/lib/sources";
import { cn } from "@/lib/utils";

const ICONS = { page: FileText, ticket: SquareCheckBig, chat: MessageSquare, file: File };

export function SourceIcon({ docType, className }: { docType?: string | null; className?: string }) {
  const Icon = ICONS[documentKind(docType)];
  return <Icon aria-hidden className={cn("size-4 shrink-0 text-muted", className)} />;
}
