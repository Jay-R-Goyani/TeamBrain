import { useCallback, useEffect, useMemo, useState, type ReactNode } from "react";
import type { User } from "oidc-client-ts";
import { AuthContext, type AuthState } from "./context";
import { userManager } from "./oidc";


export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [ready, setReady] = useState(false);
  const [signingOut, setSigningOut] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);

  useEffect(() => {
    userManager
      .getUser()
      .then((u) => setUser(u && !u.expired ? u : null))
      // unreadable session storage: treat as signed out rather than loading forever
      .catch(() => setUser(null))
      .finally(() => setReady(true));
    const loaded = (u: User) => setUser(u);
    const gone = () => setUser(null);
    userManager.events.addUserLoaded(loaded);
    userManager.events.addUserUnloaded(gone);
    userManager.events.addAccessTokenExpired(gone);
    userManager.events.addSilentRenewError(gone);
    return () => {
      userManager.events.removeUserLoaded(loaded);
      userManager.events.removeUserUnloaded(gone);
      userManager.events.removeAccessTokenExpired(gone);
      userManager.events.removeSilentRenewError(gone);
    };
  }, []);

  const signIn = useCallback(async (returnTo?: string) => {
    setAuthError(null);
    try {
      await userManager.signinRedirect({ state: { returnTo: returnTo ?? window.location.pathname + window.location.search } });
    } catch {
      setAuthError("The sign-in service can't be reached. Try again in a moment.");
    }
  }, []);

  // stays "signing out" until the browser has left for Keycloak's logout page; showing a sign-in
  // button before that would let someone sign straight back in to the session being ended
  const signOut = useCallback(async () => {
    setSigningOut(true);
    try {
      await userManager.signoutRedirect();
    } catch {
      // Keycloak is unreachable: at least end the session in this browser
      await userManager.removeUser().catch(() => {});
      setUser(null);
      setSigningOut(false);
      setAuthError("You're signed out of TeamBrain here, but the sign-in service couldn't be reached to end your company session.");
    }
  }, []);

  const value = useMemo<AuthState>(
    () => ({ user, ready, signingOut, signIn, signOut, authError }),
    [user, ready, signingOut, signIn, signOut, authError],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
