import { useState } from "react";
import { CheckCircleIcon, LightbulbIcon, WarningIcon, CloseIcon } from "../components/icons";
import { Markdown } from "../pages/chat/Markdown";
import type { PermissionItem, QuestionItem, QuestionStep } from "./types";
import { prettyJson, toolSummary } from "./MinimaxUi";

export function PermissionDock({
  permissions,
  onReply,
}: {
  permissions: PermissionItem[];
  onReply: (p: PermissionItem, reply: 0 | 1 | 2) => Promise<boolean>;
}) {
  if (permissions.length === 0) return null;
  return (
    <div className="mm-dock">
      <div className="mm-dock-head">
        <WarningIcon size={15} />
        <span>权限审批{permissions.length > 1 ? `（${permissions.length} 项待处理）` : ""}</span>
      </div>
      {permissions.map((p) => (
        <PermissionCard key={p.requestId} p={p} onReply={onReply} />
      ))}
    </div>
  );
}

function PermissionCard({
  p,
  onReply,
}: {
  p: PermissionItem;
  onReply: (p: PermissionItem, reply: 0 | 1 | 2) => Promise<boolean>;
}) {
  const [busy, setBusy] = useState<0 | 1 | 2 | null>(null);
  const [openRaw, setOpenRaw] = useState(false);
  const run = async (reply: 0 | 1 | 2) => {
    setBusy(reply);
    try {
      await onReply(p, reply);
    } finally {
      setBusy(null);
    }
  };
  return (
    <div className="mm-perm-card">
      <div className="mm-perm-title-row">
        <span className="mm-perm-tool">{p.toolName}</span>
        {p.sessionId && <span className="mm-perm-session">会话 {p.sessionId.slice(-8)}</span>}
      </div>
      {(p.description || p.reason) && <div className="mm-perm-desc">{p.description || p.reason}</div>}
      {p.input && <div className="mm-perm-summary">{toolSummary(p.input)}</div>}
      {p.ruleContents.length > 0 && (
        <div className="mm-perm-rules">
          {p.ruleContents.map((r, i) => <code key={i}>{r}</code>)}
        </div>
      )}
      {p.input && (
        <div>
          <button type="button" className="mm-link-btn" onClick={() => setOpenRaw((v) => !v)}>
            {openRaw ? "收起详情" : "展开完整参数"}
          </button>
          {openRaw && <pre className="mm-perm-pre">{prettyJson(p.input)}</pre>}
        </div>
      )}
      <div className="mm-perm-actions">
        <button type="button" className="mm-btn mm-btn-primary" disabled={busy !== null} onClick={() => void run(0)}>
          {busy === 0 ? "处理中…" : "允许一次"}
        </button>
        {p.allowAlways && (
          <button type="button" className="mm-btn mm-btn-secondary" disabled={busy !== null} onClick={() => void run(1)}>
            {busy === 1 ? "处理中…" : "总是允许"}
          </button>
        )}
        <button type="button" className="mm-btn mm-btn-ghost mm-deny-btn" disabled={busy !== null} onClick={() => void run(2)}>
          {busy === 2 ? "处理中…" : "拒绝"}
        </button>
      </div>
    </div>
  );
}

interface AnswerState {
  optionIds: string[];
  otherOn: boolean;
  otherText: string;
  skipped: boolean;
}

export function QuestionnaireDock({
  questions,
  onReply,
  onDismiss,
}: {
  questions: QuestionItem[];
  onReply: (q: QuestionItem, answers: Array<Record<string, unknown>>) => Promise<boolean>;
  onDismiss: (q: QuestionItem) => Promise<void>;
}) {
  if (questions.length === 0) return null;
  return (
    <div className="mm-dock mm-question-dock">
      {questions.map((q) => (
        <QuestionCard key={q.id} q={q} onReply={onReply} onDismiss={onDismiss} />
      ))}
    </div>
  );
}

function initialAnswers(q: QuestionItem): Record<string, AnswerState> {
  const map: Record<string, AnswerState> = {};
  for (const s of q.steps) {
    map[s.id] = { optionIds: [], otherOn: false, otherText: "", skipped: false };
  }
  return map;
}

function QuestionCard({
  q,
  onReply,
  onDismiss,
}: {
  q: QuestionItem;
  onReply: (q: QuestionItem, answers: Array<Record<string, unknown>>) => Promise<boolean>;
  onDismiss: (q: QuestionItem) => Promise<void>;
}) {
  const [idx, setIdx] = useState(0);
  const [answers, setAnswers] = useState<Record<string, AnswerState>>(() => initialAnswers(q));
  const [fallbackText, setFallbackText] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const steps = q.steps;
  const total = steps.length;
  const step: QuestionStep | undefined = steps[Math.min(idx, Math.max(0, total - 1))];

  const canContinue = (st: QuestionStep): boolean => {
    const a = answers[st.id];
    if (!a) return true;
    if (a.skipped) return true;
    if (!st.required) return true;
    if (a.optionIds.length > 0) return true;
    return a.otherOn && a.otherText.trim().length > 0;
  };

  const toggleOption = (st: QuestionStep, optId: string) => {
    setError("");
    setAnswers((prev) => {
      const cur = prev[st.id] ?? { optionIds: [], otherOn: false, otherText: "", skipped: false };
      if (st.selectionMode === 1) {
        const exists = cur.optionIds.includes(optId);
        return {
          ...prev,
          [st.id]: {
            ...cur,
            skipped: false,
            optionIds: exists ? cur.optionIds.filter((x) => x !== optId) : [...cur.optionIds, optId],
          },
        };
      }
      return { ...prev, [st.id]: { ...cur, skipped: false, optionIds: [optId], otherOn: false } };
    });
  };

  const submit = async (finalAnswers: Record<string, AnswerState>, useFallback: boolean) => {
    setBusy(true);
    setError("");
    let payload: Array<Record<string, unknown>>;
    if (useFallback) {
      payload = [{
        step_id: q.id,
        selected_option_ids: [],
        selected_other: true,
        other_text: fallbackText.trim(),
      }];
    } else {
      payload = steps.map((st) => {
        const a = finalAnswers[st.id] ?? { optionIds: [], otherOn: false, otherText: "", skipped: false };
        return {
          step_id: st.id,
          selected_option_ids: a.optionIds,
          selected_other: a.otherOn && a.otherText.trim().length > 0,
          ...(a.otherOn && a.otherText.trim() ? { other_text: a.otherText.trim() } : {}),
          ...(a.skipped ? { skipped: true } : {}),
        };
      });
    }
    try {
      const ok = await onReply(q, payload);
      if (!ok) setError("提交未生效，可能问卷已过期，请稍后重试。");
    } finally {
      setBusy(false);
    }
  };

  const goNext = () => {
    if (!step) return;
    if (!canContinue(step)) {
      setError("请先选择一个选项，或填写自定义回答");
      return;
    }
    setError("");
    if (idx < total - 1) setIdx((i) => i + 1);
    else void submit(answers, false);
  };

  return (
    <div className="mm-question-card">
      <div className="mm-question-head">
        <div className="mm-question-title-wrap">
          <LightbulbIcon size={16} />
          <span className="mm-question-title">{q.title || "需要你确认"}</span>
          {total > 1 && q.presentation.showProgress && (
            <span className="mm-question-progress">第 {Math.min(idx + 1, total)} / {total} 步</span>
          )}
        </div>
        <button
          type="button"
          className="mm-icon-btn"
          title="忽略并关闭此提问"
          disabled={busy}
          onClick={() => {
            setBusy(true);
            void onDismiss(q).finally(() => setBusy(false));
          }}
        >
          <CloseIcon size={16} />
        </button>
      </div>

      {q.planMarkdown && (
        <div className="mm-plan-review">
          <Markdown content={q.planMarkdown} breaks />
        </div>
      )}

      {!step && !q.planMarkdown && (
        <div className="mm-question-body">
          <textarea className="mm-input mm-q-textarea" rows={3} value={fallbackText} placeholder="输入你的回答…" onChange={(e) => setFallbackText(e.target.value)} />
        </div>
      )}

      {step && (
        <div className="mm-question-body">
          {step.header && step.header !== q.title && <div className="mm-step-header">{step.header}</div>}
          <div className="mm-step-question">{step.question}</div>
          {step.description && <div className="mm-step-desc">{step.description}</div>}

          {step.options.length > 0 && (
            <div className="mm-option-list">
              {step.options.map((opt) => {
                const a = answers[step.id];
                const checked = a?.optionIds.includes(opt.id) ?? false;
                return (
                  <button
                    type="button"
                    key={opt.id}
                    className={`mm-option-item${checked ? " checked" : ""}`}
                    onClick={() => toggleOption(step, opt.id)}
                  >
                    <span className={`mm-opt-indicator ${step.selectionMode === 1 ? "multi" : "single"}${checked ? " on" : ""}`}>
                      {checked && <CheckCircleIcon size={13} />}
                    </span>
                    <span className="mm-opt-text">
                      <span className="mm-opt-label">
                        {opt.label}
                        {opt.recommended && <em className="mm-rec-badge">推荐</em>}
                      </span>
                      {opt.description && <span className="mm-opt-desc">{opt.description}</span>}
                    </span>
                  </button>
                );
              })}
            </div>
          )}

          {step.allowOther && (
            <div className={`mm-other-box${answers[step.id]?.otherOn ? " on" : ""}`}>
              <label className="mm-other-label">
                <input
                  type={step.selectionMode === 1 ? "checkbox" : "radio"}
                  name={`other-${q.id}-${step.id}`}
                  checked={answers[step.id]?.otherOn ?? false}
                  onChange={(e) => {
                    const on = e.target.checked;
                    setAnswers((prev) => ({
                      ...prev,
                      [step.id]: {
                        ...(prev[step.id] ?? { optionIds: [], otherText: "", skipped: false }),
                        otherOn: on,
                        optionIds: on && step.selectionMode !== 1 ? [] : (prev[step.id]?.optionIds ?? []),
                        skipped: false,
                      },
                    }));
                  }}
                />
                <span>自定义回答</span>
              </label>
              <input
                className="mm-input mm-other-input"
                type="text"
                value={answers[step.id]?.otherText ?? ""}
                placeholder={step.otherPlaceholder}
                onFocus={() => {
                  if (!answers[step.id]?.otherOn) {
                    setAnswers((prev) => ({
                      ...prev,
                      [step.id]: {
                        ...(prev[step.id] ?? { optionIds: [], otherText: "", skipped: false }),
                        otherOn: true,
                        optionIds: step.selectionMode !== 1 ? [] : (prev[step.id]?.optionIds ?? []),
                        skipped: false,
                      },
                    }));
                  }
                }}
                onChange={(e) => {
                  const v = e.target.value;
                  setAnswers((prev) => ({
                    ...prev,
                    [step.id]: { ...(prev[step.id] ?? { optionIds: [] }), otherOn: true, otherText: v, skipped: false },
                  }));
                }}
              />
            </div>
          )}
          {error && <div className="mm-error-inline">{error}</div>}
        </div>
      )}

      <div className="mm-question-actions">
        {step && idx > 0 && q.presentation.allowBackNavigation && (
          <button type="button" className="mm-btn mm-btn-ghost" disabled={busy} onClick={() => { setIdx((i) => i - 1); setError(""); }}>
            上一步
          </button>
        )}
        <div className="mm-bar-spacer" />
        {step && !step.required && (
          <button
            type="button"
            className="mm-btn mm-btn-ghost"
            disabled={busy}
            onClick={() => {
              const nextAnswers = { ...answers, [step.id]: { optionIds: [], otherOn: false, otherText: "", skipped: true } };
              setAnswers(nextAnswers);
              if (idx < total - 1) setIdx((i) => i + 1);
              else void submit(nextAnswers, false);
            }}
          >
            跳过
          </button>
        )}
        {step ? (
          <button type="button" className="mm-btn mm-btn-primary" disabled={busy} onClick={goNext}>
            {busy ? "提交中…" : idx < total - 1 ? "下一步" : "提交回答"}
          </button>
        ) : !q.planMarkdown ? (
          <button
            type="button"
            className="mm-btn mm-btn-primary"
            disabled={busy || !fallbackText.trim()}
            onClick={() => void submit(answers, true)}
          >
            {busy ? "提交中…" : "提交"}
          </button>
        ) : null}
      </div>
    </div>
  );
}
