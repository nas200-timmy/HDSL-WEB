import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const hostRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const entry = path.join(hostRoot, "out", "host", "pi-host.mjs");
const dir = mkdtempSync(path.join(tmpdir(), "pi-host-smoke-"));
const home = path.join(dir, "home");
const agentDir = path.join(home, ".pi", "agent");
const workspace = path.join(dir, "workspace");
mkdirSync(agentDir, { recursive: true });
mkdirSync(workspace, { recursive: true });

const child = spawn(process.execPath, [entry, "--cwd", workspace], {
  cwd: workspace,
  env: {
    ...process.env,
    HOME: home,
    PI_CODING_AGENT_DIR: agentDir,
    PI_DESKTOP_USER_DATA: path.join(agentDir, "desktop"),
  },
  stdio: ["pipe", "pipe", "pipe"],
});
child.stderr.setEncoding("utf8");
child.stderr.on("data", (chunk) => process.stderr.write(`[pi-host] ${chunk}`));

const pending = new Map();
let buffer = "";
let readyResolve;
const ready = new Promise((resolve) => {
  readyResolve = resolve;
});

child.stdout.setEncoding("utf8");
child.stdout.on("data", (chunk) => {
  buffer += chunk;
  let index;
  while ((index = buffer.indexOf("\n")) >= 0) {
    const line = buffer.slice(0, index);
    buffer = buffer.slice(index + 1);
    if (!line.trim()) continue;
    const message = JSON.parse(line);
    if (message.kind === "event" && message.topic === "host.ready") {
      readyResolve(message.data);
      continue;
    }
    if (message.kind === "response") {
      const waiter = pending.get(message.id);
      if (waiter) {
        pending.delete(message.id);
        waiter(message);
      }
    }
  }
});

let sequence = 0;
function call(method, params) {
  return new Promise((resolve, reject) => {
    const id = `smoke-${++sequence}`;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Timed out calling ${method}`));
    }, 15_000);
    pending.set(id, (message) => {
      clearTimeout(timer);
      if (message.ok) resolve(message.result);
      else reject(new Error(`${method}: ${JSON.stringify(message.error)}`));
    });
    child.stdin.write(`${JSON.stringify({ kind: "request", id, method, params })}\n`);
  });
}

const exited = new Promise((resolve) => child.once("exit", resolve));

try {
  const info = await Promise.race([
    ready,
    new Promise((_, reject) => setTimeout(() => reject(new Error("host.ready timeout")), 15_000)),
  ]);
  assert.equal(typeof info.piVersion, "string");

  const ping = await call("host.ping");
  assert.equal(ping.ok, true);
  assert.equal(typeof ping.ts, "number");
  const homeResult = await call("system.home");
  assert.equal(homeResult.home, home);

  const defaultCwd = await call("system.defaultCwd");
  assert.equal(defaultCwd.cwd, home, "default cwd must be the instance home, not pi-cwd-<date>");

  const created = await call("system.createDirectory", { path: home, name: "proj-a" });
  assert.equal(created.path, path.join(home, "proj-a"));
  const browsed = await call("system.browseDirectories", {});
  assert.deepEqual(browsed.directories.map((d) => d.name), ["proj-a"]);
  assert.equal(browsed.parent, null);

  await assert.rejects(call("system.browseDirectories", { path: ".." }), /FORBIDDEN|隔离目录|home 目录/);
  await assert.rejects(call("system.validateCwd", { path: workspace }), /FORBIDDEN|隔离目录/);

  const sessions = await call("sessions.list", {});
  assert.ok(sessions && typeof sessions === "object");

  await call("host.uiState.set", { managedProcessesEnabled: true, language: "zh-CN" });
  const uiState = await call("host.uiState.get");
  assert.equal(uiState.managedProcessesEnabled, true);
  assert.equal(uiState.language, "zh-CN");

  const toolchain = await call("host.toolchain", { cwd: workspace });
  assert.equal(typeof toolchain.resolutionId, "string");
  assert.ok(toolchain.capabilities && typeof toolchain.capabilities === "object");

  await call("system.allowRoot", { path: workspace });
  const browsedWorkspace = await call("system.browseDirectories", { path: created.path });
  assert.equal(browsedWorkspace.path, created.path);
  const gitStatus = await call("git.status", { path: workspace });
  assert.ok(gitStatus && typeof gitStatus === "object");

  const models = await call("models.list", {});
  assert.ok(models && typeof models === "object");

  console.log("pi-host smoke: OK");
} finally {
  child.stdin.end();
  const code = await Promise.race([
    exited,
    new Promise((resolve) => setTimeout(() => resolve("timeout"), 6_000)),
  ]);
  if (code === "timeout") child.kill("SIGKILL");
  rmSync(dir, { recursive: true, force: true });
}
