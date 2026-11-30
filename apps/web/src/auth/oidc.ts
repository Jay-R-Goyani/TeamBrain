import { UserManager, WebStorageStateStore } from "oidc-client-ts";

// Deployed images set these at container start in /config.js (see apps/web/docker), so one build
// serves every environment; the dev server falls back to the Vite variables, then to localhost.
declare global {
  interface Window {
    __TEAMBRAIN__?: { oidcAuthority?: string; oidcClientId?: string };
  }
}
const runtime = window.__TEAMBRAIN__ ?? {};

// Authorization code flow with PKCE against Keycloak. The browser never sees a client secret, and
// the tenant comes from the token (the API ignores anything else), so there's nothing to pick here.
export const userManager = new UserManager({
  authority: runtime.oidcAuthority || (import.meta.env.VITE_OIDC_AUTHORITY ?? "http://localhost:18080/realms/teambrain"),
  client_id: runtime.oidcClientId || (import.meta.env.VITE_OIDC_CLIENT_ID ?? "teambrain-web"),
  redirect_uri: `${window.location.origin}/auth/callback`,
  post_logout_redirect_uri: `${window.location.origin}/`,
  response_type: "code",
  scope: "openid profile email",
  automaticSilentRenew: true,
  // tab-scoped: closing the tab ends the session in this browser
  userStore: new WebStorageStateStore({ store: window.sessionStorage }),
});
