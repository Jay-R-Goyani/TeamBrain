import { Activity, ArrowLeft, LayoutDashboard, LogOut, PlugZap, ScrollText, Users } from "lucide-react";
import { Suspense, type ReactNode } from "react";
import { Link, NavLink, Outlet, useLocation } from "react-router";
import { useMe } from "@/api/hooks";
import { useAuth } from "@/auth/context";
import { Logo } from "@/components/chat/Logo";
import { ErrorBoundary } from "@/components/ErrorBoundary";
import { EmptyState } from "@/components/States";
import { DemoBadge } from "@/components/ui/badge";
import { MenuContent, MenuItem, MenuRoot, MenuTrigger } from "@/components/ui/menu";
import { Skeleton } from "@/components/ui/skeleton";
import { cn, initials } from "@/lib/utils";

const NAV = [
  { to: "/admin", label: "Overview", icon: LayoutDashboard, end: true },
  { to: "/admin/connections", label: "Connections", icon: PlugZap, end: false },
  { to: "/admin/users", label: "Users & groups", icon: Users, end: false },
  { to: "/admin/activity", label: "Activity", icon: ScrollText, end: false },
  { to: "/admin/requests", label: "Requests", icon: Activity, end: false },
];

/** Workspace administration, kept apart from the employee chat. */
export function AdminLayout() {
  const { user, signOut } = useAuth();
  const me = useMe(!!user);
  const { pathname } = useLocation();
  const name = me.data?.displayName ?? user?.profile.name ?? "";

  if (me.data && !me.data.admin) {
    return (
      <EmptyState title="Workspace admins only">
        Ask an admin of your workspace for access.{" "}
        <Link to="/" className="text-accent underline underline-offset-2">
          Back to TeamBrain
        </Link>
      </EmptyState>
    );
  }

  return (
    <div className="flex min-h-dvh flex-col md:flex-row">
      <a href="#main" className="sr-only focus:not-sr-only focus:absolute focus:left-3 focus:top-3 focus:z-50 focus:rounded-lg focus:bg-surface focus:px-3 focus:py-2">
        Skip to content
      </a>
      <aside className="border-b border-border bg-sidebar md:w-60 md:shrink-0 md:border-b-0 md:border-r">
        <div className="flex h-14 items-center gap-2 px-5 font-semibold">
          <Logo className="size-6" /> TeamBrain <span className="font-normal text-muted">Admin</span>
          <MenuRoot>
            <MenuTrigger
              className="ml-auto flex size-8 items-center justify-center rounded-full bg-accent text-xs font-semibold text-accent-contrast"
              aria-label={`Account: ${name || "you"}`}
            >
              <span aria-hidden>{initials(name)}</span>
            </MenuTrigger>
            <MenuContent align="end" className="w-60">
              <div className="px-2.5 py-2 text-xs text-muted">{me.data?.email}</div>
              <MenuItem onSelect={() => signOut()}>
                <LogOut /> Sign out
              </MenuItem>
            </MenuContent>
          </MenuRoot>
        </div>
        <div className="px-5 pb-3">
          <p className="truncate text-sm font-medium">{me.data?.workspaceName || me.data?.tenant}</p>
          <p className="mt-0.5 flex items-center gap-1.5 text-xs text-muted">
            Workspace {me.data?.demo && <DemoBadge className="px-1.5 py-0 text-[10px]" />}
          </p>
        </div>
        <nav aria-label="Admin" className="flex gap-1 overflow-x-auto px-3 pb-3 md:flex-col">
          {NAV.map(({ to, label, icon: Icon, end }) => (
            <NavLink
              key={to}
              to={to}
              end={end}
              className={({ isActive }) =>
                cn("flex shrink-0 items-center gap-2.5 rounded-lg px-3 py-2 text-sm hover:bg-surface-3", isActive && "bg-surface-3 font-medium")
              }
            >
              <Icon className="size-4" /> {label}
            </NavLink>
          ))}
          <Link to="/" className="flex shrink-0 items-center gap-2.5 rounded-lg px-3 py-2 text-sm text-muted hover:bg-surface-3 md:mt-4">
            <ArrowLeft className="size-4" /> Back to chat
          </Link>
        </nav>
      </aside>
      <main id="main" className="min-w-0 flex-1">
        <div className="mx-auto max-w-5xl px-5 py-8 md:px-10">
          <ErrorBoundary resetKey={pathname}>
            {/* a page still loading keeps the admin navigation on screen */}
            <Suspense fallback={<div aria-busy><Skeleton className="h-64 rounded-2xl" /></div>}>
              <Outlet />
            </Suspense>
          </ErrorBoundary>
        </div>
      </main>
    </div>
  );
}

export function PageTitle({ title, description, children }: { title: string; description?: string; children?: ReactNode }) {
  return (
    <div className="mb-8 flex flex-wrap items-end justify-between gap-4">
      <div>
        <h1 className="text-2xl font-semibold tracking-tight">{title}</h1>
        {description && <p className="mt-1 text-muted">{description}</p>}
      </div>
      {children}
    </div>
  );
}
