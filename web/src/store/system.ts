import { reactive } from "vue";
import { api } from "../api/client";
import type { Health, SystemInfo, SystemStats } from "../api/types";

export const system = reactive({
  health: null as Health | null,
  stats: null as SystemStats | null,
  info: null as SystemInfo | null,
  cpuHistory: [] as number[],
  memHistory: [] as number[],
});

const HISTORY_LIMIT = 60;

export async function refreshHealth(): Promise<void> {
  try {
    system.health = await api.get<Health>("/health");
  } catch {
    system.health = null;
  }
}

export async function refreshSystem(): Promise<void> {
  try {
    const stats = await api.get<SystemStats>("/system/stats");
    system.stats = stats;
    const cpu = typeof stats.cpu === "number" ? stats.cpu : null;
    const mem = stats.memory && typeof stats.memory.total === "number" && stats.memory.total > 0
      ? stats.memory.used / stats.memory.total
      : null;
    if (cpu !== null) push(system.cpuHistory, cpu);
    if (mem !== null) push(system.memHistory, mem);
  } catch {
    // Stats are decorative; the dashboard works without them.
  }
  try {
    system.info = await api.get<SystemInfo>("/system/info");
  } catch {
    // Optional coordinates.
  }
}

function push(history: number[], value: number): void {
  history.push(value);
  if (history.length > HISTORY_LIMIT) history.splice(0, history.length - HISTORY_LIMIT);
}
