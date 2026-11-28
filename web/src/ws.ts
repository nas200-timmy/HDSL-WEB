// ---------------------------------------------------------------------------
// /ws event gateway client. The server speaks JSON text frames:
//   client → {"type":"subscribe","topics":["instances","tasks","chat:<id>"]}
//   client → {"type":"unsubscribe","topics":[...]}
//   server → {"topic":"<topic>", ...event payload}
// Subscribe without topics (the initial state) means "everything".
// ---------------------------------------------------------------------------

import { wsUrl } from "./api";
import { decryptEnvelope, openChatChannel, type ChatChannel } from "./chatCrypto";

export interface WsEvent {
  topic: string;
  [key: string]: unknown;
}

type Listener = (event: WsEvent) => void;

export class WsClient {
  private socket: WebSocket | null = null;
  private listeners = new Map<string, Set<Listener>>();
  private anyListeners = new Set<Listener>();
  private topics = new Set<string>();
  private explicit = false;
  private retryDelay = 1000;
  private closed = false;
  private openHandlers = new Set<() => void>();
  private channel: ChatChannel | null = null;
  private helloSent = false;
  private refreshing = false;

  /** Enables the encrypted chat channel (docs/chat.md §11). */
  enableChatChannel(): void {
    void this.refreshChannel();
  }

  private async refreshChannel(): Promise<void> {
    if (this.refreshing) return;
    this.refreshing = true;
    try {
      this.channel = await openChatChannel();
      this.helloSent = false;
      this.sendHello();
    } catch {
      // channel unavailable: chat events stay hidden, REST chat still works
    } finally {
      this.refreshing = false;
    }
  }

  private sendHello(): void {
    if (!this.channel || this.helloSent) return;
    if (this.socket?.readyState === WebSocket.OPEN) {
      this.socket.send(JSON.stringify({ type: "chat-hello", channelId: this.channel.id }));
      this.helloSent = true;
    }
  }

  connect(): void {
    if (this.closed || this.socket) return;
    const socket = new WebSocket(wsUrl("/ws"));
    this.socket = socket;
    socket.onopen = () => {
      this.retryDelay = 1000;
      if (this.explicit) {
        socket.send(JSON.stringify({ type: "subscribe", topics: [...this.topics] }));
      }
      this.sendHello();
      this.openHandlers.forEach((handler) => handler());
    };
    socket.onmessage = (message) => {
      try {
        const parsed = JSON.parse(String(message.data)) as WsEvent;
        if (parsed.type === "enc") {
          if (this.channel) {
            try {
              const payload = decryptEnvelope(this.channel, parsed as unknown as { n?: string; ct?: string }) as WsEvent;
              this.dispatch(typeof payload.topic === "string" ? payload.topic : "", payload);
            } catch {
              // undecryptable frame: drop silently
            }
          }
          return;
        }
        if (parsed.type === "error" && parsed.error === "chat_key_required") {
          // The channel the socket is bound to is gone; re-handshake.
          this.helloSent = false;
          void this.refreshChannel();
          return;
        }
        const topic = typeof parsed.topic === "string" ? parsed.topic : "";
        this.dispatch(topic, parsed);
      } catch {
        // malformed frame: ignore
      }
    };
    socket.onclose = () => {
      this.socket = null;
      if (!this.closed) {
        setTimeout(() => this.connect(), this.retryDelay);
        this.retryDelay = Math.min(this.retryDelay * 2, 15000);
      }
    };
    socket.onerror = () => socket.close();
  }

  close(): void {
    this.closed = true;
    this.socket?.close();
    this.socket = null;
  }

  onOpen(handler: () => void): () => void {
    this.openHandlers.add(handler);
    return () => this.openHandlers.delete(handler);
  }

  on(topic: string, listener: Listener): () => void {
    let set = this.listeners.get(topic);
    if (!set) {
      set = new Set();
      this.listeners.set(topic, set);
    }
    set.add(listener);
    this.addTopic(topic);
    return () => {
      set.delete(listener);
      if (set.size === 0) {
        this.listeners.delete(topic);
        this.removeTopic(topic);
      }
    };
  }

  onAny(listener: Listener): () => void {
    this.anyListeners.add(listener);
    return () => this.anyListeners.delete(listener);
  }

  private addTopic(topic: string): void {
    if (this.topics.has(topic)) return;
    this.topics.add(topic);
    if (!this.explicit) {
      // Leaving the "everything" default: replace with the explicit set.
      this.explicit = true;
      this.send({ type: "subscribe", topics: [...this.topics] });
    } else {
      this.send({ type: "subscribe", topics: [topic] });
    }
  }

  private removeTopic(topic: string): void {
    if (!this.topics.delete(topic)) return;
    if (this.topics.size === 0) {
      this.explicit = false;
      this.send({ type: "unsubscribe" });
    } else {
      this.send({ type: "unsubscribe", topics: [topic] });
    }
  }

  private send(payload: unknown): void {
    if (this.socket?.readyState === WebSocket.OPEN) {
      this.socket.send(JSON.stringify(payload));
    }
  }

  private dispatch(topic: string, event: WsEvent): void {
    this.listeners.get(topic)?.forEach((listener) => listener(event));
    this.anyListeners.forEach((listener) => listener(event));
  }
}

export const wsClient = new WsClient();
