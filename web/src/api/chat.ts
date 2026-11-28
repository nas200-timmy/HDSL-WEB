// /api/chat/*. REST carries sessions, messages and attachments; the token
// stream rides the /ws gateway's `chat:<id>` topic. When a chat channel is
// bound, JSON bodies are encrypted and the channel id rides X-HDSL-Chat.

import { apiFetch, seg } from "../lib/http";
import { ChatChannel, type ChatEnvelope } from "../lib/crypto";
import type { ChatSession, ChatSessionSummary } from "./types";

let channel: ChatChannel | null = null;

export function setChatChannel(bound: ChatChannel | null): void {
  channel = bound;
}

export function chatChannel(): ChatChannel | null {
  return channel;
}

function isEnvelope(value: unknown): value is ChatEnvelope {
  return Boolean(value && typeof value === "object" && "ct" in value && "n" in value);
}

async function chatFetch<T>(path: string, method: string, body?: unknown): Promise<T> {
  const bound = channel;
  // With a bound channel the server wraps every JSON response, including GETs.
  // Without one it speaks plaintext, which the plain surface and curl rely on.
  if (!bound || body === undefined) {
    const answer = await apiFetch<ChatEnvelope | T>(path, {
      method,
      body,
      headers: bound ? { "X-HDSL-Chat": bound.channelId } : undefined,
      decodeBody: (payload) => (bound && isEnvelope(payload) ? JSON.parse(bound.decrypt(payload)) : payload),
    });
    if (bound && isEnvelope(answer)) return JSON.parse(bound.decrypt(answer)) as T;
    return answer as T;
  }
  const envelope = bound.encrypt(JSON.stringify(body));
  const answer = await apiFetch<ChatEnvelope | T>(path, {
    method,
    headers: { "Content-Type": "application/json", "X-HDSL-Chat": bound.channelId },
    body: envelope,
    decodeBody: (payload) => (isEnvelope(payload) ? JSON.parse(bound.decrypt(payload)) : payload),
  });
  if (isEnvelope(answer)) return JSON.parse(bound.decrypt(answer)) as T;
  return answer as T;
}

export interface ChatTurnOutcome {
  turnId: string;
  sessionId?: string;
  assistantNodeId?: string;
  [key: string]: unknown;
}

export const chatApi = {
  sessions: () => chatFetch<{ sessions: ChatSessionSummary[] }>("api/chat/sessions", "GET"),

  createSession: (body: Record<string, unknown> = {}) =>
    chatFetch<ChatSession>("api/chat/sessions", "POST", body),

  session: (id: string) => chatFetch<ChatSession>(`api/chat/sessions/${seg(id)}`, "GET"),

  updateSession: (id: string, body: Record<string, unknown>) =>
    chatFetch<ChatSession>(`api/chat/sessions/${seg(id)}`, "PATCH", body),

  deleteSession: (id: string) =>
    chatFetch<{ ok: boolean }>(`api/chat/sessions/${seg(id)}`, "DELETE"),

  send: (sessionId: string, body: Record<string, unknown>) =>
    chatFetch<ChatTurnOutcome>(`api/chat/sessions/${seg(sessionId)}/messages`, "POST", body),

  cancelTurn: (turnId: string) =>
    chatFetch<{ ok: boolean }>(`api/chat/turns/${seg(turnId)}/cancel`, "POST", {}),

  assistants: () =>
    chatFetch<{ assistants: { id: string; name?: string; model?: string | null; account?: string | null }[] }>(
      "api/chat/assistants",
      "GET",
    ),

  models: () => chatFetch<Record<string, unknown>>("api/chat/models", "GET"),

  settings: () => chatFetch<Record<string, unknown>>("api/chat/settings", "GET"),

  searchStatus: () => chatFetch<Record<string, unknown>>("api/chat/search/status", "GET"),

  uploadAttachment: (sessionId: string, file: File) => {
    const form = new FormData();
    form.append("file", file);
    return apiFetch<Record<string, unknown>>(
      `api/chat/attachments?sessionId=${encodeURIComponent(sessionId)}`,
      { method: "POST", body: form },
    );
  },

  attachmentUrl: (id: string) => `api/chat/attachments/${seg(id)}`,
};
