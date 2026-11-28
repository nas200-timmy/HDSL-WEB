import { reactive } from "vue";
import { api, wsUrl, BASE } from "../api/client";

// The /ws event gateway: subscribe once, refresh interested stores on events.
// Plain reconnect loop with backoff; REST polling in each store is the
// fallback while the socket is down, so nothing depends on it.

interface Listener {
  (event: Record<string, unknown>): void;
}

const listeners = new Set<Listener>();

export function onEvent(listener: Listener): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export const events = reactive({
  connected: false,
});

let socket: WebSocket | null = null;
let retryDelay = 1000;
let stopped = false;

const TOPICS = ["instances", "tasks", "brands", "zcode", "system"];

function connect(): void {
  if (stopped) return;
  try {
    socket = new WebSocket(wsUrl("/ws"));
  } catch {
    scheduleRetry();
    return;
  }
  socket.onopen = () => {
    events.connected = true;
    retryDelay = 1000;
    socket?.send(JSON.stringify({ type: "subscribe", topics: TOPICS }));
  };
  socket.onmessage = (message) => {
    try {
      const event = JSON.parse(String(message.data)) as Record<string, unknown>;
      for (const listener of listeners) listener(event);
    } catch {
      // A malformed frame is noise, not a reason to tear down the socket.
    }
  };
  socket.onclose = () => {
    events.connected = false;
    socket = null;
    scheduleRetry();
  };
  socket.onerror = () => {
    socket?.close();
  };
}

function scheduleRetry(): void {
  if (stopped) return;
  setTimeout(connect, retryDelay);
  retryDelay = Math.min(retryDelay * 2, 15000);
}

export function startEvents(): void {
  stopped = false;
  connect();
}

export function stopEvents(): void {
  stopped = true;
  socket?.close();
  socket = null;
  events.connected = false;
}

// Terminal tickets return a root-relative ws path; the panel may also hand a
// full ws(s):// URL which must be used as-is.
export function ticketWsUrl(path: string): string {
  if (path.startsWith("ws://") || path.startsWith("wss://")) return path;
  const proto = location.protocol === "https:" ? "wss:" : "ws:";
  return proto + "//" + location.host + BASE + path;
}
