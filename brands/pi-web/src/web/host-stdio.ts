import "../agent-host/host-environment";
import process from "node:process";
import { createInterface } from "node:readline";
import { createRpcServer, type AnyMessagePort, type WireMessage } from "../contract/rpc";
import { registerHandlers } from "../agent-host/handlers";
import { startSessionWatcher } from "../agent-host/session-watcher";
import { installToolchainGitRunner } from "../agent-host/toolchain-git";
import { toolchainRuntime } from "../agent-host/toolchain-runtime";
import { recoverInterruptedDirectoryForks } from "../agent-host/session-fork-workspace";
import { readPiRuntimeVersion } from "../agent-host/runtime-version";
import { browserCapabilityRuntime } from "../agent-host/browser-capability-runtime";
import { startHostServices } from "./host-services";
import { createDirectoryHandlers } from "./host-directories";

function parseArgs(argv: string[]): { cwd?: string } {
  let cwd: string | undefined;
  for (let i = 0; i < argv.length; i += 1) {
    if (argv[i] === "--cwd" && argv[i + 1]) {
      cwd = argv[i + 1];
      i += 1;
    }
  }
  return cwd ? { cwd } : {};
}

async function main(): Promise<void> {
  const args = parseArgs(process.argv.slice(2));
  if (args.cwd) process.chdir(args.cwd);
  process.env.PI_AGENT_HOST = "1";
  delete process.env.ELECTRON_RUN_AS_NODE;

  const services = await startHostServices();
  browserCapabilityRuntime.apply({
    revision: 0,
    browserEnabled: false,
    automationEnabled: false,
    advancedEnabled: false,
    sessionPermissions: {},
    generatedAt: Date.now(),
  });

  const server = createRpcServer();
  const restoreGitRunner = installToolchainGitRunner(toolchainRuntime, () => {
    server.emit("sessions.changed", "*", { cwd: null, projectInfoChanged: true });
  });
  const stopHandlers = registerHandlers(server);
  server.handle({
    "host.uiState.get": async () => services.loadUiState(),
    "host.uiState.set": async (params: unknown) => services.saveUiState(params as never),
    "host.toolchains.rescan": async () => {
      await services.rescanToolchains();
      return services.getToolchainSnapshot().publicState;
    },
    "host.toolchains.state": async (params: unknown) =>
      services.getPublicToolchainState((params as { cwd?: string } | undefined)?.cwd),
    "host.processes.capability": async () => services.getManagedProcessCapability(),
    "host.files.inspect": async (params: unknown) => {
      const body = (params ?? {}) as { paths?: unknown; cwd?: unknown };
      const paths = Array.isArray(body.paths) ? body.paths.filter((p): p is string => typeof p === "string") : [];
      const { stat } = await import("node:fs/promises");
      const path = await import("node:path");
      const { assertPathAllowed } = await import("../agent-host/path-authorization");
      const cwd = typeof body.cwd === "string" ? path.resolve(body.cwd) : undefined;
      return Promise.all(
        paths.slice(0, 256).map(async (target) => {
          try {
            await assertPathAllowed(target);
            const info = await stat(target);
            const resolved = path.resolve(target);
            return {
              path: target,
              exists: true,
              isFile: info.isFile(),
              insideCwd: cwd ? resolved === cwd || resolved.startsWith(`${cwd}${path.sep}`) : false,
            };
          } catch {
            return { path: target, exists: false, isFile: false, insideCwd: false };
          }
        }),
      );
    },
  } as never);
  server.handle(createDirectoryHandlers());
  const stopWatcher = startSessionWatcher(server);
  await recoverInterruptedDirectoryForks().catch((error) =>
    console.error("[pi-host] failed to recover directory forks:", error),
  );

  let stopping = false;
  let stdinPaused = false;
  const pendingWrites: string[] = [];

  const flushWrites = (): void => {
    while (pendingWrites.length > 0) {
      const chunk = pendingWrites.join("");
      pendingWrites.length = 0;
      const ok = process.stdout.write(chunk);
      if (!ok) {
        process.stdin.pause();
        stdinPaused = true;
        process.stdout.once("drain", () => {
          if (stdinPaused) {
            stdinPaused = false;
            process.stdin.resume();
          }
          flushWrites();
        });
        return;
      }
    }
  };

  const shutdown = (code: number): void => {
    if (stopping) return;
    stopping = true;
    stopWatcher();
    restoreGitRunner();
    server.detachPort(stdioPort);
    const force = setTimeout(() => process.exit(code), 4_000);
    force.unref();
    void stopHandlers()
      .then(() => services.stop())
      .then(() => {
        clearTimeout(force);
        process.exit(code);
      })
      .catch((error) => {
        console.error("[pi-host] shutdown failed:", error);
        process.exit(1);
      });
  };

  const stdioPort: AnyMessagePort = {
    postMessage(message: unknown): void {
      if (stopping) return;
      pendingWrites.push(`${JSON.stringify(message)}\n`);
      if (!stdinPaused) flushWrites();
    },
    on(event: string, listener: (...args: unknown[]) => void): void {
      if (event === "message") messageListeners.add(listener);
      if (event === "close") closeListeners.add(listener);
    },
    off(event: string, listener: (...args: unknown[]) => void): void {
      if (event === "message") messageListeners.delete(listener);
      if (event === "close") closeListeners.delete(listener);
    },
    close(): void {
      shutdown(0);
    },
  };
  const messageListeners = new Set<(...args: unknown[]) => void>();
  const closeListeners = new Set<(...args: unknown[]) => void>();

  const rl = createInterface({ input: process.stdin, crlfDelay: Infinity });
  rl.on("line", (line) => {
    if (stopping || !line.trim()) return;
    let parsed: unknown;
    try {
      parsed = JSON.parse(line);
    } catch {
      console.error("[pi-host] ignoring non-JSON stdin line");
      return;
    }
    for (const listener of messageListeners) listener(parsed as WireMessage);
  });
  rl.on("close", () => {
    for (const listener of closeListeners) listener();
    shutdown(0);
  });

  server.attachPort(stdioPort);
  process.once("SIGINT", () => shutdown(0));
  process.once("SIGTERM", () => shutdown(0));
  process.on("uncaughtException", (error) => {
    console.error("[pi-host] uncaughtException:", error);
    shutdown(1);
  });
  process.on("unhandledRejection", (error) => {
    console.error("[pi-host] unhandledRejection:", error);
    shutdown(1);
  });

  process.stdout.write(
    `${JSON.stringify({
      kind: "event",
      topic: "host.ready",
      key: "*",
      data: { piVersion: readPiRuntimeVersion(), pid: process.pid },
    })}\n`,
  );
}

void main().catch((error) => {
  console.error("[pi-host] fatal startup error:", error);
  process.exit(1);
});
