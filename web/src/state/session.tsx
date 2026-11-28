import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { authApi } from "../api";
import { ApiError, onUnauthorized } from "../lib/http";
import { forgetPasswordKey } from "../lib/crypto";

interface SessionValue {
  ready: boolean;
  setupRequired: boolean;
  username: string | null;
  healthVersion: string | null;
  login: (username: string, password: string) => Promise<void>;
  setup: (username: string, password: string) => Promise<void>;
  logout: () => Promise<void>;
  refresh: () => Promise<void>;
}

const SessionContext = createContext<SessionValue | null>(null);

export function SessionProvider({ children }: { children: ReactNode }) {
  const [ready, setReady] = useState(false);
  const [setupRequired, setSetupRequired] = useState(false);
  const [username, setUsername] = useState<string | null>(null);
  const [healthVersion, setHealthVersion] = useState<string | null>(null);

  const load = useCallback(async () => {
    const [status, health] = await Promise.allSettled([authApi.status(), authApi.health()]);
    if (status.status === "fulfilled") {
      setSetupRequired(Boolean(status.value.setupRequired));
      if (!status.value.setupRequired) {
        try {
          const who = await authApi.whoami();
          setUsername(who.username);
        } catch (error) {
          if (!(error instanceof ApiError) || error.status !== 401) throw error;
          setUsername(null);
        }
      } else {
        setUsername(null);
      }
    }
    if (health.status === "fulfilled") setHealthVersion(health.value.version);
    setReady(true);
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  useEffect(
    () =>
      onUnauthorized(() => {
        setUsername(null);
        forgetPasswordKey();
      }),
    [],
  );

  const login = useCallback(async (name: string, password: string) => {
    const answer = await authApi.login(name, password);
    setUsername(answer.username);
    setSetupRequired(false);
  }, []);

  const setup = useCallback(async (name: string, password: string) => {
    const answer = await authApi.setup(name, password);
    setUsername(answer.username);
    setSetupRequired(false);
  }, []);

  const logout = useCallback(async () => {
    try {
      await authApi.logout();
    } finally {
      setUsername(null);
      forgetPasswordKey();
    }
  }, []);

  const value = useMemo<SessionValue>(
    () => ({
      ready,
      setupRequired,
      username,
      healthVersion,
      login,
      setup,
      logout,
      refresh: load,
    }),
    [ready, setupRequired, username, healthVersion, login, setup, logout, load],
  );

  return <SessionContext.Provider value={value}>{children}</SessionContext.Provider>;
}

export function useSession(): SessionValue {
  const value = useContext(SessionContext);
  if (!value) throw new Error("useSession must be used inside SessionProvider");
  return value;
}
