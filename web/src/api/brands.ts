// /api/brands/* (BrandApiServlet) — the third-party brand categories:
// kimi, opencode, claude-web, octop, hermes, pi-web, qwen, mimo, minimax.
// (ZCode has its own servlet, see zcode.ts.)

import { api, seg } from "../lib/http";
import type { BrandInstance, BrandVersions, TerminalOpenResult } from "./types";

export interface BrandCapability {
  id: string;
  kind: string;
  web: boolean;
  terminal: boolean;
  installable: boolean;
  reason?: string;
}

export const brandsApi = {
  capabilities: () =>
    api.get<{ platform: string; brands: BrandCapability[] }>("api/brands/capabilities"),

  versions: (brand: string) =>
    api.get<BrandVersions>(`api/brands/${seg(brand)}/versions`),

  releases: (brand: string) =>
    api.get<{ releases: string[] } | string[]>(`api/brands/${seg(brand)}/releases`),

  install: (brand: string, version?: string) =>
    api.post<{ taskId: string }>(`api/brands/${seg(brand)}/install`, version ? { version } : {}),

  installStatus: (brand: string) =>
    api.get<Record<string, unknown>>(`api/brands/${seg(brand)}/install`),

  installLog: (brand: string, tail = 200) =>
    api.get<Record<string, unknown>>(`api/brands/${seg(brand)}/install/log?tail=${tail}`),

  listInstances: (brand: string) =>
    api.get<{ instances: BrandInstance[] }>(`api/brands/${seg(brand)}/instances`),

  createInstance: (brand: string, name: string, version?: string) =>
    api.post<Record<string, unknown>>(`api/brands/${seg(brand)}/instances`, {
      name,
      ...(version ? { version } : {}),
    }),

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
    api.get<Record<string, unknown>>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/logs?tail=${tail}`),

  plugins: (brand: string, id: string) =>
    api.get<{ supported: boolean; plugins: unknown[] }>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/plugins`),

  terminals: (brand: string, id: string) =>
    api.get<Record<string, unknown>>(`api/brands/${seg(brand)}/instances/${seg(id)}/terminals`),

  terminal: (brand: string, id: string, mode?: string) =>
    api.post<TerminalOpenResult>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/terminal`, mode ? { mode } : {}),

  reveal: (brand: string, id: string, target?: string) =>
    api.post<Record<string, unknown>>(
      `api/brands/${seg(brand)}/instances/${seg(id)}/reveal`, target ? { target } : {}),
};
