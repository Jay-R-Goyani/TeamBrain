import { ShieldAlert } from "lucide-react";
import type { ReactNode } from "react";
import { ApiError } from "@/api/client";
import { useMe } from "@/api/hooks";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { ErrorState } from "@/components/States";
import { useAuth } from "./context";

/**
 * Signed in *and* known to TeamBrain. The API decides the tenant from the token; a valid
 * Keycloak login that maps to no active TeamBrain user gets an access-denied page, not an app.
 */
export function RequireUser({ children }: { children: ReactNode }) {
  const { user, ready, signingOut, signIn, signOut, authError, sessionExpired } = useAuth();
  const me = useMe(!!user);

  if (signingOut) {
    return <p role="status" className="p-10 text-center text-muted">Signing you out…</p>;
  }
  if (!ready || (user && me.isPending)) {
    return (
      <div className="mx-auto max-w-xl space-y-3 p-10" aria-busy>
        <Skeleton className="h-8 w-40" />
        <Skeleton className="h-12 w-full" />
      </div>
    );
  }
  if (!user) {
    return (
      <div className="flex min-h-screen items-center justify-center px-6">
        <div className="max-w-lg text-center">
          {sessionExpired && (
            <p role="alert" className="mb-8 rounded-2xl border border-warn/30 bg-warn-soft px-5 py-4 text-sm text-warn">
              <strong className="font-semibold">Your session expired.</strong> Sign in again to continue where you left off.
            </p>
          )}
          <img src="/favicon.svg" alt="" className="mx-auto mb-8 size-12" />
          <h1 className="text-[32px] font-semibold leading-tight tracking-tight">Your company's knowledge, one question away</h1>
          <p className="mt-4 text-lg text-muted">
            TeamBrain searches your company's documents, wikis, tickets and chats, and answers your questions with links to
            the sources.
          </p>
          <ul className="mx-auto mt-8 max-w-sm space-y-2 text-left text-[15px]">
            <li className="flex gap-3"><span aria-hidden className="text-accent">✓</span> Ask in plain language, follow up like a conversation</li>
            <li className="flex gap-3"><span aria-hidden className="text-accent">✓</span> Every answer shows where it came from</li>
            <li className="flex gap-3"><span aria-hidden className="text-accent">✓</span> You only ever see what you already have access to</li>
          </ul>
          <Button variant="ink" className="mt-10 h-12 rounded-full px-8 text-base" onClick={() => signIn()}>
            Sign in with your company account
          </Button>
          {authError && (
            <p role="alert" className="mt-4 text-sm text-danger">
              {authError}
            </p>
          )}
        </div>
      </div>
    );
  }
  if (me.error) {
    if (me.error instanceof ApiError && me.error.status === 403) {
      return (
        <div className="flex min-h-screen items-center justify-center px-6">
          <div className="max-w-md text-center">
            <ShieldAlert className="mx-auto size-10 text-warn" aria-hidden />
            <h1 className="mt-4 text-xl font-semibold">No TeamBrain access</h1>
            <p className="mt-2 text-muted">
              You're signed in as {user.profile.email ?? user.profile.preferred_username}, but that account isn't an active
              TeamBrain user. Ask your administrator to add you.
            </p>
            <Button className="mt-6" onClick={() => signOut()}>
              Sign out
            </Button>
          </div>
        </div>
      );
    }
    return <ErrorState error={me.error} onRetry={() => me.refetch()} />;
  }
  return <>{children}</>;
}
