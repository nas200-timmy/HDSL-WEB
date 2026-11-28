import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { developerApi } from "../api";
import type { DeveloperStatus } from "../api/types";
import { onElevationRequired } from "../lib/http";
import { errorMessage } from "../lib/http";
import { useSession } from "./session";
import { useToast } from "./toast";

interface DeveloperValue {
  status: DeveloperStatus | null;
  loading: boolean;
  refresh: () => Promise<void>;
  elevate: (password: string) => Promise<void>;
  extend: () => Promise<void>;
  revoke: () => Promise<void>;
  askElevation: (reason?: string) => void;
  elevationPrompt: string | null;
  closePrompt: () => void;
}

const DeveloperContext = createContext<DeveloperValue | null>(null);

export function DeveloperProvider({ children }: { children: ReactNode }) {
  const { username } = useSession();
  const toast = useToast();
  const [status, setStatus] = useState<DeveloperStatus | null>(null);
  const [loading, setLoading] = useState(false);
  const [elevationPrompt, setElevationPrompt] = useState<string | null>(null);

  const refresh = useCallback(async () => {
    try {
      setLoading(true);
      setStatus(await developerApi.status());
    } catch {
      setStatus(null);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (username) void refresh();
    else setStatus(null);
  }, [username, refresh]);

  useEffect(
    () => onElevationRequired(() => setElevationPrompt("这项操作需要开发者权限，请先输入开发者密码。")),
    [],
  );

  const elevate = useCallback(
    async (password: string) => {
      await developerApi.elevate(password);
      await refresh();
      setElevationPrompt(null);
      toast.push("已进入开发者模式，有效期 30 分钟", "success");
    },
    [refresh, toast],
  );

  const extend = useCallback(async () => {
    try {
      await developerApi.extend();
      await refresh();
      toast.push("开发者模式已延长", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  }, [refresh, toast]);

  const revoke = useCallback(async () => {
    try {
      await developerApi.revoke();
      await refresh();
      toast.push("已退出开发者模式", "info");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  }, [refresh, toast]);

  const value = useMemo<DeveloperValue>(
    () => ({
      status,
      loading,
      refresh,
      elevate,
      extend,
      revoke,
      askElevation: (reason?: string) =>
        setElevationPrompt(reason ?? "这项操作需要开发者权限，请先输入开发者密码。"),
      elevationPrompt,
      closePrompt: () => setElevationPrompt(null),
    }),
    [status, loading, refresh, elevate, extend, revoke, elevationPrompt],
  );

  return <DeveloperContext.Provider value={value}>{children}</DeveloperContext.Provider>;
}

export function useDeveloper(): DeveloperValue {
  const value = useContext(DeveloperContext);
  if (!value) throw new Error("useDeveloper must be used inside DeveloperProvider");
  return value;
}
