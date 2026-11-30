import type { User } from "oidc-client-ts";
import { userManager } from "./oidc";

let inflight: Promise<User | null> | null = null;

/**
 * Tries to get fresh tokens without leaving the page (the refresh token, when Keycloak issued one).
 * Callers that hit an expired session at the same moment share one attempt. Null: the session is over.
 */
export function renewSession(): Promise<User | null> {
  inflight ??= (async () => {
    const stored = await userManager.getUser();
    if (!stored) return null;
    return await userManager.signinSilent();
  })()
    .catch(() => null)
    .finally(() => {
      inflight = null;
    });
  return inflight;
}
