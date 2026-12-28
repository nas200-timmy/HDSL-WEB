// 工具审批卡：固定在输入框上方，键盘可全程操作。
//
// 普通审批与 Kimi Code TUI 一致：
//   1 Approve once / 2 Approve for this session / 3 Reject / 4 Reject with feedback
// 离开工作区的审批换成沙箱语义：
//   1 仅本次允许 / 2 允许全部（把 agent.shell.sandbox 持久化成 all）/ 3 拒绝 / 4 拒绝并说明
// 键盘也照它：1–4 直选、Enter 确认当前项、Esc 拒绝。
// 「本会话同意」的免问范围由后端按命令的程序名记（批准过 cat 就不再问 cat，rm 仍会问），
// 对应 Kimi Code 的 "auto-approves the same kind of call for the rest of the session"。
// 第 4 项的理由会作为工具结果回到模型上下文里，它据此换做法。

import { useEffect, useRef, useState } from "react";

export interface ToolApprovalRequest {
  id: string;
  tool: string;
  summary: string;
  context: {
    command?: string;
    cwd?: string;
    purpose?: string;
    scopeKey?: string;
    /** true = 这条命令会离开工作区，选项文案与 scope 都换成沙箱语义。 */
    outsideWorkspace?: boolean;
    /** false = 解释器/高风险程序，不提供「本会话同意」（后端也会把 SESSION 降级成单次）。 */
    sessionApprovable?: boolean;
    /** 非空表示后端允许为该调用持久化一条 allow 规则（值即规则文本，仅展示用）。 */
    alwaysAllowRule?: string;
    workspace?: string;
  };
  timeoutMs?: number;
}

/** 1 同意 / 2 本轮同意 / 3 拒绝 / 4 拒绝并说明理由；可选 5 始终允许（仅传了 alwaysAllowRule 时）。 */
export type ApprovalChoice = 1 | 2 | 3 | 4 | 5;

const DEFAULT_OPTIONS: { choice: ApprovalChoice; label: string; hint: string }[] = [
  { choice: 1, label: "同意", hint: "只这一次（Approve once）" },
  { choice: 2, label: "本会话同意", hint: "本会话不再问同类命令（Approve for this session）" },
  { choice: 3, label: "拒绝", hint: "不运行（Reject）" },
  { choice: 4, label: "拒绝并说明", hint: "把理由告诉模型（Reject with feedback）" },
];

/// 解释器/高风险程序：不提供「本会话同意」，卡片只留单次/拒绝/拒绝并说明。
const ONCE_ONLY_OPTIONS: { choice: ApprovalChoice; label: string; hint: string }[] = [
  { choice: 1, label: "同意一次", hint: "只这一次（Approve once）" },
  { choice: 3, label: "拒绝", hint: "不运行（Reject）" },
  { choice: 4, label: "拒绝并说明", hint: "把理由告诉模型（Reject with feedback）" },
];

/// 离开工作区时的两项放行：单次，以及持久化成「完全权限，不再管理」。
const SANDBOX_OPTIONS: { choice: ApprovalChoice; label: string; hint: string }[] = [
  { choice: 1, label: "仅本次允许", hint: "只允许这一次离开工作区（Approve once）" },
  { choice: 2, label: "全部允许", hint: "允许全部权限，不再管理工作区边界（Allow all）" },
  { choice: 3, label: "拒绝", hint: "不运行（Reject）" },
  { choice: 4, label: "拒绝并说明", hint: "把理由告诉模型（Reject with feedback）" },
];

export function ToolApprovalDock({
  request, labelOf, onResolve,
}: {
  request: ToolApprovalRequest;
  labelOf: (name: string) => string;
  onResolve: (choice: ApprovalChoice, reason: string) => void;
}) {
  const [selected, setSelected] = useState<ApprovalChoice>(1);
  const [reason, setReason] = useState("");
  const [writing, setWriting] = useState(false);
  const boxRef = useRef<HTMLDivElement | null>(null);
  const reasonRef = useRef<HTMLTextAreaElement | null>(null);

  // 卡一出现就把键盘焦点拿过来：否则数字键会打进输入框。
  useEffect(() => {
    setSelected(1);
    setReason("");
    setWriting(false);
    boxRef.current?.focus();
  }, [request.id]);

  useEffect(() => {
    if (writing) reasonRef.current?.focus();
  }, [writing]);

  const choose = (choice: ApprovalChoice) => {
    if (choice === 4) {
      setSelected(4);
      setWriting(true);
      return;
    }
    onResolve(choice, "");
  };

  const onKeyDown = (event: React.KeyboardEvent) => {
    if (writing) {
      // 写理由时把键盘还给文本框，只留 Esc 取消、Ctrl+Enter 提交。
      if (event.key === "Escape") {
        event.preventDefault();
        setWriting(false);
        boxRef.current?.focus();
      } else if (event.key === "Enter" && (event.ctrlKey || event.metaKey)) {
        event.preventDefault();
        onResolve(4, reason.trim());
      }
      return;
    }
    if (event.key === "1" || event.key === "2" || event.key === "3" || event.key === "4" || event.key === "5") {
      event.preventDefault();
      // 解释器/高风险程序不提供「2 本会话同意」：2 键不响应，避免按错成批量放行。
      if (onceOnly && event.key === "2") return;
      if (event.key === "5" && !persistentRule) return;
      choose(Number(event.key) as ApprovalChoice);
      return;
    }
    if (event.key === "Enter") {
      event.preventDefault();
      choose(selected);
      return;
    }
    if (event.key === "Escape") {
      // 与 Kimi Code 一致：Esc 就是拒绝。
      event.preventDefault();
      onResolve(3, "");
      return;
    }
    if (event.key === "ArrowRight" || event.key === "ArrowDown") {
      event.preventDefault();
      const order = options.map((option) => option.choice);
      const at = order.indexOf(selected);
      setSelected(order[(at + 1) % order.length] ?? order[0]);
      return;
    }
    if (event.key === "ArrowLeft" || event.key === "ArrowUp") {
      event.preventDefault();
      const order = options.map((option) => option.choice);
      const at = order.indexOf(selected);
      setSelected(order[(at - 1 + order.length) % order.length] ?? order[0]);
    }
  };

  const command = request.context?.command ?? "";
  const program = (request.context?.scopeKey ?? "").replace(/^Bash:/, "");
  const outside = request.context?.outsideWorkspace === true;
  const onceOnly = request.context?.sessionApprovable === false;
  const persistentRule = !outside && request.context?.alwaysAllowRule
    ? { choice: 5 as ApprovalChoice, label: "始终允许", hint: `以后所有会话都不再询问：${request.context.alwaysAllowRule}` }
    : null;
  const options: { choice: ApprovalChoice; label: string; hint: string }[] = outside
    ? SANDBOX_OPTIONS : onceOnly ? [...ONCE_ONLY_OPTIONS.slice(0, 1), ...(persistentRule ? [persistentRule] : []), ...ONCE_ONLY_OPTIONS.slice(1)]
    : [...DEFAULT_OPTIONS.slice(0, 2), ...(persistentRule ? [persistentRule] : []), ...DEFAULT_OPTIONS.slice(2)];

  return (
    <div
      className="studio-toolapproval"
      role="alertdialog"
      aria-label="工具需要授权"
      tabIndex={-1}
      ref={boxRef}
      onKeyDown={onKeyDown}
    >
      <div className="studio-toolapproval-head">
        <span className="studio-toolapproval-title">
          {outside ? "离开工作区需要授权" : `${labelOf(request.tool)}需要授权`}
        </span>
        {request.context?.cwd && (
          <span className="studio-toolapproval-cwd" title={request.context.cwd}>
            {request.context.cwd}
          </span>
        )}
      </div>
      {command && <pre className="studio-toolapproval-command">{command}</pre>}
      {!command && request.summary && (
        <pre className="studio-toolapproval-command">{request.summary}</pre>
      )}
      {request.context?.purpose && (
        <div className="studio-toolapproval-purpose">{request.context.purpose}</div>
      )}
      {writing ? (
        <div className="studio-toolapproval-reason">
          <textarea
            ref={reasonRef}
            value={reason}
            rows={2}
            placeholder="为什么拒绝？这句话会作为工具结果告诉模型（Ctrl+Enter 提交，Esc 返回）"
            onChange={(event) => setReason(event.target.value)}
          />
          <div className="studio-toolapproval-actions">
            <button className="btn btn-primary" onClick={() => onResolve(4, reason.trim())}>
              拒绝并发送理由
            </button>
            <button
              className="btn btn-text"
              onClick={() => {
                setWriting(false);
                boxRef.current?.focus();
              }}
            >
              返回
            </button>
          </div>
        </div>
      ) : (
        <div className="studio-toolapproval-actions">
          {options.map((option) => (
            <button
              key={option.choice}
              className={`btn ${option.choice === 1 ? "btn-primary" : "btn-outline"}${
                selected === option.choice ? " is-selected" : ""}`}
              title={`${option.hint}（按 ${option.choice}）`}
              onMouseEnter={() => setSelected(option.choice)}
              onClick={() => choose(option.choice)}
            >
              {option.choice} {option.label}
            </button>
          ))}
        </div>
      )}
      {!writing && (
        <div className="studio-toolapproval-hint">
          {persistentRule ? "按 1–5 选择" : "按 1–4 选择"}，Enter 确认，Esc 拒绝
          {outside
            ? "；选 2 后不再管理离开工作区的授权"
            : onceOnly
              ? "；解释器/高风险程序只允许单次同意，本会话不再询问不适用"
              : program ? `；选 2 后本会话不再询问 ${program} 命令` : ""}
        </div>
      )}
    </div>
  );
}
