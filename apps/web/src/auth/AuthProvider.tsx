import { useCallback, useEffect, useMemo, useState, type ReactNode } from "react";
import type { User } from "oidc-client-ts";
import { AuthContext, type AuthState } from "./context";
import { userManager } from "./oidc";
import { renewSession } from "./renew";

export function AuthProvider({ children }: { children: ReactNode }) {
  const [user, setUser] = useState<User | null>(null);
  const [ready, setReady] = useState(false);
  const [signingOut, setSigningOut] = useState(false);
  const [authError, setAuthError] = useState<string | null>(null);
  const [sessionExpired, setSessionExpired] = useState(false);

  useEffect(() => {
    let live = true;
    // an expired token first gets a quiet renewal; only when that fails is the person signed out,
    // and told why rather than finding themselves back on the landing page
    const expire = async () => {
      const renewed = await renewSession();
      if (!live) return;
      if (renewed && !renewed.expired) {
        setUser(renewed);
        return;
      }
      setUser(null);
      setSessionExpired(true);
    };
    userManager
      .getUser()
      .then(async (u) => {
        if (u && !u.expired) setUser(u);
        else if (u?.refresh_token) await expire();
        else setUser(null);
      })
      // unreadable session storage: treat as signed out rather than loading forever
      .catch(() => setUser(null))
      .finally(() => live && setReady(true));
    const loaded = (u: User) => {
      setSessionExpired(false);
      setUser(u);
    };
    const gone = () => setUser(null);
    const expired = () => void expire();
    // automatic renewal failed: the current token may still be good, so wait for it to actually expire
    const renewFailed = () =>
      void userManager
        .getUser()
        .then((u) => (u && !u.expired ? undefined : expire()))
        .catch(() => expire());
    userManager.events.addUserLoaded(loaded);
    userManager.events.addUserUnloaded(gone);
    userManager.events.addAccessTokenExpired(expired);
    userManager.events.addSilentRenewError(renewFailed);
    return () => {
      live = false;
      userManager.events.removeUserLoaded(loaded);
      userManager.events.removeUserUnloaded(gone);
      userManager.events.removeAccessTokenExpired(expired);
      userManager.events.removeSilentRenewError(renewFailed);
    };
  }, []);

  const signIn = useCallback(async (returnTo?: string) => {
    setAuthError(null);
    setSessionExpired(false);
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
    () => ({ user, ready, signingOut, signIn, signOut, authError, sessionExpired }),
    [user, ready, signingOut, signIn, signOut, authError, sessionExpired],
  );
  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}
