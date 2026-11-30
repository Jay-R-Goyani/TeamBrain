import type { Field } from "@/api/workspace";

// The OAuth callback sends back a short reason ("authorization was not granted: access_denied"),
// sometimes with the provider's error code; say what it means instead.
const OAUTH_ERRORS: [RegExp, string][] = [
  [/access_denied|not granted/i, "access wasn't approved on the provider's page. Try again and choose Allow."],
  [/state|expired/i, "the sign-in took too long or was started in another tab. Start connecting again."],
  [/missing .*code/i, "the provider's answer was incomplete. Start connecting again."],
  [/invalid_client|unauthorized_client/i, "the provider rejected the app's client ID or secret. Check them and connect again."],
  [/invalid_grant/i, "the provider didn't accept the sign-in. Start connecting again."],
  [/server_error|temporarily_unavailable/i, "the provider had a problem. Try again in a few minutes."],
];

export function oauthError(reason: string) {
  const known = OAUTH_ERRORS.find(([re]) => re.test(reason));
  if (known) return `Connecting failed: ${known[1]}`;
  const text = reason.replace(/[<>]/g, "").trim().slice(0, 200).replace(/\.$/, "");
  return `Connecting failed${text ? ` (${text})` : ""}. Try connecting again; if it keeps failing, check the app's settings with the provider.`;
}

const COUNT_LABELS: [string, string][] = [
  ["created", "new"],
  ["updated", "updated"],
  ["deleted", "removed"],
  ["permissionsUpdated", "permission changes"],
  ["unchanged", "unchanged"],
  ["rejected", "rejected"],
];

export function runCounts(stats: Record<string, unknown> | null | undefined) {
  if (!stats) return "";
  return COUNT_LABELS.filter(([k]) => typeof stats[k] === "number" && (stats[k] as number) > 0)
    .map(([k, label]) => `${(stats[k] as number).toLocaleString()} ${label}`)
    .join(" · ");
}

/** A select shows its first option, so that is what a form sends unless someone picks another. */
export function selectDefaults(fields: Field[]): Record<string, string> {
  const out: Record<string, string> = {};
  for (const f of fields) if (f.type === "select" && f.options?.length) out[f.key] = f.options[0];
  return out;
}
