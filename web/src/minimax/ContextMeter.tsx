import { useEffect, useState } from "react";
import type { ContextSnapshot } from "./types";
import {
  buildContextSegments,
  formatTokenCount,
  formatTokensExact,
} from "./contextUsage";
import { IconClose, IconRefresh } from "./MinimaxIcons";

export interface LastCompactionSummary {
  tokensBefore?: number;
  tokensAfter?: number;
  messagesBefore?: number;
  messagesAfter?: number;
  atMs: number;
}

interface Props {
  snapshot: ContextSnapshot | null;
  isDraft: boolean;
  running: boolean;
  compressing: boolean;
  lastCompaction: LastCompactionSummary | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onCompress: () => void;
  onRefresh: () => Promise<void>;
}

export function ContextMeter(props: Props) {
  const { snapshot, open, onOpenChange, compressing } = props;
  const [confirming, setConfirming] = useState(false);
  const [refreshing, setRefreshing] = useState(false);

  useEffect(() => {
    if (!open) setConfirming(false);
  }, [open]);

  useEffect(() => {
    if (!open) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") {
        e.stopPropagation();
        onOpenChange(false);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [open, onOpenChange]);

  const hasData = Boolean(snapshot && snapshot.usedTokens >= 0 && snapshot.contextWindowTokens > 0);
  const used = hasData ? snapshot!.usedTokens : undefined;
  const total = hasData ? snapshot!.contextWindowTokens : undefined;
  const ratio = hasData && total ? Math.min(1, Math.max(0, used! / total)) : 0;
  const pct = hasData && total ? Math.round((used! / total) * 100) : null;
  const remaining = hasData && total ? Math.max(0, total - used!) : undefined;

  const r = 10;
  const c = 2 * Math.PI * r;
  const dash = ratio * c;
  const ringStroke = pct !== null && pct >= 85 ? "var(--mm-danger)" : pct !== null && pct >= 65 ? "var(--mm-accent)" : "var(--mm-text-secondary)";

  const sourceLabel = snapshot?.source === "PROVIDER_USAGE_ANCHORED"
    ? "官方实测"
    : snapshot?.source === "LOCAL_ESTIMATE"
      ? "本地估算"
      : snapshot?.source === "FALLBACK_INPUT"
        ? "输入估算"
        : null;

  const segments = buildContextSegments(snapshot);

  const handleRefresh = async () => {
    if (refreshing) return;
    setRefreshing(true);
    try {
      await props.onRefresh();
    } finally {
      setRefreshing(false);
    }
  };

  const triggerTitle = compressing
    ? "正在压缩上下文…点击查看进度"
    : pct !== null
      ? `上下文占用 ${pct}%（点击查看详情，不会直接压缩）`
      : "查看上下文占用详情";

  return (
    <div className="mm-context-meter">
      <button
        type="button"
        className={`mm-context-meter-btn${open ? " open" : ""}${compressing ? " compressing" : ""}`}
        title={triggerTitle}
        aria-label="上下文占用详情"
        aria-expanded={open}
        onClick={() => onOpenChange(!open)}
      >
        <svg width={22} height={22} viewBox="0 0 24 24" aria-hidden="true">
          <circle cx="12" cy="12" r={r} fill="none" stroke="var(--mm-border)" strokeWidth="2.2" />
          {ratio > 0 && (
            <circle
              cx="12"
              cy="12"
              r={r}
              fill="none"
              stroke={ringStroke}
              strokeWidth="2.2"
              strokeDasharray={`${dash} ${c}`}
              transform="rotate(-90 12 12)"
              strokeLinecap="round"
            />
          )}
        </svg>
        {pct !== null && <span className="mm-context-meter-pct">{pct}%</span>}
      </button>

      {open && (
        <>
          <div className="mm-pop-backdrop" onClick={() => onOpenChange(false)} />
          <div className="mm-ctx-card mm-pop-surface" role="dialog" aria-label="上下文占用详情">
            <div className="mm-ctx-head">
              <span className="mm-ctx-title">上下文占用</span>
              {sourceLabel && <span className="mm-ctx-source">{sourceLabel}</span>}
              <span className="mm-bar-spacer" />
              <button
                type="button"
                className="mm-ctx-icon-btn"
                title="重新读取当前会话占用"
                disabled={refreshing || props.isDraft}
                onClick={() => void handleRefresh()}
              >
                <IconRefresh size={13} className={refreshing ? "mm-spin-slow" : undefined} />
              </button>
              <button type="button" className="mm-ctx-icon-btn" title="关闭" onClick={() => onOpenChange(false)}>
                <IconClose size={14} />
              </button>
            </div>

            <div className="mm-ctx-budget">
              <div className={`mm-ctx-pct-big${pct !== null && pct >= 85 ? " warn" : ""}`}>
                {pct !== null ? `${pct}%` : "—"}
              </div>
              <div className="mm-ctx-budget-nums">
                {hasData && total !== undefined ? (
                  <>
                    <div>已用 <b>{formatTokenCount(used)}</b> / {formatTokenCount(total)} tokens</div>
                    <div className="mm-ctx-muted" title={`精确数值：${formatTokensExact(used)} / ${formatTokensExact(total)}`}>
                      剩余可用约 {formatTokenCount(remaining)} · 共 {formatTokensExact(total)}
                    </div>
                  </>
                ) : (
                  <div className="mm-ctx-muted">
                    {props.isDraft ? "发送首条消息创建会话后显示占用" : "暂无测量数据，可点击右上角刷新"}
                  </div>
                )}
              </div>
            </div>

            <div className="mm-ctx-bar-track" aria-hidden="true">
              {segments.map((seg) => (
                <div
                  key={seg.kind}
                  style={{ width: `${(seg.windowRatio * 100).toFixed(3)}%`, background: seg.color }}
                  title={`${seg.label}：${formatTokensExact(seg.tokens)} tokens`}
                />
              ))}
            </div>

            {hasData && segments.length > 0 && (
              <div className="mm-ctx-seg-list">
                {segments.map((seg) => (
                  <div className="mm-ctx-seg-row" key={seg.kind}>
                    <span className="mm-ctx-dot" style={{ background: seg.color }} />
                    <span className="mm-ctx-seg-name">{seg.label}</span>
                    <span className="mm-ctx-seg-val" title={`${formatTokensExact(seg.tokens)} tokens`}>
                      {formatTokenCount(seg.tokens)}
                    </span>
                    <span className="mm-ctx-seg-pct">
                      {total && total > 0 ? `${Math.round((seg.tokens / total) * 1000) / 10}%` : ""}
                    </span>
                  </div>
                ))}
              </div>
            )}

            {props.lastCompaction && (
              <div className="mm-ctx-last-compact">
                上次压缩：{formatTokenCount(props.lastCompaction.tokensBefore)} → {formatTokenCount(props.lastCompaction.tokensAfter)} tokens
              </div>
            )}

            {compressing && (
              <div className="mm-ctx-busy-note">
                <span className="mm-row-spinner sm" />
                <span>正在压缩上下文，通常需要 10 秒到数分钟，完成后自动刷新…</span>
              </div>
            )}

            <div className="mm-ctx-foot">
              {props.isDraft ? (
                <span className="mm-ctx-muted small">草稿会话暂无可压缩的历史</span>
              ) : confirming && !compressing ? (
                <div className="mm-ctx-confirm-box">
                  <div className="mm-ctx-confirm-text">
                    确认压缩当前会话上下文？旧对话会折叠为摘要（可能耗时 1–2 分钟），不会改动工作区文件。
                  </div>
                  <div className="mm-ctx-confirm-actions">
                    <button type="button" className="mm-btn mm-btn-ghost mm-small-btn" onClick={() => setConfirming(false)}>
                      取消
                    </button>
                    <button
                      type="button"
                      className="mm-btn mm-btn-primary mm-small-btn"
                      onClick={() => { setConfirming(false); props.onCompress(); }}
                    >
                      确认压缩
                    </button>
                  </div>
                </div>
              ) : (
                <>
                  {props.running && !compressing && (
                    <span className="mm-ctx-muted small">任务运行中，需先停止才能压缩</span>
                  )}
                  <span className="mm-bar-spacer" />
                  <button
                    type="button"
                    className="mm-btn mm-btn-secondary mm-small-btn"
                    disabled={compressing}
                    onClick={() => setConfirming(true)}
                  >
                    压缩上下文
                  </button>
                </>
              )}
            </div>
          </div>
        </>
      )}
    </div>
  );
}
