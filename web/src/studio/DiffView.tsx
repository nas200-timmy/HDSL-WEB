// 文件改动的行级 unified diff 展示：新增行绿底、删除行红底、hunk 头灰底。
// AssistantTimeline 的工具行（编辑 / 写入）与应急工作台的「改动」抽屉共用。
//
// 后端 DiffUtil 输出的就是标准 `diff -u` 形状：
//   --- a/<path> / +++ b/<path>       文件头（不进正文，收进卡片标题）
//   @@ -oldStart,oldCount +newStart,newCount @@
//   ' ' 上下文 / '-' 删除 / '+' 新增 / 其余为截断提示
// 正文只保留改动的 hunk（前后各 3 行上下文），所以这里不必再裁剪。

import { useMemo } from "react";

export type DiffLineKind = "add" | "del" | "ctx" | "hunk" | "meta";

export interface DiffLine {
  kind: DiffLineKind;
  text: string;
}

export interface DiffSummary {
  /** 文件头里的目标路径（`+++ b/<path>` 去掉 `b/`）；没有则为空串。 */
  path: string;
  /** 正文行（不含 `---` / `+++` 文件头）。 */
  lines: DiffLine[];
  added: number;
  removed: number;
}

/// 把 unified diff 文本拆成带类型的行，并数出新增/删除行数。
export function parseDiff(diff: string): DiffSummary {
  const out: DiffLine[] = [];
  let added = 0;
  let removed = 0;
  let path = "";
  let inBody = false;
  for (const raw of diff.split("\n")) {
    if (!inBody) {
      if (raw.startsWith("--- ")) continue;
      if (raw.startsWith("+++ ")) {
        path = raw.slice(4).trim().replace(/^b\//, "");
        continue;
      }
    }
    if (raw.startsWith("@@")) {
      inBody = true;
      out.push({ kind: "hunk", text: raw });
      continue;
    }
    if (raw.startsWith("+++") && !inBody) continue;
    if (raw.startsWith("+")) {
      added++;
      out.push({ kind: "add", text: raw.slice(1) });
      continue;
    }
    if (raw.startsWith("-")) {
      removed++;
      out.push({ kind: "del", text: raw.slice(1) });
      continue;
    }
    if (raw.startsWith(" ")) {
      out.push({ kind: "ctx", text: raw.slice(1) });
      continue;
    }
    if (raw.trim() === "") continue;
    out.push({ kind: "meta", text: raw });
  }
  return { path, lines: out, added, removed };
}

/// 只数新增/删除行数（行摘要用，不构建行数组；同样跳过 `---` / `+++` 文件头）。
export function diffStats(diff: string): { added: number; removed: number } {
  let added = 0;
  let removed = 0;
  let inBody = false;
  for (const raw of diff.split("\n")) {
    if (!inBody) {
      if (raw.startsWith("--- ") || raw.startsWith("+++ ")) continue;
      if (raw.startsWith("@@")) inBody = true;
      else continue;
    }
    if (raw.startsWith("@@")) continue;
    if (raw.startsWith("+")) added++;
    else if (raw.startsWith("-")) removed++;
  }
  return { added, removed };
}

/// diff 卡片：可选文件头（路径 + `+N -M`）与主体行；超过 maxLines 行时收起尾部并提示。
export function DiffView({
  diff,
  showHeader = true,
  maxLines = 400,
}: {
  diff: string;
  showHeader?: boolean;
  maxLines?: number;
}) {
  const summary = useMemo(() => parseDiff(diff), [diff]);
  const shown = summary.lines.slice(0, maxLines);
  const rest = summary.lines.length - shown.length;
  return (
    <div className="studio-diff">
      {showHeader && (
        <div className="studio-diff-head">
          <span className="studio-diff-path" title={summary.path}>
            {summary.path || "diff"}
          </span>
          {summary.added > 0 && <span className="studio-diff-count add">+{summary.added}</span>}
          {summary.removed > 0 && <span className="studio-diff-count del">-{summary.removed}</span>}
        </div>
      )}
      <div className="studio-diff-body">
        {shown.map((line, i) => {
          if (line.kind === "hunk" || line.kind === "meta") {
            return <div key={i} className={`studio-diff-line ${line.kind}`}>{line.text}</div>;
          }
          return (
            <div key={i} className={`studio-diff-line ${line.kind}`}>
              <span className="studio-diff-mark" aria-hidden="true">
                {line.kind === "add" ? "+" : line.kind === "del" ? "-" : " "}
              </span>
              <span className="studio-diff-code">{line.text || " "}</span>
            </div>
          );
        })}
        {rest > 0 && (
          <div className="studio-diff-line meta">… 还有 {rest} 行（仅显示前 {maxLines} 行）</div>
        )}
      </div>
    </div>
  );
}
