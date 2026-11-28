import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useState,
  type ReactNode,
} from "react";
import { instancesApi } from "../api";
import type { DshInstance } from "../api/types";
import { useAsync } from "../lib/hooks";
import { errorMessage } from "../lib/http";
import { httpUrl } from "../lib/base";
import { useEvents } from "./events";
import { useToast } from "./toast";

const STORAGE_KEY = "hdsl.currentInstance";

interface CurrentInstanceValue {
  instances: DshInstance[];
  current: DshInstance | null;
  loading: boolean;
  busy: "launch" | "stop" | null;
  refresh: () => Promise<void>;
  select: (id: string) => void;
  launch: () => Promise<void>;
  stop: () => Promise<void>;
  open: () => void;
  runningCount: number;
}

const CurrentInstanceContext = createContext<CurrentInstanceValue | null>(null);

/// The "current instance" the launcher is about: selected explicitly, else the
/// first running one, else the first instance. Mirrors the desktop launcher's
/// single current-instance concept so the sidebar and launch pane agree.
export function CurrentInstanceProvider({ children }: { children: ReactNode }) {
  const toast = useToast();
  const { on } = useEvents();
  const [selected, setSelected] = useState(() => localStorage.getItem(STORAGE_KEY) ?? "");
  const [busy, setBusy] = useState<"launch" | "stop" | null>(null);
  const instances = useAsync(() => instancesApi.list().then((r) => r.instances), []);

  const list = instances.data ?? [];
  const current = useMemo(() => {
    return (
      list.find((item) => item.id === selected) ??
      list.find((item) => item.state === "RUNNING") ??
      list[0] ??
      null
    );
  }, [list, selected]);

  useEffect(() => {
    if (!current) return;
    if (current.id !== selected) {
      setSelected(current.id);
      localStorage.setItem(STORAGE_KEY, current.id);
    }
  }, [current, selected]);

  useEffect(
    () =>
      on((event) => {
        const type = String(event.type ?? "");
        if (type === "instance-state" || type.startsWith("instance-")) void instances.refresh();
      }),
    [on, instances.refresh],
  );

  const select = useCallback((id: string) => {
    setSelected(id);
    localStorage.setItem(STORAGE_KEY, id);
  }, []);

  const launch = useCallback(async () => {
    if (!current) return;
    setBusy("launch");
    try {
      await instancesApi.launch(current.id);
      await instances.refresh();
      toast.push(`${current.name} 正在启动`, "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  }, [current, instances.refresh, toast]);

  const stop = useCallback(async () => {
    if (!current) return;
    setBusy("stop");
    try {
      await instancesApi.stop(current.id);
      await instances.refresh();
      toast.push(`${current.name} 正在停止`, "info");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setBusy(null);
    }
  }, [current, instances.refresh, toast]);

  const open = useCallback(() => {
    if (!current) return;
    window.open(current.url ?? httpUrl(`i/${encodeURIComponent(current.id)}/`), "_blank", "noopener");
  }, [current]);

  const value = useMemo<CurrentInstanceValue>(
    () => ({
      instances: list,
      current,
      loading: instances.loading,
      busy,
      refresh: instances.refresh,
      select,
      launch,
      stop,
      open,
      runningCount: list.filter((item) => item.state === "RUNNING").length,
    }),
    [list, current, instances.loading, instances.refresh, busy, select, launch, stop, open],
  );

  return (
    <CurrentInstanceContext.Provider value={value}>{children}</CurrentInstanceContext.Provider>
  );
}

export function useCurrentInstance(): CurrentInstanceValue {
  const value = useContext(CurrentInstanceContext);
  if (!value) throw new Error("useCurrentInstance must be used inside CurrentInstanceProvider");
  return value;
}
