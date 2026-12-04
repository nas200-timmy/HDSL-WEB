// shell_exec 的结果显示：命令、退出码、输出。
// 面板那边 agent 工具的呈现是「一行摘要 + 展开看细节」；这里同理，但命令和
// stdout 单独成块，不再把整个结果 JSON 摊给用户看。

const MAX_INLINE_COMMAND = 80;

export interface ShellResult {
  command?: unknown;
  output?: unknown;
  exitCode?: unknown;
  truncated?: unknown;
  cwd?: unknown;
  shell?: unknown;
  error?: unknown;
  message?: unknown;
}

function text(value: unknown): string {
  return typeof value === "string" ? value : "";
}

/// 折叠态摘要：成功说退出码，失败说原因。
export function shellStepState(result: ShellResult): string {
  const error = text(result.error);
  if (error) {
    if (error === "permission_denied") return "未执行 · 权限限制";
    if (error === "denied_by_user") return "未执行 · 已拒绝";
    if (error === "timeout") return "已终止 · 超时";
    return `未执行 · ${error}`;
  }
  const exit = typeof result.exitCode === "number" ? result.exitCode : null;
  if (exit === null) return "已完成";
  return exit === 0 ? "完成 · 退出码 0" : `失败 · 退出码 ${exit}`;
}

export function ShellStep({ result }: { result: ShellResult }) {
  const command = text(result.command);
  const output = text(result.output);
  const truncated = result.truncated === true;
  const exitCode = typeof result.exitCode === "number" ? result.exitCode : null;
  const error = text(result.error);
  const message = text(result.message);
  const cwd = text(result.cwd);
  const shell = text(result.shell);

  return (
    <div className="studio-shell-step">
      {command && (
        <div className="studio-shell-cmd" title={command}>
          <span className="studio-shell-prompt" aria-hidden="true">$</span>
          <span className="studio-shell-cmd-text">{command}</span>
        </div>
      )}

      {error && (
        <div className="studio-shell-error">
          <span className="studio-chip">{error}</span>
          <span className="studio-shell-error-text">{message}</span>
        </div>
      )}

      {!error && exitCode !== null && (
        <div className="studio-shell-meta">
          <span className={`studio-chip${exitCode === 0 ? " is-on" : ""}`}>
            退出码 {exitCode}
          </span>
          {shell && <span className="studio-chip">{shell}</span>}
          {cwd && <span className="studio-chip studio-shell-cwd" title={cwd}>{cwd}</span>}
        </div>
      )}

      {output.trim() !== "" && (
        <pre className="studio-shell-output">{output}</pre>
      )}

      {!error && output.trim() === "" && exitCode !== null && (
        <div className="studio-muted studio-shell-empty">命令没有输出。</div>
      )}

      {truncated && (
        <div className="studio-muted studio-shell-truncated">输出过长已截断。</div>
      )}
    </div>
  );
}

/// 折叠态里显示的命令摘要（超过长度就截断）。
export function shellCommandSummary(result: ShellResult): string {
  const command = text(result.command);
  if (!command) return "执行命令";
  return command.length > MAX_INLINE_COMMAND
    ? `${command.slice(0, MAX_INLINE_COMMAND)}…`
    : command;
}
