// /api/node/* (NodeApiServlet) — the Node.js toolchain page.

import { api } from "../lib/http";

export interface NodePage {
  system: Record<string, unknown> | null;
  requirement: Record<string, unknown> | string | null;
  default: string | null;
  managed: unknown[];
  channels: unknown[];
  runtimes: unknown[];
  consumers: unknown[];
  [key: string]: unknown;
}

export const nodeApi = {
  page: () => api.get<NodePage>("api/node"),

  resolve: (selector?: string, brand?: string) => {
    const params = new URLSearchParams();
    if (selector) params.set("selector", selector);
    if (brand) params.set("brand", brand);
    const query = params.toString();
    return api.get<{ version: string | null; source: string; compatible: boolean; reason: string | null }>(
      `api/node/resolve${query ? `?${query}` : ""}`);
  },

  install: (version?: string, source?: string) =>
    api.post<{ taskId: string }>("api/node/install", {
      ...(version ? { version } : {}),
      ...(source ? { source } : {}),
    }),

  uninstall: (version: string) =>
    api.post<{ ok: boolean }>("api/node/uninstall", { version }),

  setDefault: (selection: string) =>
    api.post<{ ok: boolean }>("api/node/default", { selection }),

  setDisabled: (version: string, disabled: boolean) =>
    api.post<{ ok: boolean }>("api/node/disable", { version, disabled }),
};
