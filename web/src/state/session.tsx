// The signed-in user. Booted from /api/auth/whoami; a 401 anywhere in the
// API layer clears it and the shell falls back to the login route.

import React, { createContext, useCallback, useContext, useEffect, useState } from "react";
import { authApi } from "../api";
import { ApiError, onUnauthorized } from "../lib/http";

export interface SessionState {
  username: string | null;
  setupRequired: boolean;
  loading: boolean;
  login: (username: string, password: string) => Promise<void>;
  setup: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  refresh: () => Promise<void>;
}

const SessionContext = createContext<SessionState | null>(null);

export function SessionProvider({ children }: { children: React.ReactNode }) {
  const [username, setUsername] = useState<string | null>(null);
  const [setupRequired, setSetupRequired] = useState(false);
  const [loading, setLoading] = useState(true);

  const refresh = useCallback(async () => {
    try {
      const status = await authApi.status();
      setSetupRequired(status.setupRequired);
      if (status.setupRequired) {
        setUsername(null);
        return;
      }
      const me = await authApi.whoami();
      setUsername(me.username);
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) {
        setUsername(null);
      } else {
        // The server may still be booting; the caller sees "loading" until
        // a retry succeeds.
        setUsername(null);
      }
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void refresh();
    return onUnauthorized(() => setUsername(null));
  }, [refresh]);

  const login = useCallback(async (name: string, password: string) => {
    const answer = await authApi.login(name, password);
    setUsername(answer.username);
  }, []);

  const setup = useCallback(async (name: string, password: string) => {
    const answer = await authApi.setup(name, password);
    setSetupRequired(false);
    setUsername(answer.username);
  }, []);

  const logout = useCallback(async () => {
    try {
      await authApi.logout();
    } finally {
      setUsername(null);
    }
  }, []);

  return (
    <SessionContext.Provider
      value={{ username, setupRequired, loading, login, setup, logout, refresh }}
    >
      {children}
    </SessionContext.Provider>
  );
}

export function useSession(): SessionState {
  const state = useContext(SessionContext);
  if (!state) throw new Error("useSession outside SessionProvider");
  return state;
}
