import { api, seg } from "../lib/http";

export interface DoctorCheck {
  id: string;
  name: string;
  status: string;
  detail?: string;
  hint?: string;
}

export const doctorApi = {
  run: () =>
    api.get<{ checks: DoctorCheck[]; generatedAt?: string }>("api/doctor"),
};

export const exportsApi = {
  list: () =>
    api.get<{ exports: { filename: string; sizeBytes: number; createdAt: string }[] }>("api/exports"),
  downloadUrl: (filename: string) => `api/exports/${seg(filename)}`,
};

export const packsApi = {
  market: (refresh = false) =>
    api.get<Record<string, unknown>>(`api/packs/market${refresh ? "?refresh=1" : ""}`),
  install: (packId: string, version?: string, name?: string) =>
    api.post<{ taskId: string }>("api/packs/install", {
      packId,
      ...(version ? { version } : {}),
      ...(name ? { name } : {}),
    }),
};

export const pluginsApi = {
  catalog: (refresh = false) =>
    api.get<Record<string, unknown>>(`api/plugins/catalog${refresh ? "?refresh=1" : ""}`),
};

export const modelsApi = {
  providers: (refresh = false) =>
    api.get<{ providers?: unknown[]; source?: string; fetchedAt?: string }>(
      `api/models/providers${refresh ? "?refresh=1" : ""}`,
    ),
  provider: (id: string) => api.get<Record<string, unknown>>(`api/models/providers/${seg(id)}`),
};
