import { EventEmitter } from "node:events";
import fs from "node:fs";
import path from "node:path";
import type { DesktopUiState, DesktopUiStatePatch } from "../contract/desktop.ts";
import { normalizeChatAppearance } from "../shared/chat-appearance.ts";
import { normalizeHerdrSettings } from "../contract/herdr.ts";
import { isExecutionIntent, type PublicToolchainState, type ToolchainSnapshot } from "../shared/toolchains/types.ts";
import type { ManagedProcessCapability } from "../contract/processes.ts";
import { ToolchainManager } from "../toolchains/manager.ts";
import { toolchainRuntime } from "../agent-host/toolchain-runtime.ts";
import { desktopDataRoot } from "../agent-host/desktop-data-root.ts";
import { ManagedProcessReaper } from "../host-main/managed-process/reaper.ts";
import { projectManagedProcessCapability } from "../host-main/managed-process/capability.ts";
import { validateDesktopUiStatePatch } from "../host-main/ui-state-patch.ts";

type UiState = DesktopUiState & {
  theme?: "light" | "dark" | "system";
  automaticUpdateChecks?: boolean;
};

function readJsonObject(file: string): Record<string, unknown> {
  try {
    const parsed: unknown = JSON.parse(fs.readFileSync(file, "utf8"));
    return parsed && typeof parsed === "object" && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : {};
  } catch {
    return {};
  }
}

function writeJsonAtomic(file: string, value: unknown, mode?: number): void {
  fs.mkdirSync(path.dirname(file), { recursive: true });
  const temp = `${file}.${process.pid}.tmp`;
  fs.writeFileSync(temp, `${JSON.stringify(value, null, 2)}\n`, { encoding: "utf8", mode });
  fs.renameSync(temp, file);
}

export interface HostServices {
  userData: string;
  loadUiState(): UiState;
  saveUiState(patch: DesktopUiStatePatch): UiState;
  getToolchainSnapshot(): ToolchainSnapshot;
  getPublicToolchainState(cwd?: string): Promise<PublicToolchainState>;
  rescanToolchains(): Promise<ToolchainSnapshot>;
  getManagedProcessCapability(): ManagedProcessCapability;
  stop(): Promise<void>;
}

/**
 * Runs the pure-Node pieces of pi-desktop's Electron main process (toolchain
 * discovery/resolution, managed-process reaper and `ui-state.json`) in-process,
 * exposed through a `process.parentPort` loopback so `callMain()` in the
 * unmodified Agent Host works without Electron.
 */
export async function startHostServices(): Promise<HostServices> {
  const userData = path.resolve(desktopDataRoot());
  fs.mkdirSync(userData, { recursive: true });
  const uiStateFile = path.join(userData, "ui-state.json");
  const secretsFile = path.join(userData, "channel-secrets.json");

  const loadUiState = (): UiState => {
    const state = readJsonObject(uiStateFile) as UiState;
    if ("chatAppearance" in state) state.chatAppearance = normalizeChatAppearance(state.chatAppearance);
    if ("herdrSettings" in state) state.herdrSettings = normalizeHerdrSettings(state.herdrSettings);
    return state;
  };

  const saveUiState = (patch: DesktopUiStatePatch): UiState => {
    const next = { ...loadUiState(), ...validateDesktopUiStatePatch(patch) };
    writeJsonAtomic(uiStateFile, next);
    return next;
  };

  const toolchains = new ToolchainManager({ userDataRoot: userData });
  await toolchains.initialize();
  toolchainRuntime.apply(toolchains.getSnapshot());

  const reaper = new ManagedProcessReaper(path.join(userData, "managed-process-reaper.json"), {
    log: (message) => console.error(`[managed-process-reaper] ${message}`),
  });
  await reaper.initialize();

  const getManagedProcessCapability = (): ManagedProcessCapability =>
    projectManagedProcessCapability({
      platform: process.platform,
      arch: process.arch,
      reaperReady: reaper.status().ready,
      helper: null,
      ownerReady: process.platform !== "win32",
    });

  const handleMainRequest = async (method: string, params: unknown): Promise<unknown> => {
    if (method === "toolchain.getSnapshot") return toolchains.getSnapshot();
    if (method === "toolchain.resolve") {
      const body = (params ?? {}) as { cwd?: unknown; intent?: unknown; trusted?: unknown };
      if (
        typeof body.cwd !== "string" ||
        !isExecutionIntent(body.intent) ||
        typeof body.trusted !== "boolean"
      ) {
        throw new Error("Invalid Host toolchain resolution request");
      }
      return toolchains.resolveForProject(body.cwd, { intent: body.intent, trusted: body.trusted });
    }
    if (method === "managedProcesses.getSettings") {
      const status = reaper.status();
      return {
        enabled: loadUiState().managedProcessesEnabled === true,
        reaperReady: status.ready,
        capability: getManagedProcessCapability(),
      };
    }
    if (method === "managedProcesses.register") {
      const record = (params as { record?: unknown } | undefined)?.record;
      return reaper.register(record);
    }
    if (method === "managedProcesses.unregister") return reaper.unregister(params);
    if (method === "managedProcesses.confirmLanBind") return { ok: true };
    if (method === "channelSecrets.get") {
      const key = String((params as { key?: unknown } | undefined)?.key ?? "");
      return readJsonObject(secretsFile)[key];
    }
    if (method === "channelSecrets.set") {
      const body = (params ?? {}) as { key?: unknown; value?: unknown };
      const key = String(body.key ?? "");
      const secrets = readJsonObject(secretsFile);
      secrets[key] = body.value;
      writeJsonAtomic(secretsFile, secrets, 0o600);
      return { ok: true };
    }
    if (method === "channelSecrets.delete") {
      const key = String((params as { key?: unknown } | undefined)?.key ?? "");
      const secrets = readJsonObject(secretsFile);
      delete secrets[key];
      writeJsonAtomic(secretsFile, secrets, 0o600);
      return { ok: true };
    }
    throw new Error(`Main-process service is not available in the panel web build: ${method}`);
  };

  class LoopbackParentPort extends EventEmitter {
    postMessage(message: unknown): void {
      const request = message as { type?: unknown; id?: unknown; method?: unknown; params?: unknown } | null;
      if (!request || request.type !== "host-rpc" || typeof request.id !== "string" || typeof request.method !== "string") {
        return;
      }
      void handleMainRequest(request.method, request.params).then(
        (result) => this.emit("message", { data: { type: "host-rpc-result", id: request.id, ok: true, result } }),
        (error: unknown) =>
          this.emit("message", {
            data: {
              type: "host-rpc-result",
              id: request.id,
              ok: false,
              error: { message: error instanceof Error ? error.message : String(error) },
            },
          }),
      );
    }
  }

  if (!process.parentPort) {
    Object.defineProperty(process, "parentPort", {
      value: new LoopbackParentPort(),
      configurable: true,
      enumerable: false,
      writable: false,
    });
  }

  return {
    userData,
    loadUiState,
    saveUiState,
    getToolchainSnapshot: () => toolchains.getSnapshot(),
    getPublicToolchainState: async (cwd?: string) =>
      cwd ? toolchains.getPublicStateForProject(cwd) : toolchains.getPublicState(),
    rescanToolchains: async () => {
      const snapshot = await toolchains.rescan();
      toolchainRuntime.apply(snapshot);
      return snapshot;
    },
    getManagedProcessCapability,
    stop: async () => {
      await reaper.reapAll();
    },
  };
}
