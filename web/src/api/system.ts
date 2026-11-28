// /api/system/* (SystemApiServlet) — machine metrics and the panel's own
// coordinates. No elevation needed by design.

import { api } from "../lib/http";
import type { SystemInfo, SystemSnapshot } from "./types";

export const systemApi = {
  stats: (history?: number) =>
    api.get<{ snapshot: SystemSnapshot | null; history: SystemSnapshot[] }>(
      `api/system/stats${history ? `?history=${history}` : ""}`),

  info: () => api.get<SystemInfo>("api/system/info"),

  platform: () => api.get<Record<string, unknown>>("api/system/platform"),

  storage: () => api.get<Record<string, unknown>>("api/system/storage"),
};
