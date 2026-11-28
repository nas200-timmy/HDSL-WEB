// /api/developer/* (DeveloperApiServlet) — the second factor: elevation,
// the developer password, agent grants and the emergency stop.

import { api, seg } from "../lib/http";
import { sealPassword } from "../lib/crypto";
import type { DeveloperStatus } from "./types";

export const developerApi = {
  status: () => api.get<DeveloperStatus>("api/developer/status"),

  elevate: async (password: string) =>
    api.post<{ elevated: true; expiresAt: string; token?: string }>(
      "api/developer/elevate", { password: await sealPassword(password) }),

  extend: () => api.post<{ elevated: true; expiresAt: string }>("api/developer/extend", {}),

  revoke: () => api.post<{ ok: boolean }>("api/developer/revoke", {}),

  /// `{adminPassword, password, confirm, currentDevPassword?}` — the panel
  /// password proves who is asking; `current` is required once one is set.
  setPassword: async (adminPassword: string, password: string, confirm: string,
                      currentDevPassword?: string) =>
    api.post<{ ok: boolean }>("api/developer/password", {
      adminPassword: await sealPassword(adminPassword),
      password: await sealPassword(password),
      confirm: await sealPassword(confirm),
      ...(currentDevPassword ? { currentDevPassword: await sealPassword(currentDevPassword) } : {}),
    }),

  clearPassword: async (adminPassword: string, currentDevPassword: string) =>
    api.post<{ ok: boolean }>("api/developer/password/clear", {
      adminPassword: await sealPassword(adminPassword),
      currentDevPassword: await sealPassword(currentDevPassword),
    }),

  setWebShell: (enabled: boolean) =>
    api.post<{ ok: boolean }>("api/developer/web-shell", { enabled }),

  agentPassword: () => api.get<Record<string, unknown>>("api/developer/agent-password"),

  setAgentPassword: async (password: string, scopes?: string[]) =>
    api.post<Record<string, unknown>>("api/developer/agent-password", {
      password: await sealPassword(password),
      ...(scopes ? { scopes } : {}),
    }),

  clearAgentPassword: () => api.post<{ ok: boolean }>("api/developer/agent-password/clear", {}),

  agentGrants: () =>
    api.get<{ grants: Record<string, unknown>[] }>("api/developer/agent-grants"),

  revokeAgentGrant: (id: string) =>
    api.del<{ ok: boolean }>(`api/developer/agent-grants/${seg(id)}`),
};
