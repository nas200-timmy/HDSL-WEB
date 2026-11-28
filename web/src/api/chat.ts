// /api/chat/* (ChatApiServlet). REST carries sessions, messages and
// attachments; the token stream rides the /ws gateway's `chat:<id>` topic and
// never comes back through here.
//
// ChatCryptoFilter wraps the whole JSON body when the `X-HDSL-Chat` header
// names a bound channel; without the header the request passes as plaintext
// (curl, the plain surface). This module uses the channel when the shell has
// one and falls back to plaintext otherwise.

import { apiFetch, seg } from "../lib/http";
import { ChatChannel } from "../lib/crypto";
import type { ChatSessionSummary } from "./types";

let channel: ChatChannel | null = null;

/// Installs the shell's bound channel (see EventGateway.enableChat).
export function setChatChannel(bound: ChatChannel | null): void {
  channel = bound;
}

export function chatChannel(): ChatChannel | null {
  return channel;
}

async function chatFetch<T>(path: string, method: string, body?: unknown): Promise<T> {
  const bound = channel;
  if (!bound || body === undefined) {
    return apiFetch<T>(path, {
      method,
      body,
      headers: bound && body === undefined ? { "X-HDSL-Chat": bound.channelId } : undefined,
    });
  }
  const envelope = bound.encrypt(JSON.stringify(body));
  const answer = await apiFetch<{ v?: string; n?: string; ct?: string } | T>(path, {
    method,
    headers: { "Content-Type": "application/json", "X-HDSL-Chat": bound.channelId },
    body: envelope,
  });
  if (answer && typeof answer === "object" && "ct" in (answer as object) && "n" in (answer as object)) {
    return JSON.parse(bound.decrypt(answer as { n?: string; ct?: string })) as T;
  }
  return answer as T;
}

export const chatApi = {
  sessions: (assistant?: string) =>
    chatFetch<{ sessions: ChatSessionSummary[] }>(
      `api/chat/sessions${assistant ? `?assistant=${seg(assistant)}` : ""}`, "GET"),

  createSession: (body: Record<string, unknown>) =>
    chatFetch<Record<string, unknown>>("api/chat/sessions", "POST", body),

  session: (id: string) =>
    chatFetch<Record<string, unknown>>(`api/chat/sessions/${seg(id)}`, "GET"),

  updateSession: (id: string, body: Record<string, unknown>) =>
    chatFetch<Record<string, unknown>>(`api/chat/sessions/${seg(id)}`, "PATCH", body),

  deleteSession: (id: string) =>
    chatFetch<{ ok: boolean }>(`api/chat/sessions/${seg(id)}`, "DELETE"),

  /// `{text, attachments?, model?, account?, requestId?, search?, searchProvider?}`
  send: (sessionId: string, body: Record<string, unknown>) =>
    chatFetch<Record<string, unknown>>(
      `api/chat/sessions/${seg(sessionId)}/messages`, "POST", body),

  regenerate: (sessionId: string, body: { nodeId: string; mode?: string; search?: boolean }) =>
    chatFetch<Record<string, unknown>>(
      `api/chat/sessions/${seg(sessionId)}/regenerate`, "POST", body),

  edit: (sessionId: string, nodeId: string, text: string) =>
    chatFetch<Record<string, unknown>>(
      `api/chat/sessions/${seg(sessionId)}/edit`, "POST", { nodeId, text }),

  cancelTurn: (turnId: string) =>
    chatFetch<{ ok: boolean }>(`api/chat/turns/${seg(turnId)}/cancel`, "POST", {}),

  forkSession: (sessionId: string, body: Record<string, unknown>) =>
    chatFetch<Record<string, unknown>>(`api/chat/sessions/${seg(sessionId)}/fork`, "POST", body),

  exportSession: (sessionId: string) =>
    chatFetch<Record<string, unknown>>(`api/chat/sessions/${seg(sessionId)}/export`, "GET"),

  deleteNode: (sessionId: string, nodeId: string) =>
    chatFetch<Record<string, unknown>>(
      `api/chat/sessions/${seg(sessionId)}/nodes/${seg(nodeId)}`, "DELETE"),

  switchVariant: (sessionId: string, nodeId: string, messageId: string) =>
    chatFetch<Record<string, unknown>>(
      `api/chat/sessions/${seg(sessionId)}/nodes/${seg(nodeId)}/variant`, "POST", { messageId }),

  models: () => chatFetch<Record<string, unknown>>("api/chat/models", "GET"),

  settings: () => chatFetch<Record<string, unknown>>("api/chat/settings", "GET"),

  updateSettings: (body: Record<string, unknown>) =>
    chatFetch<Record<string, unknown>>("api/chat/settings", "PUT", body),

  backups: () => chatFetch<Record<string, unknown>>("api/chat/backups", "GET"),

  backupNow: () => chatFetch<Record<string, unknown>>("api/chat/backup", "POST", {}),

  searchStatus: () => chatFetch<Record<string, unknown>>("api/chat/search/status", "GET"),

  attachmentUrl: (id: string) => `api/chat/attachments/${seg(id)}`,
};
