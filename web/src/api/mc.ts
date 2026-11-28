// /api/mc/* (McApiServlet) — the default-off Minecraft server module, and
// /api/mc/preview/* (SeedPreviewServlet) for the seed map.

import { api, seg } from "../lib/http";

export const mcApi = {
  feature: () => api.get<Record<string, unknown>>("api/mc/feature"),
  enable: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/mc/feature/enable", body ?? {}),
  stop: () => api.post<Record<string, unknown>>("api/mc/feature/stop", {}),
  decline: () => api.post<Record<string, unknown>>("api/mc/feature/decline", {}),
  confirmClose: () => api.post<Record<string, unknown>>("api/mc/feature/confirm-close", {}),
  cancelClose: () => api.post<Record<string, unknown>>("api/mc/feature/cancel-close", {}),
  terms: () => api.get<Record<string, unknown>>("api/mc/terms"),
  eula: () => api.get<Record<string, unknown>>("api/mc/eula"),

  instances: () => api.get<Record<string, unknown>>("api/mc/instances"),
  createInstance: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/mc/instances", body),
  instance: (id: string) => api.get<Record<string, unknown>>(`api/mc/instances/${seg(id)}`),
  importServer: (id: string, body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>(`api/mc/instances/${seg(id)}/import/server`, body),

  cores: () => api.get<Record<string, unknown>>("api/mc/cores"),
  versions: () => api.get<Record<string, unknown>>("api/mc/versions"),
  storage: () => api.get<Record<string, unknown>>("api/mc/storage"),
  ports: () => api.get<Record<string, unknown>>("api/mc/ports"),

  javaRuntimes: () => api.get<Record<string, unknown>>("api/mc/java/runtimes"),
  javaInstall: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/mc/java/install", body),
  javaRemove: (id: string) =>
    api.post<Record<string, unknown>>(`api/mc/java/${seg(id)}/remove`, {}),
  javaSources: () => api.get<Record<string, unknown>>("api/mc/java/sources"),
  saveJavaSources: (body: Record<string, unknown>) =>
    api.put<Record<string, unknown>>("api/mc/java/sources", body),
  probeJavaSources: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/mc/java/sources/probe", body ?? {}),

  modrinthSearch: (query?: Record<string, string>) => {
    const params = new URLSearchParams(query ?? {});
    const qs = params.toString();
    return api.get<Record<string, unknown>>(`api/mc/modrinth/search${qs ? `?${qs}` : ""}`);
  },
  modrinthInstall: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/mc/modrinth/install", body),

  /// The seed-preview plane lives under /api/mc/preview/*.
  preview: (action: string, body?: Record<string, unknown>) =>
    body === undefined
      ? api.get<Record<string, unknown>>(`api/mc/preview/${action}`)
      : api.post<Record<string, unknown>>(`api/mc/preview/${action}`, body),
};
