// /api/auth/* + /api/health (ApiServlet). Passwords travel in the v1 envelope.

import { api } from "../lib/http";
import { sealPassword } from "../lib/crypto";
import type { HealthInfo } from "./types";

export const authApi = {
  health: () => api.get<HealthInfo>("api/health"),

  status: () => api.get<{ setupRequired: boolean }>("api/auth/status"),

  whoami: () => api.get<{ username: string }>("api/auth/whoami"),

  login: async (username: string, password: string) =>
    api.post<{ ok: boolean; username: string }>("api/auth/login", {
      username,
      password: await sealPassword(password),
    }),

  setup: async (username: string, password: string) =>
    api.post<{ ok: boolean; username: string }>("api/auth/setup", {
      username,
      password: await sealPassword(password),
    }),

  changePassword: async (currentPassword: string, newPassword: string) =>
    api.post<{ ok: boolean }>("api/auth/password", {
      currentPassword: await sealPassword(currentPassword),
      newPassword: await sealPassword(newPassword),
    }),

  changeUsername: (newUsername: string) =>
    api.post<{ ok: boolean; username: string }>("api/auth/username", { newUsername }),

  logout: () => api.post<{ ok: boolean }>("api/auth/logout"),
};
