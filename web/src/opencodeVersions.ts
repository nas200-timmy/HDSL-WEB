/// OpenCode 的版本目录横跨两条发行线，安装包与运行方式都不同：
/// 1.x 走 npm 包 `opencode-ai`；2.x 走 `@opencode/cli`，网页端由面板从源码构建。
/// 版本选择器因此按线分组，并把 **2.x 放在最前**——想装新版本的人不该先翻完
/// 一整屏 1.x/0.x 才看到 2.4.x。
export type OpencodeVersionLine = "1.x" | "2.x";

/// 展示顺序固定：新线在前，旧线在后。
export const OPENCODE_VERSION_LINES: readonly OpencodeVersionLine[] = ["2.x", "1.x"];

/// 版本号的首段；解析失败按 0 处理（与旧实现一致）。
export function versionMajor(version: string): number {
  return Number.parseInt(version.split(".")[0] ?? "0", 10) || 0;
}

/// 归类：`>=2` 是 2.x（源码构建线）；1.x 与更早的 0.x 都走 `opencode-ai`。
export function opencodeVersionLine(version: string): OpencodeVersionLine {
  return versionMajor(version) >= 2 ? "2.x" : "1.x";
}

/// 把目录拆成两条线；组内顺序保持后端给的顺序（新版本在前）。
export function splitOpencodeVersions(versions: readonly string[]): Record<OpencodeVersionLine, string[]> {
  const lines: Record<OpencodeVersionLine, string[]> = { "1.x": [], "2.x": [] };
  for (const version of versions) lines[opencodeVersionLine(version)].push(version);
  return lines;
}

/// 过滤掉被用户隐藏的版本线；两条线都可见时原样返回。
export function visibleOpencodeVersions(
  versions: readonly string[],
  hidden: ReadonlySet<OpencodeVersionLine>,
): string[] {
  if (hidden.size === 0) return [...versions];
  return versions.filter((version) => !hidden.has(opencodeVersionLine(version)));
}
