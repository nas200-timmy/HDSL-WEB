import { api } from "../lib/http";
import type { SystemSnapshot } from "./types";

export interface SystemInfo {
  version?: string;
  java?: string;
  bindHost?: string;
  port?: number;
  basePath?: string;
  dataDir?: string;
  publicBaseUrl?: string;
  https?: boolean;
  startedAt?: number;
  security?: Record<string, unknown>;
  [key: string]: unknown;
}

export const systemApi = {
  stats: (history?: number) =>
    api.get<{ snapshot: SystemSnapshot | null; history: SystemSnapshot[] }>(
      `api/system/stats${history ? `?history=${history}` : ""}`,
    ),
  info: () => api.get<SystemInfo>("api/system/info"),
  platform: () => api.get<Record<string, unknown>>("api/system/platform"),
  storage: () => api.get<Record<string, unknown>>("api/system/storage"),
};
