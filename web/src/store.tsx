// ---------------------------------------------------------------------------
// Panel-wide state: session, dsh instances, external (brand/zcode) instances,
// the selected "current instance" union, task progress and developer status.
// REST is the source of truth; /ws events trigger targeted refreshes.
// ---------------------------------------------------------------------------

import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { api, ApiError } from "./api";
import type {
  BrandInstance,
  DeveloperStatus,
  DshInstance,
  TaskInfo,
} from "./types";
import { wsClient, type WsEvent } from "./ws";

export interface InstanceRef {
  family: "dsh" | "brand" | "zcode";
  brand?: string;
  id: string;
  name: string;
  version: string;
  state: string;
  url?: string;
  kind?: string;
}

interface StoreShape {
  authReady: boolean;
  setupRequired: boolean;
  username: string | null;
  dshInstances: DshInstance[];
  externalInstances: BrandInstance[];
  tasks: TaskInfo[];
  current: InstanceRef | null;
  devStatus: DeveloperStatus | null;
  selectCurrent: (ref: InstanceRef | null) => void;
  refreshAuth: () => Promise<void>;
  refreshInstances: () => Promise<void>;
  refreshExternal: () => Promise<void>;
  refreshTasks: () => Promise<void>;
  refreshDevStatus: () => Promise<void>;
  launch: (ref: InstanceRef) => Promise<string | null>;
  stop: (ref: InstanceRef) => Promise<string | null>;
  setGuardMessage: (message: string | null) => void;
  guardMessage: string | null;
  logout: () => Promise<void>;
}

const StoreContext = createContext<StoreShape | null>(null);
export const useStore = () => {
  const store = useContext(StoreContext);
  if (!store) throw new Error("store missing");
  return store;
};

const SELECTED_KEY = "hdsl.selectedInstance";

function loadSelected(): { family: string; brand?: string; id: string } | null {
  try {
    const raw = localStorage.getItem(SELECTED_KEY);
    return raw ? (JSON.parse(raw) as { family: string; brand?: string; id: string }) : null;
  } catch {
    return null;
  }
}

function toRef(instance: DshInstance): InstanceRef {
  return {
    family: "dsh",
    id: instance.id,
    name: instance.name,
    version: instance.version,
    state: instance.state,
    url: instance.url,
  };
}

function brandToRef(instance: BrandInstance): InstanceRef {
  return {
    family: instance.brand === "zcode" ? "zcode" : "brand",
    brand: instance.brand,
    id: instance.id,
    name: instance.name,
    version: instance.version,
    state: instance.state,
    url: instance.url,
    kind: instance.kind,
  };
}

function running(state: string): boolean {
  const lower = state.toLowerCase();
  return lower === "running" || lower === "starting" || lower === "installing";
}

export function StoreProvider({ children }: { children: ReactNode }) {
  const [authReady, setAuthReady] = useState(false);
  const [setupRequired, setSetupRequired] = useState(false);
  const [username, setUsername] = useState<string | null>(null);
  const [dshInstances, setDshInstances] = useState<DshInstance[]>([]);
  const [externalInstances, setExternalInstances] = useState<BrandInstance[]>([]);
  const [tasks, setTasks] = useState<TaskInfo[]>([]);
  const [devStatus, setDevStatus] = useState<DeveloperStatus | null>(null);
  const [guardMessage, setGuardMessage] = useState<string | null>(null);
  const [selected, setSelected] = useState<{ family: string; brand?: string; id: string } | null>(loadSelected);
  const loggedIn = useRef(false);

  const refreshAuth = useCallback(async () => {
    try {
      const status = await api<{ setupRequired: boolean }>("/api/auth/status");
      setSetupRequired(status.setupRequired);
      if (status.setupRequired) {
        setUsername(null);
        loggedIn.current = false;
        return;
      }
      const who = await api<{ username: string }>("/api/auth/whoami");
      setUsername(who.username ?? null);
      loggedIn.current = true;
    } catch (error) {
      if (error instanceof ApiError && error.status === 401) {
        setUsername(null);
        loggedIn.current = false;
      }
    } finally {
      setAuthReady(true);
    }
  }, []);

  const refreshInstances = useCallback(async () => {
    try {
      const body = await api<{ instances: DshInstance[] }>("/api/instances");
      setDshInstances(body.instances ?? []);
      setGuardMessage(null);
    } catch (error) {
      if (error instanceof ApiError && error.code === "developer_elevation_required") {
        setGuardMessage("「全部 API」档需要开发者密码才能读取数据");
      }
    }
  }, []);

  // ZCode is its own servlet family (/api/zcode/*), not a Brand enum entry.
  const BRANDS = ["kimi", "opencode", "claude-web", "hermes", "pi-web", "octop", "qwen", "mimo", "minimax"];

  const refreshExternal = useCallback(async () => {
    const requests: (() => Promise<BrandInstance[]>)[] = BRANDS.map((brand) => async () => {
      const body = await api<{ instances: BrandInstance[] }>(`/api/brands/${brand}/instances`);
      return body.instances ?? [];
    });
    requests.push(async () => {
      const body = await api<{ instances: BrandInstance[] }>("/api/zcode/instances");
      return (body.instances ?? []).map((instance) => ({ ...instance, brand: "zcode" }));
    });
    const results = await Promise.allSettled(requests.map((fn) => fn()));
    const merged: BrandInstance[] = [];
    for (const result of results) {
      if (result.status === "fulfilled") merged.push(...result.value);
    }
    setExternalInstances(merged);
  }, []);

  const refreshTasks = useCallback(async () => {
    try {
      const body = await api<{ tasks: TaskInfo[] }>("/api/tasks");
      setTasks(body.tasks ?? []);
    } catch {
      // tasks are a convenience view; failures are not blocking
    }
  }, []);

  const refreshDevStatus = useCallback(async () => {
    try {
      setDevStatus(await api<DeveloperStatus>("/api/developer/status"));
    } catch {
      setDevStatus(null);
    }
  }, []);

  useEffect(() => {
    if (!loggedIn.current) return;
    void refreshInstances();
    void refreshExternal();
    void refreshTasks();
    void refreshDevStatus();
  }, [username, refreshInstances, refreshExternal, refreshTasks, refreshDevStatus]);

  // WS: instance state changes, task progress, brand state all arrive here.
  useEffect(() => {
    if (!username) return;
    wsClient.connect();
    const offAny = wsClient.onAny((event: WsEvent) => {
      const type = typeof event.type === "string" ? event.type : "";
      if (type === "instance-state" || type.startsWith("instance-")) {
        void refreshInstances();
      } else if (type === "task") {
        void refreshTasks();
      } else if (type === "accounts-changed" || type === "brand-state" || type === "brand-instances-changed") {
        void refreshExternal();
      } else if (event.topic === "brands" || event.topic === "zcode") {
        void refreshExternal();
      }
    });
    return () => offAny();
  }, [username, refreshInstances, refreshExternal, refreshTasks]);

  const current = useMemo<InstanceRef | null>(() => {
    if (!selected) return null;
    if (selected.family === "dsh") {
      const found = dshInstances.find((instance) => instance.id === selected.id);
      return found ? toRef(found) : null;
    }
    const found = externalInstances.find(
      (instance) => instance.id === selected.id && (selected.brand == null || instance.brand === selected.brand),
    );
    return found ? brandToRef(found) : null;
  }, [selected, dshInstances, externalInstances]);

  const selectCurrent = useCallback((ref: InstanceRef | null) => {
    if (ref == null) {
      setSelected(null);
      localStorage.removeItem(SELECTED_KEY);
      return;
    }
    const value = { family: ref.family, brand: ref.brand, id: ref.id };
    setSelected(value);
    localStorage.setItem(SELECTED_KEY, JSON.stringify(value));
  }, []);

  const launch = useCallback(async (ref: InstanceRef) => {
    const path =
      ref.family === "dsh"
        ? `/api/instances/${encodeURIComponent(ref.id)}/launch`
        : ref.family === "zcode"
          ? `/api/zcode/instances/${encodeURIComponent(ref.id)}/launch`
          : `/api/brands/${encodeURIComponent(ref.brand ?? "")}/instances/${encodeURIComponent(ref.id)}/launch`;
    try {
      await api(path, { method: "POST", body: {} });
      return null;
    } catch (error) {
      return error instanceof Error ? error.message : String(error);
    }
  }, []);

  const stop = useCallback(async (ref: InstanceRef) => {
    const path =
      ref.family === "dsh"
        ? `/api/instances/${encodeURIComponent(ref.id)}/stop`
        : ref.family === "zcode"
          ? `/api/zcode/instances/${encodeURIComponent(ref.id)}/stop`
          : `/api/brands/${encodeURIComponent(ref.brand ?? "")}/instances/${encodeURIComponent(ref.id)}/stop`;
    try {
      await api(path, { method: "POST", body: {} });
      return null;
    } catch (error) {
      return error instanceof Error ? error.message : String(error);
    }
  }, []);

  const logout = useCallback(async () => {
    try {
      await api("/api/auth/logout", { method: "POST", body: {} });
    } finally {
      wsClient.close();
      setUsername(null);
      loggedIn.current = false;
    }
  }, []);

  const value: StoreShape = {
    authReady,
    setupRequired,
    username,
    dshInstances,
    externalInstances,
    tasks,
    current,
    devStatus,
    guardMessage,
    setGuardMessage,
    selectCurrent,
    refreshAuth,
    refreshInstances,
    refreshExternal,
    refreshTasks,
    refreshDevStatus,
    launch,
    stop,
    logout,
  };
  return <StoreContext.Provider value={value}>{children}</StoreContext.Provider>;
}

export { toRef, brandToRef, running };
