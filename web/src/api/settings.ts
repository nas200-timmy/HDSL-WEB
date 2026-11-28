import { api } from "../lib/http";

export interface RegistryPreview {
  id?: string;
  name?: string;
  registry?: string;
  note?: string;
  [key: string]: unknown;
}

export interface RegistrySettings {
  preset: string;
  registry: string;
  effective: string;
  source: string;
  presets: RegistryPreview[];
  [key: string]: unknown;
}

export const registryApi = {
  get: () => api.get<RegistrySettings>("api/settings/registry"),
  save: (body: { preset: string; registry?: string }) =>
    api.post<RegistrySettings>("api/settings/registry", body),
  test: (registry?: string) =>
    api.post<{ ok: boolean; millis: number; status?: number; registry?: string }>(
      "api/settings/registry/test",
      registry ? { registry } : {},
    ),
};

export interface TlsState {
  https: boolean;
  source?: string;
  subject?: string;
  issuer?: string;
  sans?: string[];
  expires?: string;
  fingerprintSha256?: string;
  [key: string]: unknown;
}

export const tlsApi = {
  get: () => api.get<TlsState>("api/settings/tls"),
  selfSigned: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/settings/tls/self-signed", body ?? {}),
  upload: (form: FormData) => api.form<Record<string, unknown>>("api/settings/tls", form),
};

export const logRetentionApi = {
  get: () =>
    api.get<{ auditDays: number; panelDays: number; floorDays: number; ceilingDays: number }>(
      "api/settings/logs",
    ),
  save: (body: { auditDays?: number; panelDays?: number }) =>
    api.put<Record<string, unknown>>("api/settings/logs", body),
};

export const networkApi = {
  trust: () =>
    api.get<{
      mode: string;
      acceptedUntil?: string | null;
      lastTrouble?: string | null;
      explanation?: string | null;
    }>("api/network/trust"),
  openTrust: (minutes: number, acknowledge: string) =>
    api.post<Record<string, unknown>>("api/network/trust", { minutes, acknowledge }),
  closeTrust: () => api.del<Record<string, unknown>>("api/network/trust"),
};

export const wallpaperApi = {
  list: () =>
    api.get<{
      wallpapers: { id: string; name: string; url: string; builtin: boolean; width?: number; height?: number; bytes?: number }[];
    }>("api/wallpapers"),
  upload: (file: File) => {
    const form = new FormData();
    form.append("file", file);
    return api.form<Record<string, unknown>>("api/wallpapers", form);
  },
  remove: (id: string) => api.del<{ ok: boolean }>(`api/wallpapers/${encodeURIComponent(id)}`),
};
