/// OpenCode 的版本目录只保留两条线：
/// - 2.6.0+：`@opencode/cli`（官方二进制内嵌 Rune Web，serve 直接伺服，免源码构建）；
/// - 1.x：`opencode-ai`（`web` 子命令；面板目录只保留最新约 30 个版本）。
/// 2.0–2.5 的源码构建兼容方式已彻底移除，不再出现在目录中。
export type OpencodeVersionLine = "2.6+" | "1.x";

export const OPENCODE_VERSION_LINES: readonly OpencodeVersionLine[] = ["2.6+", "1.x"];

export function versionMajor(version: string): number {
  return Number.parseInt(version.split(".")[0] ?? "0", 10) || 0;
}

export function opencodeVersionLine(version: string): OpencodeVersionLine {
  const parts = version.trim().split(".");
  const major = Number.parseInt(parts[0] ?? "0", 10) || 0;
  const minor = Number.parseInt(parts[1] ?? "0", 10) || 0;
  if (major > 2 || (major === 2 && minor >= 6)) return "2.6+";
  return "1.x";
}

export function opencodeLineLabel(line: OpencodeVersionLine): string {
  return line === "2.6+" ? "2.6+（内置 Web UI · 直接反代）" : "1.x（opencode-ai · 仅列最新 30 个）";
}

export function splitOpencodeVersions(versions: readonly string[]): Record<OpencodeVersionLine, string[]> {
  const lines: Record<OpencodeVersionLine, string[]> = { "2.6+": [], "1.x": [] };
  for (const version of versions) {
    const line = opencodeVersionLine(version);
    if (line === "1.x" && versionMajor(version) === 2) continue; // 2.0–2.5 never shown
    lines[line].push(version);
  }
  return lines;
}

export function visibleOpencodeVersions(
  versions: readonly string[],
  hidden: ReadonlySet<OpencodeVersionLine>,
): string[] {
  return versions.filter((version) => {
    const line = opencodeVersionLine(version);
    if (line === "1.x" && versionMajor(version) === 2) return false;
    return !hidden.has(line);
  });
}
