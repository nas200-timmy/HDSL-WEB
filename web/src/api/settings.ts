// The /api/settings/* family and its neighbours: registry (download source),
// tls, certificates, acme, brands policy/sources, log retention, the plain
// surface switch, and the outbound-TLS acknowledgement (/api/network/trust).

import { api, seg } from "../lib/http";

// ------------------------------------------------------------- registry ----

export interface RegistrySettings {
  preset: string;
  registry: string;
  effective: string;
  source: string;
  presets: { id?: string; name?: string; registry?: string; [key: string]: unknown }[];
}

export const registryApi = {
  get: () => api.get<RegistrySettings>("api/settings/registry"),
  save: (body: { preset: string; registry?: string }) =>
    api.post<RegistrySettings>("api/settings/registry", body),
  test: (registry?: string) =>
    api.post<{ ok: boolean; millis: number; status?: number }>(
      "api/settings/registry/test", registry ? { registry } : {}),
};

// ------------------------------------------------------------------ tls ----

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
  /// multipart: certFile+keyFile (PEM pair) or p12File+password (PKCS#12/JKS).
  upload: (form: FormData) => api.form<Record<string, unknown>>("api/settings/tls", form),
};

// --------------------------------------------------------- certificates ----

export const certificatesApi = {
  list: () => api.get<Record<string, unknown>>("api/settings/certificates"),
  create: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/settings/certificates", body),
  get: (id: string) => api.get<Record<string, unknown>>(`api/settings/certificates/${seg(id)}`),
  update: (id: string, body: Record<string, unknown>) =>
    api.put<Record<string, unknown>>(`api/settings/certificates/${seg(id)}`, body),
  remove: (id: string) => api.del<{ ok: boolean }>(`api/settings/certificates/${seg(id)}`),
  issue: (id: string) =>
    api.post<Record<string, unknown>>(`api/settings/certificates/${seg(id)}/issue`, {}),
  activate: (id: string) =>
    api.post<Record<string, unknown>>(`api/settings/certificates/${seg(id)}/activate`, {}),
};

// ---------------------------------------------------------------- acme ----

export const acmeApi = {
  describe: () => api.get<Record<string, unknown>>("api/settings/acme"),
  update: (body: Record<string, unknown>) => api.put<Record<string, unknown>>("api/settings/acme", body),
  credentials: (body: Record<string, unknown>) =>
    api.put<Record<string, unknown>>("api/settings/acme/credentials", body),
  clearCredentials: () => api.del<{ ok: boolean }>("api/settings/acme/credentials"),
  testCredentials: (body?: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/settings/acme/credentials/test", body ?? {}),
  issueNow: () => api.post<Record<string, unknown>>("api/settings/acme/issue", {}),
  disable: () => api.post<Record<string, unknown>>("api/settings/acme/disable", {}),
};

// --------------------------------------------------------------- brands ----

export const brandSettingsApi = {
  page: () => api.get<Record<string, unknown>>("api/settings/brands"),
  setPolicy: (brand: string, policy: Record<string, unknown>) =>
    api.put<Record<string, unknown>>(`api/settings/brands/policy/${seg(brand)}`, policy),
  setSources: (body: Record<string, unknown>) =>
    api.post<Record<string, unknown>>("api/settings/brands/sources", body),
  test: (body: Record<string, unknown>) =>
    api.post<{ kind: string; url: string; ok: boolean; status?: number; millis?: number }>(
      "api/settings/brands/test", body),
};

// ----------------------------------------------------------------- logs ----

export const logRetentionApi = {
  get: () =>
    api.get<{ auditDays: number; panelDays: number; floorDays: number; ceilingDays: number }>(
      "api/settings/logs"),
  save: (body: { auditDays?: number; panelDays?: number }) =>
    api.put<Record<string, unknown>>("api/settings/logs", body),
};

// ---------------------------------------------------------------- plain ----

export const plainSettingsApi = {
  get: () => api.get<{ enhanced: boolean }>("api/settings/plain"),
  save: (enhanced: boolean) => api.put<{ enhanced: boolean }>("api/settings/plain", { enhanced }),
};

// -------------------------------------------------------------- network ----

export const networkApi = {
  trust: () =>
    api.get<{ mode: string; acceptedUntil?: string | null; lastTrouble?: string | null;
      explanation?: string | null }>("api/network/trust"),
  openTrust: (minutes: number, acknowledge: string) =>
    api.post<Record<string, unknown>>("api/network/trust", { minutes, acknowledge }),
  closeTrust: () => api.del<Record<string, unknown>>("api/network/trust"),
};
