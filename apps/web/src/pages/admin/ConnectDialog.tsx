import * as Dialog from "@radix-ui/react-dialog";
import { ExternalLink, ShieldCheck, X } from "lucide-react";
import { useId, useState, type FormEvent } from "react";
import { useConnect, type Field, type Integration } from "@/api/workspace";
import { Button } from "@/components/ui/button";
import { selectDefaults } from "./connectors";
import { IntegrationIcon } from "./parts";

const MODE_LABELS: Record<string, string> = {
  oauth: "Sign in with OAuth",
  api_token: "API token",
  token: "Bot token",
};

/** Explains a source, collects what it needs, creates it, then hands over to the provider's consent screen. */
export function ConnectDialog({ integration, onClose }: { integration: Integration; onClose: () => void }) {
  const connect = useConnect();
  const [mode, setMode] = useState(integration.authModes[0] ?? "");
  // a select shows its first option, so that's what gets sent unless someone picks another
  const [values, setValues] = useState<Record<string, string>>(() => selectDefaults(integration.fields));
  const fields = integration.fields.filter((f) => !f.mode || f.mode === mode);
  const oauth = mode === "oauth";
  const sample = integration.type === "kayzen";

  const submit = (e: FormEvent) => {
    e.preventDefault();
    const config: Record<string, unknown> = integration.authModes.length > 1 ? { authMode: mode } : {};
    const secrets: Record<string, string> = {};
    for (const f of fields) {
      const value = (values[f.key] ?? "").trim();
      if (!value) continue;
      if (f.secret) secrets[f.key] = value;
      else config[f.key] = f.type === "list" ? value.split(",").map((v) => v.trim()).filter(Boolean) : value;
    }
    connect.mutate(
      { type: integration.type, config, secrets },
      {
        onSuccess: (created) => {
          if (created.authorizeUrl) window.location.assign(created.authorizeUrl);
          else onClose();
        },
      },
    );
  };

  return (
    <Dialog.Root open onOpenChange={(open) => !open && onClose()}>
      <Dialog.Portal>
        <Dialog.Overlay className="fixed inset-0 z-50 bg-black/40" />
        <Dialog.Content className="fixed left-1/2 top-1/2 z-50 max-h-[90dvh] w-[calc(100%-2rem)] max-w-lg -translate-x-1/2 -translate-y-1/2 overflow-y-auto rounded-2xl bg-surface p-6 shadow-xl">
          <div className="flex items-start gap-3">
            <IntegrationIcon type={integration.type} />
            <div className="flex-1">
              <Dialog.Title className="text-lg font-semibold">Connect {integration.name}</Dialog.Title>
              <Dialog.Description className="mt-1 text-sm text-muted">{integration.description}</Dialog.Description>
            </div>
            <Dialog.Close className="rounded-lg p-1.5 text-muted hover:bg-surface-2" aria-label="Close">
              <X className="size-5" />
            </Dialog.Close>
          </div>

          <div className="mt-5 flex gap-3 rounded-xl bg-surface-2 px-4 py-3 text-sm">
            <ShieldCheck className="mt-0.5 size-4 shrink-0 text-ok" />
            <p>
              {sample
                ? "Loads the generated Kayzen Technology sample company: documents, tickets and chats with realistic permissions. It's labelled Demo everywhere and isn't real company data."
                : "Read-only. TeamBrain copies content and who can see it, and each person only ever finds what they could open in " +
                  integration.name +
                  " themselves."}
            </p>
          </div>

          <form onSubmit={submit} className="mt-5 space-y-4">
            {integration.authModes.length > 1 && (
              <fieldset>
                <legend className="mb-2 text-sm font-medium">How to connect</legend>
                <div className="flex flex-wrap gap-2">
                  {integration.authModes.map((m) => (
                    <label key={m} className="flex cursor-pointer items-center gap-2 rounded-full border border-border px-3 py-1.5 text-sm has-[:checked]:border-ink">
                      <input type="radio" name="mode" value={m} checked={mode === m} onChange={() => setMode(m)} className="accent-[var(--ink)]" />
                      {MODE_LABELS[m] ?? m}
                    </label>
                  ))}
                </div>
              </fieldset>
            )}
            {fields.map((f) => (
              <FieldInput key={f.key} field={f} value={values[f.key] ?? ""} onChange={(v) => setValues((all) => ({ ...all, [f.key]: v }))} />
            ))}
            {connect.error && (
              <p role="alert" className="rounded-xl bg-danger-soft px-4 py-3 text-sm text-danger">
                {connect.error.message}
              </p>
            )}
            <div className="flex justify-end gap-2 pt-2">
              <Button type="button" onClick={onClose}>
                Cancel
              </Button>
              <Button type="submit" variant="ink" disabled={connect.isPending}>
                {connect.isPending ? "Connecting…" : oauth ? <>Continue to {integration.name} <ExternalLink /></> : "Connect and sync"}
              </Button>
            </div>
            {oauth && (
              <p className="text-xs text-muted">
                You'll approve read-only access on {integration.name}'s own page, then come back here while the first sync runs.
              </p>
            )}
          </form>
        </Dialog.Content>
      </Dialog.Portal>
    </Dialog.Root>
  );
}

function FieldInput({ field: f, value, onChange }: { field: Field; value: string; onChange: (v: string) => void }) {
  // unique per dialog: two sources can both have a field called "baseUrl"
  const id = `${useId()}-${f.key}`;
  return (
    <div>
      <label htmlFor={id} className="mb-1.5 block text-sm font-medium">
        {f.label} {!f.required && <span className="font-normal text-muted">(optional)</span>}
      </label>
      {f.type === "select" ? (
        <select id={id} value={value} onChange={(e) => onChange(e.target.value)} className="h-10 w-full rounded-xl border border-border bg-surface px-3 text-sm">
          {f.options?.map((o) => (
            <option key={o}>{o}</option>
          ))}
        </select>
      ) : (
        <input
          id={id}
          type={f.secret ? "password" : "text"}
          autoComplete="off"
          required={f.required}
          value={value}
          placeholder={f.placeholder ?? (f.type === "list" ? "Comma-separated" : undefined)}
          onChange={(e) => onChange(e.target.value)}
          className="h-10 w-full rounded-xl border border-border bg-surface px-3 text-sm placeholder:text-muted focus:border-ink focus:outline-none"
        />
      )}
      {f.help && <p className="mt-1 text-xs text-muted">{f.help}</p>}
    </div>
  );
}
