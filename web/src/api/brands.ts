import { api, seg } from "../lib/http";
import type { BrandCapability, BrandInstance, TerminalOpenResult } from "./types";

export interface BrandRelease {
  version: string;
  current?: boolean;
  path?: string;
  nodeRequirement?: string;
  [key: string]: unknown;
}

export interface BrandVersions {
  supported?: boolean;
  reason?: string;
  versions?: string[];
  latest?: string | null;
  releases?: BrandRelease[];
  default?: string | null;
  node?: { version: string | null; source?: string };
  nodeRequirements?: Record<string, string>;
  nodeCompatibility?: Record<string, boolean>;
  latestNodeCompatible?: boolean;
  pairedSdk?: string;
  [key: string]: unknown;
}

export interface BrandInstallStatus {
  state: string;
  message?: string;
  fraction?: number;
  stage?: string;
  stageKey?: string;
  stageFraction?: number;
  error?: string;
  taskId?: string;
  version?: string;
  mode?: string;
  sourceBuild?: boolean;
  [key: string]: unknown;
}

export const brandsApi = {
  capabilities: () =>
    api.get<{ platform: string; brands: BrandCapability[] }>("api/brands/capabilities"),

  versions: (brand: string) => api.get<BrandVersions>(`api/brands/${seg(brand)}/versions`),

  install: (brand: string, version?: string) =>
    api.post<{ taskId: string; version?: string; alreadyRunning?: boolean }>(
      `api/brands/${seg(brand)}/install`,
      version ? { version } : {},
    ),

  installStatus: (brand: string) =>
    api.get<BrandInstallStatus>(`api/brands/${seg(brand)}/install`),

  installLog: (brand: string, tail = 200) =>
    api.get<{ lines?: string[]; log?: string; [key: string]: unknown }>(
      `api/brands/${seg(brand)}/install/log?tail=${tail}`,
    ),

  listInstances: (brand: string) =>
    api.get<{ instances: BrandInstance[] }>(`api/brands/${seg(brand)}/instances`),

  createInstance: (brand: string, name: string, version?: string) =>
    api.post<BrandInstance>(
      `api/brands/${seg(brand)}/instances`,
      { name, ...(version ? { version } : {}) },
    ),

  getInstance: (brand: string, id: string) =>
    api.get<BrandInstance>(`api/brands/${seg(brand)}/instances/${seg(id)}`),

  updateInstance: (brand: string, id: string, body: Record<string, unknown>) =>
    api.patch<BrandInstance>(`api/brands/${seg(brand)}/instances/${seg(id)}`, body),

  deleteInstance: (brand: string, id: string) =>
    api.del<{ ok: boolean }>(`api/brands/${seg(brand)}/instances/${seg(id)}`),

  launch: (brand: string, id: string) =>
    api.post<Record<string, unknown>>(`api/brands/${seg(brand)}/instances/${seg(id)}/launch`, {}),

  stop: (brand: string, id: string) =>
    api.post<Record<string, unknown>>(`api/brands/${seg(brand)}/instances/${seg(id)}/stop`, {}),

  open: (brand: string, id: string) =>
    api.get<{ url: string }>(`api/brands/${seg(brand)}/instances/${seg(id)}/open`),

  logs: (brand: string, id: string, tail = 400) =>
    api.get<{ lines?: string[]; log?: string; [key: string]: unknown }>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/logs?tail=${tail}`,
    ),

  plugins: (brand: string, id: string) =>
    api.get<{ supported: boolean; plugins: unknown[] }>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/plugins`,
    ),

  terminals: (brand: string, id: string) =>
    api.get<{ kernels: { id: string; label: string; available: boolean; detail?: string }[]; default: string }>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/terminals`,
    ),

  terminal: (brand: string, id: string, mode?: string) =>
    api.post<TerminalOpenResult>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/terminal${mode ? `?kernel=${encodeURIComponent(mode)}` : ""}`,
      {},
    ),
};
