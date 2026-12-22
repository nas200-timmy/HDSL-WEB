import { withBase } from "../../base";
import type { PiBootstrap, PiCommandResponse, PiSession } from "./types";

/// A small client for the panel-native Pi API.
///
/// It deliberately does not import the panel's store or its WebSocket: the
/// standalone page must be able to run without the panel SPA, and a 401 here
/// is handled as "go back to the panel login" rather than by loading the whole
/// application.

export class PiApiError extends Error {
  readonly status: number;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

/// The instance id from `/pi/<id>` (the panel mounts it at the root; a
/// subpath deployment is reflected in `__HDSL_BASE__`, not in the regex).
export function instanceIdFromPath(): string | null {
  const match = /\/pi\/([^/?#]+)/.exec(window.location.pathname);
  return match ? decodeURIComponent(match[1]) : null;
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const res = await fetch(withBase(path), {
    credentials: "same-origin",
    cache: "no-store",
    ...init,
    headers: {
      ...(init?.body ? { "Content-Type": "application/json" } : {}),
      ...(init?.headers ?? {}),
    },
  });
  if (res.status === 401) {
    const next = encodeURIComponent(window.location.pathname + window.location.search);
    window.location.href = withBase("/login") + "?next=" + next;
    throw new PiApiError(401, "登录已过期");
  }
  let body: unknown = null;
  try {
    const text = await res.text();
    if (text) body = JSON.parse(text);
  } catch {
    body = null;
  }
  if (!res.ok) {
    const message =
      body && typeof body === "object" && typeof (body as { error?: unknown }).error === "string"
        ? (body as { error: string }).error
        : `请求失败（HTTP ${res.status}）`;
    throw new PiApiError(res.status, message);
  }
  return body as T;
}

function post<T>(path: string, body: unknown): Promise<T> {
  return request<T>(path, { method: "POST", body: JSON.stringify(body) });
}

export const piApi = {
  bootstrap: (instance: string) =>
    request<PiBootstrap>(`/api/pi-native/${encodeURIComponent(instance)}/bootstrap`),

  sessions: (instance: string) =>
    request<PiSession[]>(`/api/pi-native/${encodeURIComponent(instance)}/sessions`),

  deleteSession: (instance: string, path: string) =>
    request<{ deleted: boolean; active: boolean; sessions: PiSession[] }>(
      `/api/pi-native/${encodeURIComponent(instance)}/sessions?path=${encodeURIComponent(path)}`,
      { method: "DELETE" },
    ),

  command: <T = unknown>(instance: string, command: Record<string, unknown>) =>
    post<PiCommandResponse<T>>(`/api/pi-native/${encodeURIComponent(instance)}/command`, command),

  stop: (instance: string) =>
    post<{ ok: boolean }>(`/api/pi-native/${encodeURIComponent(instance)}/stop`, {}),

  restart: (instance: string) =>
    post<PiBootstrap>(`/api/pi-native/${encodeURIComponent(instance)}/restart`, {}),

  defaultModel: (instance: string, provider: string, model: string) =>
    post<{ provider: string; model: string }>(
      `/api/pi-native/${encodeURIComponent(instance)}/default-model`,
      { provider, model },
    ),

  setProviderKey: (instance: string, provider: string, key: string) =>
    post<PiBootstrap>(`/api/pi-native/${encodeURIComponent(instance)}/auth`,
      { provider, key }),

  removeProvider: (instance: string, provider: string) =>
    request<PiBootstrap>(
      `/api/pi-native/${encodeURIComponent(instance)}/auth/${encodeURIComponent(provider)}`,
      { method: "DELETE" },
    ),

  addCustomProvider: (instance: string, body: Record<string, unknown>) =>
    post<PiBootstrap>(
      `/api/pi-native/${encodeURIComponent(instance)}/custom-provider`,
      body,
    ),

  setWorkspace: (instance: string, path: string) =>
    post<PiBootstrap>(`/api/pi-native/${encodeURIComponent(instance)}/workspace`, { path }),

  eventsUrl: (instance: string) =>
    withBase(`/api/pi-native/${encodeURIComponent(instance)}/events`),
};
