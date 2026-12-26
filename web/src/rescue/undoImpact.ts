/*
 * 统计一段（即将被撤回的）回合里模型动过哪些文件，用于：
 *   1. 撤回确认弹窗里给用户列名单；
 *   2. 撤回成功后的结果提示。
 *
 * 只认「真正执行过」的工具调用：预生成占位（prepared）或仍在 pending 且无输出结果
 * 的调用不当作已落盘改动，避免把「被按停但没来得及执行」的操作误列成已污染文件。
 */

export interface UndoToolCallView {
  name: string;
  args?: Record<string, unknown>;
  result?: Record<string, unknown> | null;
  pending?: boolean;
  prepared?: boolean;
}

export interface ImpactedFile {
  path: string;
  /** 展示用动作标签（如「写入」「编辑」「JSON 修改」「补丁」）。 */
  action: string;
  /** 对该文件发起改动的次数。 */
  times: number;
}

export interface UndoWorkspaceImpact {
  files: ImpactedFile[];
  /** 是否出现过 git commit/checkout/reset/push 等改变版本库状态的命令。 */
  gitMutated: boolean;
  /** 是否执行过 Bash / shell 命令（可能产生未在文件工具名单里的副作用）。 */
  shellRan: boolean;
  /** 子 Agent 是否启动过（子 Agent 也可能改文件）。 */
  subagentRan: boolean;
}

const WRITE_TOOLS: Record<string, string> = {
  Write: "写入",
  Edit: "编辑",
  Patch: "补丁",
  JsonEdit: "JSON 修改",
  CopyDir: "复制/覆盖",
  root_file: "Root 写入",
  Archive: "解压/打包",
};

function strArg(args: Record<string, unknown> | undefined, key: string): string {
  const v = args?.[key];
  return typeof v === "string" ? v : "";
}

function isExecuted(call: UndoToolCallView): boolean {
  if (call.prepared) return false;
  if (call.result && call.result.isError === true) return false;
  if (call.pending) {
    const r = call.result;
    return !!r && (typeof r.output === "string" || typeof r.path === "string") && r.isError !== true;
  }
  return true;
}

export function collectUndoWorkspaceImpact(calls: readonly UndoToolCallView[]): UndoWorkspaceImpact {
  const map = new Map<string, ImpactedFile>();
  let gitMutated = false;
  let shellRan = false;
  let subagentRan = false;

  for (const call of calls) {
    if (!isExecuted(call)) continue;
    const action = WRITE_TOOLS[call.name];
    if (action) {
      // Archive 的解压目标是 dest，其余以 path 为主，CopyDir 看 dest。
      const p = (call.name === "Archive" || call.name === "CopyDir")
        ? (strArg(call.args, "dest") || strArg(call.args, "path"))
        : strArg(call.args, "path");
      if (p) {
        const prev = map.get(p);
        if (prev) prev.times += 1;
        else map.set(p, { path: p, action, times: 1 });
      }
    }
    if (call.name === "Bash") {
      shellRan = true;
      const cmd = strArg(call.args, "command") || strArg(call.args, "script");
      if (/\bgit\b[^\n;&|]*\b(commit|checkout|reset|restore|switch|push|pull|merge|rebase)\b/.test(cmd)
          || /\brm\s+|\bmv\s+|\bcp\s+|\bsed\s+[^;\n]*\s-i\b/.test(cmd)) {
        gitMutated = true;
      }
    }
    if (call.name === "Git") {
      const act = strArg(call.args, "action");
      if (["commit", "checkout", "reset", "push", "pull", "merge", "rebase", "cherry-pick", "stash", "rm", "mv", "add"].includes(act)) {
        gitMutated = true;
      }
    }
    if (call.name === "Agent") subagentRan = true;
  }

  return { files: Array.from(map.values()), gitMutated, shellRan, subagentRan };
}
