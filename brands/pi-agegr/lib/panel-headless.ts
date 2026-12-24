import { realpathSync } from "node:fs";
import { homedir } from "node:os";
import path from "node:path";

/// Panel headless-mode directories: the instance's isolated persistent home
/// (`HDSL_PI_HOME_DIR`, e.g. `/data/brands/pi-web/instances/<id>/home`) is the
/// default working directory and the only browsable root (plus the legacy
/// `workspace/` root for existing sessions). Mirrors pi-desktop's host-directories.

export function panelHomeRoot(): string {
  const value = process.env.HDSL_PI_HOME_DIR?.trim() || process.env.HOME?.trim();
  return path.resolve(value || homedir());
}

export function panelWorkspaceRoot(): string | null {
  const value = process.env.HDSL_PI_WORKSPACE_DIR?.trim();
  return value ? path.resolve(value) : null;
}

export function panelDefaultCwd(): string {
  const value = process.env.HDSL_PI_DEFAULT_CWD?.trim();
  return path.resolve(value || panelHomeRoot());
}

export function canonicalPath(target: string): string {
  try {
    const real = realpathSync.native ?? realpathSync;
    return path.resolve(real(target));
  } catch {
    return path.resolve(target);
  }
}

export function isPathInside(target: string, root: string): boolean {
  const canonicalTarget = canonicalPath(target);
  const canonicalRoot = canonicalPath(root);
  if (canonicalTarget === canonicalRoot) return true;
  return canonicalTarget.startsWith(`${canonicalRoot}${path.sep}`);
}

export function isPanelHomePath(target: string): boolean {
  return isPathInside(target, panelHomeRoot());
}

export function isPanelAllowedPath(target: string): boolean {
  if (isPanelHomePath(target)) return true;
  const workspace = panelWorkspaceRoot();
  return workspace !== null && isPathInside(target, workspace);
}

/** Internal state directories hidden at the instance home root. */
export function isHiddenPanelEntry(name: string): boolean {
  return name === ".pi" || name === ".hdsl-pi" || name === ".pi-web";
}
