import { reactive, computed } from "vue";
import { api } from "../api/client";
import type { BrandInstance, DshInstance, TaskInfo, VersionEntry } from "../api/types";

// Brand categories mirror the server's Brand enum. kind decides what the UI
// offers: a web page behind /i/<id>/, a terminal, or both (hybrid).
export interface BrandMeta {
  id: string;
  label: string;
  kind: "web" | "tui" | "hybrid";
  accent: string;
}

export const BRANDS: BrandMeta[] = [
  { id: "kimi", label: "Kimi Code", kind: "web", accent: "#7c9cff" },
  { id: "opencode", label: "OpenCode", kind: "web", accent: "#3ddad7" },
  { id: "claude-web", label: "Claude Web", kind: "web", accent: "#d9905f" },
  { id: "octop", label: "Octop", kind: "web", accent: "#4fbf67" },
  { id: "hermes", label: "Hermes", kind: "web", accent: "#b78cff" },
  { id: "pi-web", label: "PI WEB", kind: "hybrid", accent: "#e8c15a" },
  { id: "qwen", label: "Qwen Code", kind: "tui", accent: "#6f7bf2" },
  { id: "mimo", label: "MiMo Code", kind: "tui", accent: "#5fc5e8" },
  { id: "minimax", label: "MiniMax Code", kind: "tui", accent: "#e87a8a" },
];

export const instances = reactive({
  dsh: [] as DshInstance[],
  brands: {} as Record<string, BrandInstance[]>,
  zcode: [] as BrandInstance[],
  tasks: [] as TaskInfo[],
  versions: [] as VersionEntry[],
  loading: false,
  lastError: null as string | null,
});

export const runningCount = computed(
  () =>
    instances.dsh.filter((i) => i.state === "running").length +
    Object.values(instances.brands).flat().filter((i) => i.state === "running").length +
    instances.zcode.filter((i) => i.state === "running").length,
);

export const totalCount = computed(
  () =>
    instances.dsh.length +
    Object.values(instances.brands).flat().length +
    instances.zcode.length,
);

export async function refreshInstances(): Promise<void> {
  const results = await Promise.allSettled([
    api.get<{ instances: DshInstance[] }>("/instances"),
    ...BRANDS.map((b) => api.get<{ instances: BrandInstance[] }>(`/brands/${b.id}/instances`)),
    api.get<{ instances: BrandInstance[] }>("/zcode/instances"),
  ]);
  const [dsh, ...rest] = results;
  if (dsh.status === "fulfilled") {
    // State spelling differs per family (dsh says "NOT_INSTALLED", zcode says
    // "created"); normalize once so every predicate compares lowercase.
    instances.dsh = (dsh.value.instances ?? []).map((i) => ({
      ...i,
      state: i.state.toLowerCase(),
    }));
  }
  const brandResults = rest.slice(0, BRANDS.length);
  brandResults.forEach((result, i) => {
    if (result.status === "fulfilled") {
      instances.brands[BRANDS[i].id] = (result.value.instances ?? []).map((x) => ({
        ...x,
        state: x.state.toLowerCase(),
      }));
    }
  });
  const zcode = rest[BRANDS.length];
  if (zcode.status === "fulfilled") {
    instances.zcode = (zcode.value.instances ?? []).map((x) => ({
      ...x,
      state: x.state.toLowerCase(),
    }));
  }
}

export async function refreshTasks(): Promise<void> {
  try {
    const body = await api.get<{ tasks?: TaskInfo[] } | TaskInfo[]>("/tasks");
    instances.tasks = Array.isArray(body) ? body : (body.tasks ?? []);
  } catch {
    // Tasks are a convenience view; a failure must not blank the page.
  }
}

export async function refreshVersions(): Promise<void> {
  try {
    const body = await api.get<{ versions: (VersionEntry | string)[]; latest?: string }>("/versions");
    instances.versions = (body.versions ?? []).map((v) =>
      typeof v === "string" ? { version: v } : v,
    );
  } catch {
    // The create dialog tolerates an empty list (free-text version).
  }
}

export async function refreshAll(): Promise<void> {
  instances.loading = true;
  try {
    await Promise.all([refreshInstances(), refreshTasks()]);
  } finally {
    instances.loading = false;
  }
}

// ---- dsh instance actions ----

export async function launchDsh(id: string): Promise<{ state: string; taskId?: string }> {
  const result = await api.post<{ state: string; taskId?: string }>(`/instances/${id}/launch`);
  await refreshInstances();
  return result;
}

export async function stopDsh(id: string): Promise<void> {
  await api.post(`/instances/${id}/stop`);
  await refreshInstances();
}

export async function deleteDsh(id: string): Promise<void> {
  await api.delete(`/instances/${id}`);
  await refreshInstances();
}

export async function createDsh(payload: {
  name: string;
  version: string;
  homeMode?: string;
  autoInstall?: boolean;
}): Promise<{ id?: string; installTaskId?: string }> {
  const result = await api.post<{ id?: string; installTaskId?: string }>("/instances", {
    autoInstall: true,
    ...payload,
  });
  await refreshInstances();
  return result;
}

export async function dshLogs(id: string, tail = 200): Promise<string[]> {
  const body = await api.get<{ logs?: { text?: string; line?: string }[]; lines?: string[] }>(
    `/instances/${id}/logs?tail=${tail}`,
  );
  if (Array.isArray(body.lines)) return body.lines;
  return (body.logs ?? []).map((l) => l.text ?? l.line ?? "");
}

// ---- brand / zcode instance actions ----

export async function launchBrand(brand: string, id: string): Promise<void> {
  await api.post(`/brands/${brand}/instances/${id}/launch`);
  await refreshInstances();
}

export async function stopBrand(brand: string, id: string): Promise<void> {
  await api.post(`/brands/${brand}/instances/${id}/stop`);
  await refreshInstances();
}

export async function createBrand(brand: string, name: string, version?: string): Promise<void> {
  await api.post(`/brands/${brand}/instances`, { name, ...(version ? { version } : {}) });
  await refreshInstances();
}

export async function deleteBrand(brand: string, id: string): Promise<void> {
  await api.delete(`/brands/${brand}/instances/${id}`);
  await refreshInstances();
}
