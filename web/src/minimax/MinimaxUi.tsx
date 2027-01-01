import { useEffect, useState, type ReactNode } from "react";
import { CheckIcon, CloseIcon, KeyboardArrowDownIcon } from "../components/icons";

export function IconBtn({
  title,
  onClick,
  children,
  disabled,
  className = "",
  active,
}: {
  title: string;
  onClick?: () => void;
  children: ReactNode;
  disabled?: boolean;
  className?: string;
  active?: boolean;
}) {
  return (
    <button
      type="button"
      className={`mm-icon-btn${active ? " active" : ""}${className ? " " + className : ""}`}
      title={title}
      aria-label={title}
      disabled={disabled}
      onClick={(e) => {
        e.stopPropagation();
        onClick?.();
      }}
    >
      {children}
    </button>
  );
}

export function formatRelativeTime(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return "";
  const diff = Date.now() - ts;
  if (diff < 45_000) return "刚刚";
  if (diff < 3_600_000) return `${Math.max(1, Math.floor(diff / 60_000))} 分钟前`;
  if (diff < 86_400_000) return `${Math.max(1, Math.floor(diff / 3_600_000))} 小时前`;
  const d = new Date(ts);
  const pad = (n: number) => String(n).padStart(2, "0");
  if (diff < 7 * 86_400_000) return `${Math.floor(diff / 86_400_000)} 天前`;
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
}

export function prettyJson(text: string, maxChars = 12000): string {
  if (!text) return "";
  let out = text;
  try {
    const parsed = JSON.parse(text);
    out = JSON.stringify(parsed, null, 2);
  } catch {
    // 非 JSON 原文显示。
  }
  if (out.length > maxChars) return out.slice(0, maxChars) + `\n…（已截断，共 ${out.length} 字符）`;
  return out;
}

export function shortWorkspace(ws: string): string {
  if (!ws) return "";
  const parts = ws.replace(/\\/g, "/").split("/").filter(Boolean);
  if (parts.length <= 2) return ws;
  return parts.slice(-2).join("/");
}

const TOOL_NAME_MAP: Record<string, string> = {
  bash: "运行命令",
  shell: "运行命令",
  terminal: "终端命令",
  read: "读取文件",
  write: "写入文件",
  edit: "编辑文件",
  grep: "搜索内容",
  glob: "查找文件",
  web_search: "网络搜索",
  web_fetch: "抓取网页",
  run_code: "代码编排",
  run_script: "执行脚本",
  ask_user: "向你提问",
  task: "委派子代理",
  todo_write: "更新待办",
};

export function toolDisplayName(name: string): string {
  const key = name.toLowerCase();
  return TOOL_NAME_MAP[key] || name || "工具";
}

export function toolSummary(input: string): string {
  if (!input) return "";
  try {
    const o = JSON.parse(input) as Record<string, unknown>;
    for (const k of ["command", "file_path", "filePath", "path", "pattern", "query", "url", "description", "prompt"]) {
      const v = o[k];
      if (typeof v === "string" && v.trim()) {
        const oneLine = v.replace(/\s+/g, " ").trim();
        return oneLine.length > 110 ? oneLine.slice(0, 110) + "…" : oneLine;
      }
    }
  } catch {
    // 非 JSON 参数取首行。
  }
  const firstLine = input.replace(/\s+/g, " ").trim();
  return firstLine.length > 110 ? firstLine.slice(0, 110) + "…" : firstLine;
}

export function toolStatusLabel(status: number): string {
  switch (status) {
    case 1:
      return "执行中";
    case 2:
      return "已完成";
    case 3:
      return "失败";
    case 4:
      return "生成参数中";
    case 5:
      return "准备执行";
    default:
      return "已调用";
  }
}

export function ContextRing({
  used,
  total,
  size = 24,
  onClick,
}: {
  used?: number;
  total?: number;
  size?: number;
  onClick?: () => void;
}) {
  const ratio = used && total && total > 0 ? Math.min(1, Math.max(0, used / total)) : 0;
  const pct = used && total && total > 0 ? Math.round((used / total) * 100) : null;
  const r = 10;
  const c = 2 * Math.PI * r;
  const dash = ratio * c;
  const stroke = pct !== null && pct >= 90 ? "var(--mm-danger)" : "var(--mm-text-secondary)";
  const title = pct !== null
    ? `上下文占用 ${pct}%（${used} / ${total} tokens）${onClick ? " · 点击压缩上下文" : ""}`
    : `上下文占用将在首轮回复后显示${onClick ? " · 点击压缩上下文" : ""}`;
  return (
    <button type="button" className="mm-context-ring" title={title} aria-label={title} onClick={onClick}>
      <svg width={size} height={size} viewBox="0 0 24 24">
        <circle cx="12" cy="12" r={r} fill="none" stroke="var(--mm-border)" strokeWidth="2.2" />
        {ratio > 0 && (
          <circle
            cx="12"
            cy="12"
            r={r}
            fill="none"
            stroke={stroke}
            strokeWidth="2.2"
            strokeDasharray={`${dash} ${c}`}
            transform="rotate(-90 12 12)"
            strokeLinecap="round"
          />
        )}
      </svg>
      {pct !== null && <span className="mm-context-pct">{pct}%</span>}
    </button>
  );
}

export interface MmModalProps {
  open: boolean;
  title: ReactNode;
  children: ReactNode;
  onClose?: () => void;
  closeOnBackdrop?: boolean;
  wide?: boolean;
  hideClose?: boolean;
  footer?: ReactNode;
}

/** MiniMax 工作台自有弹窗（不依赖面板 Dialog 与 Monet 样式）。 */
export function MmModal({ open, title, children, onClose, closeOnBackdrop = true, wide, hideClose, footer }: MmModalProps) {
  useEffect(() => {
    if (!open || !closeOnBackdrop) return;
    const onKey = (e: KeyboardEvent) => { if (e.key === "Escape") onClose?.(); };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, closeOnBackdrop, onClose]);

  if (!open) return null;
  return (
    <div
      className="mm-modal-backdrop"
      onMouseDown={(e) => { if (closeOnBackdrop && e.target === e.currentTarget) onClose?.(); }}
    >
      <div className={`mm-modal${wide ? " wide" : ""}`} role="dialog" aria-modal="true">
        <div className="mm-modal-head">
          <div className="mm-modal-title">{title}</div>
          {!hideClose && (
            <button type="button" className="mm-modal-close" onClick={() => onClose?.()} aria-label="关闭">
              <CloseIcon size={18} />
            </button>
          )}
        </div>
        <div className="mm-modal-body">{children}</div>
        {footer && <div className="mm-modal-foot">{footer}</div>}
      </div>
    </div>
  );
}

export function MmConfirm({
  open,
  title,
  message,
  confirmLabel = "确定",
  cancelLabel = "取消",
  danger,
  busy,
  onConfirm,
  onCancel,
}: {
  open: boolean;
  title: string;
  message: ReactNode;
  confirmLabel?: string;
  cancelLabel?: string;
  danger?: boolean;
  busy?: boolean;
  onConfirm: () => void;
  onCancel: () => void;
}) {
  return (
    <MmModal
      open={open}
      title={title}
      onClose={() => { if (!busy) onCancel(); }}
      footer={
        <>
          <button type="button" className="mm-btn mm-btn-ghost" disabled={busy} onClick={onCancel}>{cancelLabel}</button>
          <button type="button" className={`mm-btn ${danger ? "mm-btn-danger" : "mm-btn-primary"}`} disabled={busy} onClick={onConfirm}>
            {busy ? "处理中…" : confirmLabel}
          </button>
        </>
      }
    >
      <div className="mm-confirm-text">{message}</div>
    </MmModal>
  );
}

export interface DropdownOptionItem {
  value: string;
  label: string;
  hint?: string;
}

/** 圆角胶囊弹层下拉（替代浏览器原生 select，贴近官方桌面端选择器）。 */
export function PillDropdown({
  value,
  options,
  onChange,
  title,
  disabled,
  className = "",
  icon,
  align = "left",
}: {
  value: string;
  options: DropdownOptionItem[];
  onChange: (value: string) => void;
  title?: string;
  disabled?: boolean;
  className?: string;
  icon?: ReactNode;
  align?: "left" | "right";
}) {
  const [open, setOpen] = useState(false);
  const current = options.find((o) => o.value === value);
  return (
    <div className={`mm-pill-dropdown${className ? " " + className : ""}`}>
      <button
        type="button"
        className={`mm-pill-trigger${open ? " open" : ""}`}
        title={title}
        disabled={disabled}
        onClick={() => setOpen((v) => !v)}
      >
        {icon && <span className="mm-pill-trigger-icon">{icon}</span>}
        <span className="mm-pill-trigger-label">{current ? current.label : value}</span>
        <KeyboardArrowDownIcon size={12} className="mm-pill-caret" />
      </button>
      {open && (
        <>
          <div className="mm-pop-backdrop" onClick={() => setOpen(false)} />
          <div className={`mm-pill-menu${align === "right" ? " align-right" : ""}`}>
            {options.map((opt) => (
              <button
                type="button"
                key={opt.value}
                className={`mm-pill-option${opt.value === value ? " selected" : ""}`}
                onClick={() => { onChange(opt.value); setOpen(false); }}
              >
                <span className="mm-pill-option-text">
                  <span className="mm-pill-option-label">{opt.label}</span>
                  {opt.hint && <span className="mm-pill-option-hint">{opt.hint}</span>}
                </span>
                {opt.value === value && <CheckIcon size={14} />}
              </button>
            ))}
          </div>
        </>
      )}
    </div>
  );
}
