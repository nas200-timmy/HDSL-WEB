import { reactive } from "vue";
import { api } from "../api/client";
import { encryptPassword } from "../api/crypto";
import type { DeveloperStatus, TerminalTicket } from "../api/types";

// Terminal access needs HTTPS + the Web Shell switch + developer elevation.
// The dialog flow (password → kernel → terminal) is driven off this status,
// matching the order the server enforces instead of discovering it from 403s.

export const developer = reactive({
  status: null as DeveloperStatus | null,
  elevating: false,
  error: null as string | null,
});

export async function refreshDeveloperStatus(): Promise<void> {
  try {
    developer.status = await api.get<DeveloperStatus>("/developer/status");
  } catch {
    developer.status = null;
  }
}

export async function elevate(password: string): Promise<boolean> {
  developer.elevating = true;
  developer.error = null;
  try {
    const envelope = await encryptPassword(password);
    await api.post("/developer/elevate", { password: envelope });
    await refreshDeveloperStatus();
    return developer.status?.elevated === true;
  } catch (error) {
    developer.error = error instanceof Error ? error.message : String(error);
    return false;
  } finally {
    developer.elevating = false;
  }
}

export async function revokeElevation(): Promise<void> {
  try {
    await api.post("/developer/revoke");
  } finally {
    await refreshDeveloperStatus();
  }
}

export interface TerminalTarget {
  // "dsh" | brand id | "zcode" — decides the REST prefix.
  kind: "dsh" | "brand" | "zcode";
  brand?: string;
  id: string;
  label: string;
}

export function terminalApiPrefix(target: TerminalTarget): string {
  if (target.kind === "dsh") return `/instances/${target.id}`;
  if (target.kind === "zcode") return `/zcode/instances/${target.id}`;
  return `/brands/${target.brand}/instances/${target.id}`;
}

export async function requestTicket(
  target: TerminalTarget,
  options: { resume?: string; kernel?: string } = {},
): Promise<TerminalTicket> {
  const params = new URLSearchParams();
  if (options.resume) params.set("resume", options.resume);
  if (options.kernel) params.set("kernel", options.kernel);
  // URLSearchParams.size 需要较新的浏览器；toString() 的长度判断在
  // 任何年代都成立，避免旧内核静默丢参数。
  const query = params.toString();
  const suffix = query.length > 0 ? `?${query}` : "";
  return api.post<TerminalTicket>(`${terminalApiPrefix(target)}/terminal${suffix}`);
}

export async function closeTerminal(target: TerminalTarget): Promise<void> {
  await api.delete(`${terminalApiPrefix(target)}/terminal`);
}

// ---- overlay driver ----
// Views call openTerminal(); the overlay component (mounted once in App)
// runs the whole flow: elevation check → kernel choice → ticket → socket.

export const terminalUi = reactive({
  open: false,
  target: null as TerminalTarget | null,
});

export function openTerminal(target: TerminalTarget): void {
  terminalUi.target = target;
  terminalUi.open = true;
}

export function closeTerminalUi(): void {
  terminalUi.open = false;
  terminalUi.target = null;
}
