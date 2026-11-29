import { AlertTriangle, SearchX, ShieldAlert } from "lucide-react";
import type { ReactNode } from "react";
import { ApiError } from "@/api/client";
import { useAuth } from "@/auth/context";
import { Button } from "./ui/button";

export function EmptyState({ title, children, icon }: { title: string; children?: ReactNode; icon?: ReactNode }) {
  return (
    <div className="flex flex-col items-center gap-3 px-6 py-16 text-center">
      <div className="text-muted">{icon ?? <SearchX className="size-8" aria-hidden />}</div>
      <h2 className="text-base font-semibold">{title}</h2>
      {children && <div className="max-w-md text-sm text-muted">{children}</div>}
    </div>
  );
}

export function ErrorState({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  const { signIn } = useAuth();
  const status = error instanceof ApiError ? error.status : -1;
  const message =
    status === 401
      ? "Your session has ended. Sign in again to continue."
      : status === 0
      ? "TeamBrain can't be reached right now. Check your connection, then try again."
      : status === 429
        ? "You're sending requests faster than TeamBrain allows. Wait a minute, then try again."
        : status === 403
          ? "Your account doesn't have access to this."
          : "Something went wrong on our side. Try again; if it keeps happening, tell your TeamBrain admin.";
  return (
    <div role="alert" className="flex flex-col items-center gap-3 px-6 py-12 text-center">
      {status === 403 ? <ShieldAlert className="size-8 text-warn" aria-hidden /> : <AlertTriangle className="size-8 text-warn" aria-hidden />}
      <p className="max-w-md text-sm">{message}</p>
      {status === 401 ? (
        <Button size="sm" variant="primary" onClick={() => signIn()}>
          Sign in again
        </Button>
      ) : (
        onRetry &&
        status !== 403 && (
          <Button size="sm" onClick={onRetry}>
            Try again
          </Button>
        )
      )}
    </div>
  );
}
