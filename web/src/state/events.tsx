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
import { ChatChannel } from "../lib/crypto";
import { setChatChannel } from "../api/chat";
import { EventGateway, type BusEvent, type BusListener } from "../lib/ws";
import { useSession } from "./session";
import type { TaskInfo } from "../api/types";

interface EventValue {
  connected: boolean;
  gateway: EventGateway;
  tasks: Map<string, TaskInfo>;
  on: (listener: BusListener) => () => void;
  onChat: (listener: BusListener) => () => void;
}

const EventContext = createContext<EventValue | null>(null);

export function EventProvider({ children }: { children: ReactNode }) {
  const { username } = useSession();
  const gatewayRef = useRef<EventGateway | null>(null);
  if (!gatewayRef.current) gatewayRef.current = new EventGateway();
  const gateway = gatewayRef.current;
  const [connected, setConnected] = useState(false);
  const [tasks, setTasks] = useState<Map<string, TaskInfo>>(new Map());

  useEffect(() => gateway.onStatus(setConnected), [gateway]);

  useEffect(() => {
    if (!username) {
      gateway.close();
      setChatChannel(null);
      return;
    }
    gateway.connect();
    void gateway.enableChat(async () => {
      const channel = await ChatChannel.open();
      setChatChannel(channel);
      return channel;
    });
    const off = gateway.on((event: BusEvent) => {
      if (event.type !== "task") return;
      const taskId = typeof event.taskId === "string" ? event.taskId : "";
      if (!taskId) return;
      const task: TaskInfo = {
        id: taskId,
        kind: typeof event.kind === "string" ? event.kind : "task",
        state: typeof event.state === "string" ? event.state : "running",
        message: typeof event.message === "string" ? event.message : null,
        fraction: typeof event.fraction === "number" ? event.fraction : -1,
        stage: typeof event.stage === "string" ? event.stage : null,
        stageFraction: typeof event.stageFraction === "number" ? event.stageFraction : undefined,
        error: typeof event.error === "string" ? event.error : null,
        instance: typeof event.instance === "string" ? event.instance : null,
        approval: (event.approval as TaskInfo["approval"]) ?? null,
      };
      setTasks((current) => {
        const next = new Map(current);
        next.set(taskId, task);
        return next;
      });
    });
    return () => {
      off();
      gateway.close();
      setChatChannel(null);
    };
  }, [gateway, username]);

  const on = useCallback((listener: BusListener) => gateway.on(listener), [gateway]);
  const onChat = useCallback((listener: BusListener) => gateway.onChat(listener), [gateway]);

  const value = useMemo(
    () => ({ connected, gateway, tasks, on, onChat }),
    [connected, gateway, tasks, on, onChat],
  );

  return <EventContext.Provider value={value}>{children}</EventContext.Provider>;
}

export function useEvents(): EventValue {
  const value = useContext(EventContext);
  if (!value) throw new Error("useEvents must be used inside EventProvider");
  return value;
}
