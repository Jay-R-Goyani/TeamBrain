import { createContext, useContext } from "react";
import type { User } from "oidc-client-ts";

export type AuthState = {
  user: User | null;
  ready: boolean;
  signingOut: boolean;
  signIn: (returnTo?: string) => Promise<void>;
  signOut: () => Promise<void>;
  /** Why the last sign-in or sign-out couldn't start (Keycloak unreachable), if it failed. */
  authError: string | null;
  /** The session ended on its own (tokens expired and couldn't be renewed), not by signing out. */
  sessionExpired: boolean;
};

export const AuthContext = createContext<AuthState | null>(null);

export function useAuth() {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error("useAuth outside AuthProvider");
  return ctx;
}
