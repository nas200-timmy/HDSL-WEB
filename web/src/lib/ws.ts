// Client of the /ws gateway. JSON text frames both ways:
//
//   → {"type":"subscribe","topics":[...]} / {"type":"unsubscribe","topics":[...]}
//   → {"type":"chat-hello","channelId":"…"}
//   ← bus payloads (instance-state / log / task / instance-* / chat-* …)
//   ← {"type":"enc", n, ct} for chat topics, encrypted with the bound channel
//
// A connection with no subscribe message receives everything, which is what
// the console keeps: one shared socket, dispatch by `type`.

import { wsUrl } from "./base";
import { ChatChannel, type ChatEnvelope } from "./crypto";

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
  private topics: string[] | null = null;
  private statusListeners = new Set<(connected: boolean) => void>();
  private connected = false;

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
    this.setConnected(false);
    this.ws?.close();
    this.ws = null;
  }

  isConnected(): boolean {
    return this.connected;
  }

  onStatus(listener: (connected: boolean) => void): () => void {
    this.statusListeners.add(listener);
    listener(this.connected);
    return () => this.statusListeners.delete(listener);
  }

  /// Replaces the subscription set (null/omitted = everything).
  subscribe(topics?: string[]): void {
    this.topics = topics && topics.length > 0 ? [...topics] : null;
    this.send({ type: "subscribe", ...(this.topics ? { topics: this.topics } : {}) });
  }

  on(listener: BusListener): () => void {
    this.listeners.add(listener);
    return () => this.listeners.delete(listener);
  }

  onChat(listener: BusListener): () => void {
    this.chatListeners.add(listener);
    return () => this.chatListeners.delete(listener);
  }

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
      if (!this.channel) this.channel = await this.channelOpener();
      this.send({ type: "chat-hello", channelId: this.channel.channelId });
    } catch {
      this.channel = null;
    } finally {
      this.helloInFlight = false;
    }
  }

  private setConnected(value: boolean): void {
    if (this.connected === value) return;
    this.connected = value;
    this.statusListeners.forEach((listener) => listener(value));
  }

  private open(): void {
    if (this.ws && (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)) return;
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
      this.setConnected(true);
      if (this.topics) this.send({ type: "subscribe", topics: this.topics });
      if (this.wantChat) {
        this.channel = null;
        void this.bindChatChannel();
      }
    };
    ws.onmessage = (event) => this.receive(typeof event.data === "string" ? event.data : "");
    ws.onclose = () => {
      if (this.ws === ws) this.ws = null;
      this.setConnected(false);
      if (!this.closedByCaller) this.scheduleReconnect();
    };
    ws.onerror = () => {
      /* onclose follows */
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
    if (this.ws && this.ws.readyState === WebSocket.OPEN) this.ws.send(JSON.stringify(message));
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
    if (type === "chat-hello-ok") return;
    if (type === "error") {
      if (event.message === "chat_key_required") {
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
        payload = JSON.parse(channel.decrypt(event as ChatEnvelope)) as BusEvent;
      } catch {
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
