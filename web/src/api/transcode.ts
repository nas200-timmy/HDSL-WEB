// /api/transcode/* (TranscodeApiServlet) — the third-party transcode module:
// feature gate, media workspace, presets, the job queue and the managed
// ffmpeg runtime. Disabled by default; everything behind TranscodeFeatureFilter.

import { api, seg } from "../lib/http";

export const transcodeApi = {
  feature: () => api.get<Record<string, unknown>>("api/transcode/feature"),
  enable: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/feature/enable", body ?? {}),
  decline: () => api.post<Record<string, unknown>>("api/transcode/feature/decline", {}),
  disable: () => api.post<Record<string, unknown>>("api/transcode/feature/disable", {}),
  terms: () => api.get<Record<string, unknown>>("api/transcode/terms"),

  capabilities: () => api.get<Record<string, unknown>>("api/transcode/capabilities"),
  probeCapabilities: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/capabilities/probe", body ?? {}),

  mediaList: (query?: Record<string, string | number>) => {
    const params = new URLSearchParams();
    Object.entries(query ?? {}).forEach(([k, v]) => params.set(k, String(v)));
    const qs = params.toString();
    return api.get<Record<string, unknown>>(`api/transcode/media/list${qs ? `?${qs}` : ""}`);
  },
  mediaProbe: (query?: Record<string, string>) => {
    const params = new URLSearchParams(query ?? {});
    const qs = params.toString();
    return api.get<Record<string, unknown>>(`api/transcode/media/probe${qs ? `?${qs}` : ""}`);
  },
  mediaScan: () => api.get<Record<string, unknown>>("api/transcode/media/scan"),

  presets: () => api.get<Record<string, unknown>>("api/transcode/presets"),
  presetSchema: () => api.get<Record<string, unknown>>("api/transcode/presets/schema"),
  preset: (id: string) => api.get<Record<string, unknown>>(`api/transcode/presets/${seg(id)}`),
  savePreset: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/presets", body),
  importPreset: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/presets/import", body),

  queue: () => api.get<Record<string, unknown>>("api/transcode/queue"),
  queueJob: (id: string) => api.get<Record<string, unknown>>(`api/transcode/queue/jobs/${seg(id)}`),
  submitJobs: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/queue/jobs", body),
  startQueue: () => api.post<Record<string, unknown>>("api/transcode/queue/start", {}),
  pauseQueue: () => api.post<Record<string, unknown>>("api/transcode/queue/pause", {}),
  stopQueue: () => api.post<Record<string, unknown>>("api/transcode/queue/stop", {}),
  clearQueue: () => api.post<Record<string, unknown>>("api/transcode/queue/clear", {}),
  queueAction: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/queue/action", body),
  queueReorder: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/queue/reorder", body),
  queueSyncPreset: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/queue/sync-preset", body),

  plan: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/plan", body),
  preview: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/preview", body),

  toolsMerge: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/tools/merge", body),
  toolsMux: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/tools/mux", body),
  toolsExtract: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/tools/extract", body),
  toolsQuality: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/tools/quality", body),
  toolsQualityGet: (id: string) =>
    api.get<Record<string, unknown>>(`api/transcode/tools/quality/${seg(id)}`),
  toolsQualityCancel: (id: string) =>
    api.post<Record<string, unknown>>(`api/transcode/tools/quality/${seg(id)}/cancel`, {}),

  runtime: (major?: string) =>
    api.get<Record<string, unknown>>(`api/transcode/runtime${major ? `?major=${seg(major)}` : ""}`),
  runtimeCatalog: () => api.get<Record<string, unknown>>("api/transcode/runtime/catalog"),
  runtimeSource: () => api.get<Record<string, unknown>>("api/transcode/runtime/source"),
  runtimeFullBuilds: () => api.get<Record<string, unknown>>("api/transcode/runtime/full-builds"),
  runtimeInstalls: () => api.get<Record<string, unknown>>("api/transcode/runtime/installs"),
  runtimeInstall: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/runtime/install", body),
  runtimeInstallStatus: (id: string) =>
    api.get<Record<string, unknown>>(`api/transcode/runtime/install/${seg(id)}`),
  runtimeInstallCancel: (id: string) =>
    api.post<Record<string, unknown>>(`api/transcode/runtime/install/${seg(id)}/cancel`, {}),
  runtimeSelect: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/runtime/select", body),
  runtimeRollback: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/transcode/runtime/rollback", body ?? {}),
  runtimeJob: (id: string) =>
    api.get<Record<string, unknown>>(`api/transcode/runtime/jobs/${seg(id)}`),
  runtimeJobCancel: (id: string) =>
    api.post<Record<string, unknown>>(`api/transcode/runtime/jobs/${seg(id)}/cancel`, {}),
};
