// The catalogue planes: versions, vendors, models, plugins, packs, exports,
// wallpapers and the doctor.

import { api, seg } from "../lib/http";
import type { ExportArtifact, Vendor } from "./types";

export const versionsApi = {
  /// The npm release list (cached five minutes server-side).
  list: () => api.get<Record<string, unknown>>("api/versions"),
};

export const vendorsApi = {
  list: () => api.get<{ vendors: Vendor[] } | Vendor[]>("api/vendors"),
};

export const modelsApi = {
  providers: (refresh = false) =>
    api.get<Record<string, unknown>>(`api/models/providers${refresh ? "?refresh=1" : ""}`),
  provider: (id: string) =>
    api.get<Record<string, unknown>>(`api/models/providers/${seg(id)}`),
};

export const pluginsApi = {
  catalog: (refresh = false) =>
    api.get<Record<string, unknown>>(`api/plugins/catalog${refresh ? "?refresh=1" : ""}`),
};

export const dshApi = {
  tuiPlugins: () => api.get<Record<string, unknown>>("api/dsh/tui-plugins"),
};

export const packsApi = {
  market: (refresh = false) =>
    api.get<Record<string, unknown>>(`api/packs/market${refresh ? "?refresh=1" : ""}`),
  pack: (id: string) => api.get<Record<string, unknown>>(`api/packs/market/${seg(id)}`),
  install: (packId: string, version?: string, name?: string) =>
    api.post<{ taskId: string }>("api/packs/install", {
      packId,
      ...(version ? { version } : {}),
      ...(name ? { name } : {}),
    }),
  upload: (file: File, name?: string) => {
    const form = new FormData();
    form.append("file", file);
    if (name) form.append("name", name);
    return api.form<{ taskId: string }>("api/packs/upload", form);
  },
};

export const exportsApi = {
  list: () => api.get<{ exports: ExportArtifact[] } | ExportArtifact[]>("api/exports"),
  /// Downloads are attachment responses; open them through the browser.
  downloadUrl: (filename: string) => `api/exports/${seg(filename)}`,
};

export const wallpapersApi = {
  list: () =>
    api.get<{
      wallpapers: { id: string; name: string; url: string; builtin: boolean;
        width?: number; height?: number; bytes?: number }[];
    }>("api/wallpapers"),
  upload: (file: File) => {
    const form = new FormData();
    form.append("file", file);
    return api.form<Record<string, unknown>>("api/wallpapers", form);
  },
  remove: (id: string) => api.del<{ ok: boolean }>(`api/wallpapers/${seg(id)}`),
};

export const doctorApi = {
  run: () =>
    api.get<{
      checks: { id: string; name: string; status: string; detail?: string }[];
      generatedAt?: string;
    }>("api/doctor"),
};
