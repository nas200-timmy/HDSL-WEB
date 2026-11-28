// Client of the /ws gateway (org.jackhuang.hmcl.web.ws.WsGateway). JSON text
// frames both ways:
//
//   → {"type":"subscribe","topics":[...]} / {"type":"unsubscribe","topics":[...]}
//   → {"type":"chat-hello","channelId":"…"}          (binds the chat key)
//   → {"type":"acp-start"|"acp-prompt"|"acp-cancel"|"acp-stop", …}
//   ← bus payloads: instance-state / log / task / instance-created /
//     instance-updated / instance-deleted / accounts-changed / acp-* …
//   ← {"type":"enc", n, ct}                          (chat topics, encrypted)
//   ← {"type":"error","message":"…"} / {"type":"chat-hello-ok"}
//
// A connection with no subscribe message receives everything, which is what
// the panel keeps: one shared socket, per-`type` dispatch, automatic
// reconnect with backoff, chat channel re-handshake on `chat_key_required`.

import { wsUrl } from "./base";
import { ChatChannel } from "./crypto";

export type BusEvent = Record<string, unknown> & { type?: string };
export type BusListener = (event: BusEvent) => void;

export class EventGateway {
  private ws: WebSocket | null = null;
  private listeners = new Set<BusListener>();
  private chatListeners = new Set<BusListener>();
  private reconnectDelay = 500;
  private reconnectTimer: number | null = null;
  private closedByCaller = false;
  private channel: ChatChannel | null = null;
  private channelOpener: (() => Promise<ChatChannel>) | null = null;
  private wantChat = false;
  private helloInFlight = false;
  /// Subscriptions to (re-)declare after a reconnect; null = everything.
  private topics: string[] | null = null;

  connect(): void {
    this.closedByCaller = false;
    this.open();
  }

  close(): void {
    this.closedByCaller = true;
    if (this.reconnectTimer !== null) {
      window.clearTimeout(this.reconnectTimer);
      this.reconnectTimer = null;
    }
    this.ws?.close();
    this.ws = null;
  }

  /// Replaces the subscription set (null/omitted = everything).
  subscribe(topics?: string[]): void {
    this.topics = topics && topics.length > 0 ? [...topics] : null;
    this.send({ type: "subscribe", ...(this.topics ? { topics: this.topics } : {}) });
  }

  unsubscribe(topics?: string[]): void {
    this.send({ type: "unsubscribe", ...(topics ? { topics } : {}) });
  }

  /// Listens to every plaintext bus payload. Returns an off function.
  on(listener: BusListener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  /// Listens to decrypted chat payloads only. Returns an off function.
  onChat(listener: BusListener): () => void {
    this.chatListeners.add(listener);
    return () => this.chatListeners.delete(listener);
  }

  /// Turns the chat plane on: opens a key channel (via the given opener, so
  /// the API layer stays injectable), binds it with `chat-hello` and keeps it
  /// bound across reconnects and `chat_key_required` answers.
  async enableChat(opener: () => Promise<ChatChannel>): Promise<void> {
    this.channelOpener = opener;
    this.wantChat = true;
    await this.bindChatChannel();
  }

  disableChat(): void {
    this.wantChat = false;
    this.channel = null;
    this.channelOpener = null;
  }

  sendAcp(message: BusEvent): void {
    this.send(message);
  }

  private async bindChatChannel(): Promise<void> {
    if (!this.wantChat || !this.channelOpener || this.helloInFlight) return;
    this.helloInFlight = true;
    try {
      if (!this.channel) {
        this.channel = await this.channelOpener();
      }
      this.send({ type: "chat-hello", channelId: this.channel.channelId });
    } catch {
      this.channel = null;
    } finally {
      this.helloInFlight = false;
    }
  }

  private open(): void {
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) {
      return;
    }
    let ws: WebSocket;
    try {
      ws = new WebSocket(wsUrl("ws"));
    } catch {
      this.scheduleReconnect();
      return;
    }
    this.ws = ws;
    ws.onopen = () => {
      this.reconnectDelay = 500;
      if (this.topics) {
        this.send({ type: "subscribe", topics: this.topics });
      }
      if (this.wantChat) {
        this.channel = null; // a new socket needs a freshly bound channel
        void this.bindChatChannel();
      }
    };
    ws.onmessage = (event) => this.receive(typeof event.data === "string" ? event.data : "");
    ws.onclose = () => {
      if (this.ws === ws) this.ws = null;
      if (!this.closedByCaller) this.scheduleReconnect();
    };
    ws.onerror = () => {
      // onclose follows; the reconnect lives there.
    };
  }

  private scheduleReconnect(): void {
    if (this.closedByCaller || this.reconnectTimer !== null) return;
    this.reconnectTimer = window.setTimeout(() => {
      this.reconnectTimer = null;
      this.open();
    }, this.reconnectDelay);
    this.reconnectDelay = Math.min(this.reconnectDelay * 2, 15000);
  }

  private send(message: unknown): void {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) {
      this.ws.send(JSON.stringify(message));
    }
  }

  private receive(raw: string): void {
    if (!raw) return;
    let event: BusEvent;
    try {
      event = JSON.parse(raw) as BusEvent;
    } catch {
      return;
    }
    const type = typeof event.type === "string" ? event.type : "";
    if (type === "chat-hello-ok") {
      return;
    }
    if (type === "error") {
      const message = typeof event.message === "string" ? event.message : "";
      if (message === "chat_key_required") {
        this.channel = null;
        void this.bindChatChannel();
      }
      return;
    }
    if (type === "enc") {
      const channel = this.channel;
      if (!channel) return;
      let payload: BusEvent;
      try {
        payload = JSON.parse(channel.decrypt(event as { n?: string; ct?: string })) as BusEvent;
      } catch {
        // The key went stale mid-frame; rebind and let the next one through.
        this.channel = null;
        void this.bindChatChannel();
        return;
      }
      this.chatListeners.forEach((listener) => listener(payload));
      this.listeners.forEach((listener) => listener(payload));
      return;
    }
    this.listeners.forEach((listener) => listener(event));
  }
}
