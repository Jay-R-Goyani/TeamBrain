import { CheckCircle2, ExternalLink, RefreshCw, TriangleAlert, X } from "lucide-react";
import { useState } from "react";
import { useSearchParams } from "react-router";
import {
  useAuthorize,
  useConnectors,
  useDisconnect,
  useIntegrations,
  useSetEnabled,
  useSyncNow,
  type Connector,
  type Integration,
} from "@/api/workspace";
import { ErrorState } from "@/components/States";
import { Button } from "@/components/ui/button";
import { Confirm } from "@/components/ui/confirm";
import { Skeleton } from "@/components/ui/skeleton";
import { relativeTime } from "@/lib/dates";
import { PageTitle } from "./AdminLayout";
import { ConnectDialog } from "./ConnectDialog";
import { ConnectorStatusBadge, IntegrationIcon } from "./parts";

export function ConnectionsPage() {
  const integrations = useIntegrations();
  const connectors = useConnectors();
  const [params, setParams] = useSearchParams();
  const [connecting, setConnecting] = useState<Integration | null>(null);
  const connectedTypes = new Set(connectors.data?.map((c) => c.type));
  // back from a provider's consent screen (the OAuth callback redirects here)
  const returned = params.get("connected") ? "ok" : params.get("error");

  return (
    <>
      <PageTitle
        title="Connections"
        description="Connect the tools your company works in. TeamBrain reads them, keeps them in sync and respects who can see what."
      />

      {returned && (
        <div
          role="status"
          className={
            returned === "ok"
              ? "mb-6 flex items-start gap-3 rounded-2xl bg-ok-soft px-5 py-4 text-sm text-ok"
              : "mb-6 flex items-start gap-3 rounded-2xl bg-danger-soft px-5 py-4 text-sm text-danger"
          }
        >
          {returned === "ok" ? <CheckCircle2 className="size-5 shrink-0" /> : <TriangleAlert className="size-5 shrink-0" />}
          <p className="flex-1">
            {returned === "ok" ? "Connected. The first sync has started; documents become searchable as they're indexed." : `Connecting failed: ${returned}`}
          </p>
          <button onClick={() => setParams({}, { replace: true })} aria-label="Dismiss" className="rounded p-0.5 hover:bg-black/5">
            <X className="size-4" />
          </button>
        </div>
      )}

      <section>
        <h2 className="mb-3 text-lg font-semibold">Your sources</h2>
        {connectors.isPending && <Skeleton className="h-24 rounded-2xl" />}
        {connectors.error && <ErrorState error={connectors.error} onRetry={() => connectors.refetch()} />}
        {connectors.data?.length === 0 && (
          <p className="rounded-2xl border border-dashed border-border px-6 py-8 text-center text-muted">
            Nothing connected yet. Pick a source below to get started.
          </p>
        )}
        <ul className="space-y-3">
          {connectors.data?.map((c) => (
            <ConnectorRow key={c.id} connector={c} />
          ))}
        </ul>
      </section>

      <section className="mt-12">
        <h2 className="mb-3 text-lg font-semibold">Add a source</h2>
        {integrations.error && <ErrorState error={integrations.error} onRetry={() => integrations.refetch()} />}
        <ul className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          {integrations.data?.map((i) => (
            <li key={i.type} className="flex flex-col rounded-2xl border border-border p-5">
              <div className="flex items-center gap-3">
                <IntegrationIcon type={i.type} />
                <h3 className="font-semibold">{i.name}</h3>
              </div>
              <p className="mt-3 flex-1 text-sm text-muted">{i.description}</p>
              <div className="mt-5">
                {connectedTypes.has(i.type) ? (
                  <span className="inline-flex items-center gap-1.5 text-sm text-ok">
                    <CheckCircle2 className="size-4" /> Connected
                  </span>
                ) : i.status === "available" ? (
                  <Button variant="ink" size="sm" className="rounded-full px-4" onClick={() => setConnecting(i)}>
                    Connect
                  </Button>
                ) : (
                  <span className="text-sm text-muted">{i.status === "coming_soon" ? "Coming soon" : "Not available on this server"}</span>
                )}
              </div>
            </li>
          ))}
        </ul>
      </section>

      {connecting && <ConnectDialog integration={connecting} onClose={() => setConnecting(null)} />}
    </>
  );
}

function ConnectorRow({ connector: c }: { connector: Connector }) {
  const sync = useSyncNow();
  const authorize = useAuthorize();
  const setEnabled = useSetEnabled();
  const disconnect = useDisconnect();
  const [confirming, setConfirming] = useState(false);
  const failed = sync.error ?? authorize.error ?? setEnabled.error ?? disconnect.error;
  const needsAuth = c.status === "needs_authorization" || c.status === "reauthorization_required";

  const reconnect = () => authorize.mutate(c.id, { onSuccess: (r) => window.location.assign(r.url) });

  if (disconnect.isPending) {
    return (
      <li className="flex items-center gap-4 rounded-2xl border border-border p-5 opacity-70" aria-busy>
        <IntegrationIcon type={c.type} />
        <p role="status" className="text-sm">
          Disconnecting {c.name}: removing {c.documents.live.toLocaleString()} documents from search. Large sources take a few
          minutes; you can leave this page.
        </p>
      </li>
    );
  }

  return (
    <li className="rounded-2xl border border-border p-5">
      <div className="flex flex-wrap items-center gap-4">
        <IntegrationIcon type={c.type} />
        <div className="min-w-0 flex-1">
          <div className="flex flex-wrap items-center gap-2">
            <h3 className="font-semibold">{c.name}</h3>
            <ConnectorStatusBadge status={c.status} />
          </div>
          {c.account && <p className="truncate text-sm text-muted">{c.account}</p>}
        </div>
        <div className="flex flex-wrap gap-2">
          {needsAuth ? (
            <Button size="sm" variant="ink" className="rounded-full px-4" onClick={reconnect} disabled={authorize.isPending}>
              <ExternalLink /> {c.status === "needs_authorization" ? "Finish connecting" : "Reconnect"}
            </Button>
          ) : (
            <Button size="sm" onClick={() => sync.mutate(c.id)} disabled={!c.enabled || c.status === "syncing" || sync.isPending}>
              <RefreshCw className={c.status === "syncing" ? "animate-spin" : undefined} /> {c.status === "syncing" ? "Syncing…" : "Sync now"}
            </Button>
          )}
          <Button size="sm" variant="ghost" onClick={() => setEnabled.mutate({ id: c.id, enabled: !c.enabled })} disabled={setEnabled.isPending}>
            {c.enabled ? "Pause" : "Resume"}
          </Button>
          <Button size="sm" variant="ghost" className="text-danger" onClick={() => setConfirming(true)}>
            Disconnect
          </Button>
        </div>
      </div>

      <dl className="mt-4 grid grid-cols-2 gap-x-6 gap-y-2 border-t border-border pt-4 text-sm sm:grid-cols-4">
        <Fact label="Searchable" value={c.documents.indexed.toLocaleString()} />
        <Fact label="Documents found" value={c.documents.live.toLocaleString()} />
        <Fact label="Last synced" value={relativeTime(c.lastSuccessAt)} />
        <Fact label="Couldn't index" value={c.documents.failed ? c.documents.failed.toLocaleString() : "None"} />
      </dl>
      {c.status === "failed" && c.lastError && (
        <p className="mt-3 rounded-xl bg-danger-soft px-4 py-3 text-sm text-danger">
          Last sync failed{c.consecutiveFailures > 1 ? ` ${c.consecutiveFailures} times in a row` : ""}: {c.lastError}
        </p>
      )}
      {c.status === "reauthorization_required" && c.lastError && (
        <p className="mt-3 rounded-xl bg-warn-soft px-4 py-3 text-sm text-warn">{c.lastError.replace(/^\w*Exception: /, "")}</p>
      )}
      {failed && (
        <p role="alert" className="mt-3 text-sm text-danger">
          {failed instanceof Error ? failed.message : "That didn't work."}
        </p>
      )}

      <Confirm
        open={confirming}
        onOpenChange={setConfirming}
        title={`Disconnect ${c.name}?`}
        action="Disconnect"
        onConfirm={() => disconnect.mutate(c.id)}
      >
        TeamBrain stops syncing it and removes its documents from search and answers. Nothing is deleted in {c.name} itself. You
        can connect it again later.
      </Confirm>
    </li>
  );
}

function Fact({ label, value }: { label: string; value: string }) {
  return (
    <div>
      <dt className="text-muted">{label}</dt>
      <dd className="font-medium">{value}</dd>
    </div>
  );
}
