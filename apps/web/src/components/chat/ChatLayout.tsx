import * as Dialog from "@radix-ui/react-dialog";
import { PanelLeftOpen, SquarePen } from "lucide-react";
import { useState } from "react";
import { Link, Outlet, useLocation } from "react-router";
import { useMe } from "@/api/hooks";
import { useAuth } from "@/auth/context";
import { ErrorBoundary } from "@/components/ErrorBoundary";
import { DemoBadge } from "@/components/ui/badge";
import { cn } from "@/lib/utils";
import { Sidebar } from "./Sidebar";

const KEY = "teambrain.sidebar";

function savedOpen() {
  try {
    return localStorage.getItem(KEY) !== "closed";
  } catch {
    return true;
  }
}

/** The employee app: chat history on the left, the current page (chat, search, a document) on the right. */
export function ChatLayout() {
  const { user } = useAuth();
  const me = useMe(!!user);
  const [open, setOpen] = useState(savedOpen);
  const [drawer, setDrawer] = useState(false);
  const { pathname } = useLocation();

  const toggle = (next: boolean) => {
    setOpen(next);
    try {
      localStorage.setItem(KEY, next ? "open" : "closed");
    } catch {
      // private mode: the choice just isn't remembered
    }
  };

  return (
    <div className="flex h-dvh overflow-hidden">
      <a href="#main" className="sr-only focus:not-sr-only focus:absolute focus:left-3 focus:top-3 focus:z-50 focus:rounded-lg focus:bg-surface focus:px-3 focus:py-2">
        Skip to content
      </a>
      {open && (
        <aside className="hidden border-r border-border md:block" aria-label="Chats">
          <Sidebar onClose={() => toggle(false)} />
        </aside>
      )}
      <Dialog.Root open={drawer} onOpenChange={setDrawer}>
        <Dialog.Portal>
          <Dialog.Overlay className="fixed inset-0 z-40 bg-black/40 md:hidden" />
          <Dialog.Content aria-describedby={undefined} className="fixed inset-y-0 left-0 z-50 shadow-xl focus:outline-none md:hidden">
            <Dialog.Title className="sr-only">Chats</Dialog.Title>
            <Sidebar onClose={() => setDrawer(false)} onNavigate={() => setDrawer(false)} />
          </Dialog.Content>
        </Dialog.Portal>
      </Dialog.Root>

      <div className="flex min-w-0 flex-1 flex-col">
        <header className="flex h-14 shrink-0 items-center gap-1 px-3">
          <button onClick={() => setDrawer(true)} className="rounded-lg p-2 text-muted hover:bg-surface-2 md:hidden" aria-label="Open sidebar">
            <PanelLeftOpen className="size-5" />
          </button>
          {!open && (
            <button onClick={() => toggle(true)} className="hidden rounded-lg p-2 text-muted hover:bg-surface-2 md:block" aria-label="Open sidebar">
              <PanelLeftOpen className="size-5" />
            </button>
          )}
          <Link to="/" className={cn("rounded-lg p-2 text-muted hover:bg-surface-2", open && "md:hidden")} aria-label="New chat">
            <SquarePen className="size-5" />
          </Link>
          <span className="ml-1 text-[17px] font-semibold">TeamBrain</span>
          <span className="ml-auto flex items-center gap-2 text-sm text-muted">
            {me.data?.workspaceName || me.data?.tenant}
            {me.data?.demo && <DemoBadge />}
          </span>
        </header>
        <main id="main" className="flex min-h-0 flex-1 flex-col">
          <ErrorBoundary resetKey={pathname}>
            <Outlet />
          </ErrorBoundary>
        </main>
      </div>
    </div>
  );
}
