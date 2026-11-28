import { api, seg } from "../lib/http";
import { sealPassword } from "../lib/crypto";
import type { DeveloperStatus } from "./types";

export interface ElevationAnswer {
  elevated: boolean;
  expiresAt?: string;
  token?: string;
}

export const developerApi = {
  status: () => api.get<DeveloperStatus>("api/developer/status"),

  elevate: async (password: string) =>
    api.post<ElevationAnswer>("api/developer/elevate", { password: await sealPassword(password) }),

  extend: () => api.post<ElevationAnswer>("api/developer/extend", {}),

  revoke: () => api.post<{ elevated: boolean }>("api/developer/revoke", {}),

  setPassword: async (
    adminPassword: string,
    password: string,
    confirm: string,
    currentDevPassword?: string,
  ) =>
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
    api.post<{ ok: boolean; enabled: boolean }>("api/developer/web-shell", { enabled }),

  setGuardScope: (scope: string) =>
    api.post<{ ok: boolean; scope: string }>("api/developer/guard", { scope }),

  agentPassword: () => api.get<Record<string, unknown>>("api/developer/agent-password"),

  setAgentPassword: async (password: string, scopes?: string[]) =>
    api.post<Record<string, unknown>>("api/developer/agent-password", {
      password: await sealPassword(password),
      ...(scopes ? { scopes } : {}),
    }),

  clearAgentPassword: () => api.post<{ ok: boolean }>("api/developer/agent-password/clear", {}),

  agentGrants: () => api.get<{ grants: Record<string, unknown>[] }>("api/developer/agent-grants"),

  revokeAgentGrant: (id: string) =>
    api.del<{ ok: boolean }>(`api/developer/agent-grants/${seg(id)}`),

  emergencyStatus: () => api.get<Record<string, unknown>>("api/developer/emergency"),
  emergencyEngage: (reason?: string) =>
    api.post<Record<string, unknown>>("api/developer/emergency", reason ? { reason } : {}),
};
