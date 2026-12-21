/*
 * AskUserQuestion 的问答向导卡片（对齐 kimi-code 的 QuestionDialog）：
 * - 一次调用 1-4 题，逐题作答；顶部「当前进度 n/N」
 * - 每题 2-4 个选项（标题 + 描述 + 右侧数字键提示），系统自动补一个
 *   自由输入的「其他」；multi_select 勾选后「下一题/提交」
 * - 键盘：数字键直选、Enter 下一题/提交、Esc 放弃、收起后不抢按键
 * - 「放弃」提交空答案：后端给模型 dismissed note，模型自行按上下文决策
 * - 单选点击即进下一题；「上一题」可回改；最后一题提交整组答案
 */
import { useEffect, useMemo, useRef, useState } from "react";
import type { RescueQuestionItem } from "./rescueApi";
import { ChatIcon, CheckIcon, CloseIcon, KeyboardArrowDownIcon } from "../components/icons";

export interface QuestionAnswerEntry {
  question: string;
  answer: string;
}

export function QuestionWizard({
  questionId, questions, busy, onSubmit, onDismiss,
}: {
  /** 换一个问题请求时重置全部本地状态 */
  questionId: string;
  questions: RescueQuestionItem[];
  busy?: boolean;
  /** 提交整组答案（按题目顺序；放弃时传空数组） */
  onSubmit: (answers: QuestionAnswerEntry[]) => void;
  onDismiss: () => void;
}) {
  const [index, setIndex] = useState(0);
  const [answers, setAnswers] = useState<Record<number, string[]>>({});
  const [customOpen, setCustomOpen] = useState(false);
  const [customDraft, setCustomDraft] = useState("");
  const [collapsed, setCollapsed] = useState(false);
  const customRef = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    setIndex(0);
    setAnswers({});
    setCustomOpen(false);
    setCustomDraft("");
    setCollapsed(false);
  }, [questionId]);

  const q = questions[index];
  const options = useMemo(() => q?.options ?? [], [q]);
  const multi = q?.multi_select === true;
  const last = index + 1 >= questions.length;
  const selected = answers[index] ?? [];
  const otherIndex = options.length; // 「其他」的数字键
  const customValues = selected.filter((v) => !options.some((o) => o.label === v));

  useEffect(() => {
    if (customOpen) customRef.current?.focus();
  }, [customOpen]);

  const goto = (next: number, nextAnswers: Record<number, string[]>) => {
    setAnswers(nextAnswers);
    setIndex(next);
    setCustomOpen(false);
    setCustomDraft("");
  };

  /// 记录当前题答案：还有下一题就前进，否则整组提交。
  const answerCurrent = (values: string[]) => {
    const nextAnswers = { ...answers, [index]: values };
    if (!last) {
      goto(index + 1, nextAnswers);
      return;
    }
    setAnswers(nextAnswers);
    onSubmit(questions.map((item, i) => ({
      question: item.question,
      answer: (nextAnswers[i] ?? []).join(", "),
    })).filter((entry) => entry.answer !== ""));
  };

  const pick = (label: string) => {
    if (busy) return;
    if (multi) {
      setAnswers((prev) => {
        const cur = prev[index] ?? [];
        return {
          ...prev,
          [index]: cur.includes(label) ? cur.filter((x) => x !== label) : [...cur, label],
        };
      });
      return;
    }
    answerCurrent([label]);
  };

  const submitCustom = () => {
    const value = customDraft.trim();
    if (!value || busy) return;
    if (multi) {
      setAnswers((prev) => {
        const cur = prev[index] ?? [];
        return { ...prev, [index]: cur.includes(value) ? cur : [...cur, value] };
      });
      setCustomDraft("");
      setCustomOpen(false);
      return;
    }
    answerCurrent([value]);
  };

  const next = () => {
    if (busy || selected.length === 0) return;
    answerCurrent(selected);
  };

  const back = () => {
    if (index > 0 && !busy) goto(index - 1, answers);
  };

  // 键盘快捷键：数字直选 / Enter 下一题 / Esc 放弃。收起或在输入框里时
  // 只留 Esc 收起输入；有别的模态开着时 Workbench 不会渲染快捷键冲突
  //（此卡片在 dock 里，输入框焦点在 composer 时不抢键）。
  useEffect(() => {
    if (collapsed) return;
    const onKey = (e: KeyboardEvent) => {
      if (!q) return;
      const target = e.target as HTMLElement | null;
      const typing = !!target && (target.tagName === "INPUT" || target.tagName === "TEXTAREA"
        || target.isContentEditable);
      if (typing) {
        if (e.key === "Escape" && customOpen) {
          e.preventDefault();
          setCustomOpen(false);
        }
        return;
      }
      // composer 输入框聚焦时不抢数字/回车（用户可能在打字）
      const active = document.activeElement as HTMLElement | null;
      if (active && (active.tagName === "INPUT" || active.tagName === "TEXTAREA"
        || active.isContentEditable)) {
        return;
      }
      if (e.key === "Escape") {
        e.preventDefault();
        onDismiss();
        return;
      }
      if (e.key === "Enter") {
        e.preventDefault();
        next();
        return;
      }
      const digit = Number(e.key);
      if (!Number.isInteger(digit) || digit < 1) return;
      if (digit <= options.length) {
        e.preventDefault();
        pick(options[digit - 1].label);
      } else if (digit === otherIndex + 1) {
        e.preventDefault();
        setCustomOpen(true);
      }
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  });

  // 所有 hook 都在上面跑完（React 要求 hook 顺序稳定），空问题才允许早退。
  if (!q) return null;

  return (
    <div className="rw-dock-card rw-qw">
      <div className="rw-qw-head">
        <span className="rw-qw-progress">
          <ChatIcon size={13} />
          当前进度 {index + 1}/{questions.length}
        </span>
        <span className="rw-qw-head-spacer" />
        <button
          type="button"
          className="rw-icon-btn"
          title={collapsed ? "展开" : "收起"}
          onClick={() => setCollapsed((v) => !v)}
        >
          {collapsed ? <KeyboardArrowDownIcon size={16} /> : <span aria-hidden="true">−</span>}
        </button>
        <button type="button" className="rw-icon-btn" title="放弃回答" onClick={onDismiss} disabled={busy}>
          <CloseIcon size={14} />
        </button>
      </div>
      {!collapsed && (
        <div className="rw-qw-body">
          <div className="rw-qw-title">
            <span className="rw-qw-num">{index + 1}</span>
            <span>
              {q.header && <span className="rw-qw-header">{q.header}</span>}
              {q.question}
            </span>
          </div>
          {multi && <div className="rw-qw-hint">可多选</div>}
          <div className="rw-qw-options">
            {options.map((opt, i) => {
              const sel = selected.includes(opt.label);
              return (
                <button
                  key={opt.label}
                  type="button"
                  className={`rw-qw-option${sel ? " selected" : ""}`}
                  onClick={() => pick(opt.label)}
                  disabled={busy}
                >
                  <span className="rw-qw-option-text">
                    <b>{opt.label}</b>
                    {opt.description && <span>{opt.description}</span>}
                  </span>
                  <span className="rw-qw-key" aria-hidden="true">
                    {sel ? <CheckIcon size={12} /> : i + 1}
                  </span>
                </button>
              );
            })}
            {customValues.map((value) => (
              <button
                key={value}
                type="button"
                className="rw-qw-option selected"
                onClick={() => pick(value)}
                disabled={busy}
              >
                <span className="rw-qw-option-text"><b>{value}</b></span>
                <span className="rw-qw-key" aria-hidden="true"><CheckIcon size={12} /></span>
              </button>
            ))}
            {customOpen ? (
              <div className="rw-qw-custom">
                <span className="rw-qw-custom-label">其他</span>
                <input
                  ref={customRef}
                  value={customDraft}
                  placeholder="说说你的想法…"
                  disabled={busy}
                  onChange={(e) => setCustomDraft(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.nativeEvent.isComposing) return;
                    if (e.key === "Enter") {
                      e.preventDefault();
                      submitCustom();
                    }
                  }}
                />
                <button
                  type="button"
                  className="btn btn-outline"
                  disabled={busy || !customDraft.trim()}
                  onClick={submitCustom}
                >
                  {multi ? "添加" : "确定"}
                </button>
              </div>
            ) : (
              <button
                type="button"
                className="rw-qw-option rw-qw-other"
                onClick={() => setCustomOpen(true)}
                disabled={busy}
              >
                <span className="rw-qw-option-text"><b>其他</b><span>自由输入你的想法</span></span>
                <span className="rw-qw-key" aria-hidden="true">{otherIndex + 1}</span>
              </button>
            )}
          </div>
          <div className="rw-qw-foot">
            <button type="button" className="btn btn-outline" onClick={back} disabled={index === 0 || busy}>
              上一题
            </button>
            <button type="button" className="btn btn-outline" onClick={onDismiss} disabled={busy}>
              放弃 <span className="rw-qw-esc">Esc</span>
            </button>
            <button
              type="button"
              className="btn btn-raised"
              onClick={next}
              disabled={busy || selected.length === 0}
            >
              {last ? "提交" : "下一题"} <span className="rw-qw-esc">↵</span>
            </button>
          </div>
        </div>
      )}
    </div>
  );
}