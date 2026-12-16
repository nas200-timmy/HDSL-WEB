import { mkdirSync, readdirSync, realpathSync, statSync } from "node:fs";
import { homedir } from "node:os";
import path from "node:path";
import type { ApiHandler } from "../contract/rpc";
import { RpcError } from "../contract/types";
import { allowFileRoot } from "../agent-host/file-access";
import { validateExistingDirectory } from "../agent-host/directory-validation";

function canonical(value: string): string {
  const realpath = realpathSync.native ?? realpathSync;
  const resolved = realpath(value);
  return process.platform === "win32" ? resolved.toLowerCase() : resolved;
}

function insideRoot(target: string, root: string): boolean {
  const cmpTarget = process.platform === "win32" ? target.toLowerCase() : target;
  const cmpRoot = process.platform === "win32" ? root.toLowerCase() : root;
  return cmpTarget === cmpRoot || cmpTarget.startsWith(`${cmpRoot}${path.sep}`);
}

/**
 * Headless working-directory handlers scoped to the instance's isolated home
 * (`HDSL_PI_HOME_DIR`, e.g. `/data/brands/pi-web/instances/<id>/home`).
 *
 * Overrides upstream's `pi-cwd-<date>` default and desktop-oriented path
 * validation so a browser cannot browse or attach sessions to arbitrary host
 * directories. The instance's legacy `workspace/` directory remains allowed so
 * existing sessions keep working.
 */
export function createDirectoryHandlers(): Partial<ApiHandler> {
  const homeDir = (): string => path.resolve(process.env.HDSL_PI_HOME_DIR?.trim() || homedir());
  const workspaceDir = (): string | null => {
    const value = process.env.HDSL_PI_WORKSPACE_DIR?.trim();
    return value ? path.resolve(value) : null;
  };

  const assertAllowed = (canonicalPath: string): void => {
    const roots = [homeDir(), workspaceDir()].filter((dir): dir is string => dir !== null);
    for (const root of roots) {
      try {
        if (insideRoot(canonicalPath, canonical(root))) return;
      } catch {
        // Unreadable root cannot authorize anything.
      }
    }
    throw new RpcError({
      code: "FORBIDDEN",
      message: "工作目录仅限当前实例的隔离目录内（home / workspace）",
    });
  };

  const browse = (requested?: string) => {
    const root = homeDir();
    const candidate = requested && requested.trim() ? path.resolve(root, requested.trim()) : root;
    const validation = validateExistingDirectory(candidate);
    if (!validation.ok) {
      throw new RpcError({ code: "BAD_REQUEST", message: validation.error });
    }
    assertAllowed(validation.canonicalPath);
    const canonicalHome = canonical(root);
    if (!insideRoot(validation.canonicalPath, canonicalHome)) {
      throw new RpcError({ code: "FORBIDDEN", message: "目录浏览仅限当前实例的 home 目录内" });
    }
    const current = validation.canonicalPath;
    const entries = readdirSync(current, { withFileTypes: true })
      .filter((entry) => !(current === canonicalHome && (entry.name === ".pi" || entry.name === ".hdsl-pi")))
      .filter((entry) => {
        if (entry.isDirectory()) return true;
        if (!entry.isSymbolicLink()) return false;
        try {
          const resolved = canonical(path.join(current, entry.name));
          return insideRoot(resolved, canonicalHome) && statSync(resolved).isDirectory();
        } catch {
          return false;
        }
      })
      .map((entry) => ({ name: entry.name, path: path.join(current, entry.name) }))
      .sort((a, b) => a.name.localeCompare(b.name));
    return {
      ok: true as const,
      path: current,
      root: canonicalHome,
      parent: insideRoot(path.dirname(current), canonicalHome) && current !== canonicalHome
        ? path.dirname(current)
        : null,
      directories: entries,
    };
  };

  return {
    "system.home": () => ({ home: homeDir() }),

    "system.defaultCwd": () => {
      const dir = homeDir();
      mkdirSync(dir, { recursive: true });
      allowFileRoot(dir);
      return { cwd: dir };
    },

    "system.validateCwd": (params) => {
      const { path: input } = params as { path: string };
      if (typeof input !== "string" || !input.trim()) {
        return { ok: false as const, reason: "not-found" as const, error: "Directory does not exist" };
      }
      const candidate = path.resolve(homeDir(), input.trim());
      const validation = validateExistingDirectory(candidate);
      if (!validation.ok) return validation;
      assertAllowed(validation.canonicalPath);
      allowFileRoot(validation.canonicalPath);
      return { ok: true as const, path: validation.canonicalPath };
    },

    "system.browseDirectories": (params) => {
      const body = (params ?? {}) as { path?: string };
      return browse(body.path);
    },

    "system.createDirectory": (params) => {
      const body = (params ?? {}) as { path?: unknown; name?: unknown };
      const name = typeof body.name === "string" ? body.name.trim() : "";
      if (!name || name === "." || name === ".." || /[/\\\0]/.test(name)) {
        throw new RpcError({ code: "BAD_REQUEST", message: "文件夹名称不能包含路径分隔符" });
      }
      const parent = typeof body.path === "string" && body.path.trim()
        ? path.resolve(homeDir(), body.path.trim())
        : homeDir();
      const parentCheck = validateExistingDirectory(parent);
      if (!parentCheck.ok) throw new RpcError({ code: "BAD_REQUEST", message: parentCheck.error });
      assertAllowed(parentCheck.canonicalPath);
      const target = path.join(parentCheck.canonicalPath, name);
      mkdirSync(target, { recursive: true });
      allowFileRoot(target);
      return { ok: true as const, path: target };
    },
  };
}
