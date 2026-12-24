/// OpenCode 的版本目录按发行与运行方式分三组：
/// 2.6+ 走 `@opencode/cli`（官方二进制内嵌 Rune Web，serve 直接伺服，无需 Bun）；
/// 2.0–2.5 走 `@opencode/cli` + 面板源码构建 packages/app（需 Bun，仅 2.4–2.5 可挂载）；
/// 1.x 及更早走老包 `opencode-ai`。
export type OpencodeVersionLine = "2.6+" | "2.0-2.5" | "1.x";

/// 展示顺序固定：最新线在前，旧线在后。
export const OPENCODE_VERSION_LINES: readonly OpencodeVersionLine[] = ["2.6+", "2.0-2.5", "1.x"];

export function versionMajor(version: string): number {
  return Number.parseInt(version.split(".")[0] ?? "0", 10) || 0;
}

export function opencodeVersionLine(version: string): OpencodeVersionLine {
  const parts = version.trim().split(".");
  const major = Number.parseInt(parts[0] ?? "0", 10) || 0;
  const minor = Number.parseInt(parts[1] ?? "0", 10) || 0;
  if (major > 2 || (major === 2 && minor >= 6)) return "2.6+";
  if (major === 2) return "2.0-2.5";
  return "1.x";
}

export function opencodeLineLabel(line: OpencodeVersionLine): string {
  if (line === "2.6+") return "2.6+（内置 Web UI · 免源码构建）";
  if (line === "2.0-2.5") return "2.0–2.5（源码构建 · 需 Bun，仅 2.4+ 可挂载）";
  return "1.x 及更早（opencode-ai）";
}

export function splitOpencodeVersions(versions: readonly string[]): Record<OpencodeVersionLine, string[]> {
  const lines: Record<OpencodeVersionLine, string[]> = { "2.6+": [], "2.0-2.5": [], "1.x": [] };
  for (const version of versions) lines[opencodeVersionLine(version)].push(version);
  return lines;
}

export function visibleOpencodeVersions(
  versions: readonly string[],
  hidden: ReadonlySet<OpencodeVersionLine>,
): string[] {
  if (hidden.size === 0) return [...versions];
  return versions.filter((version) => !hidden.has(opencodeVersionLine(version)));
}
