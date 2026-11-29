import { UserManager, WebStorageStateStore } from "oidc-client-ts";

// Authorization code flow with PKCE against Keycloak. The browser never sees a client secret, and
// the tenant comes from the token (the API ignores anything else), so there's nothing to pick here.
export const userManager = new UserManager({
  authority: import.meta.env.VITE_OIDC_AUTHORITY ?? "http://localhost:18080/realms/teambrain",
  client_id: import.meta.env.VITE_OIDC_CLIENT_ID ?? "teambrain-web",
  redirect_uri: `${window.location.origin}/auth/callback`,
  post_logout_redirect_uri: `${window.location.origin}/`,
  response_type: "code",
  scope: "openid profile email",
  automaticSilentRenew: true,
  // tab-scoped: closing the tab ends the session in this browser
  userStore: new WebStorageStateStore({ store: window.sessionStorage }),
});
