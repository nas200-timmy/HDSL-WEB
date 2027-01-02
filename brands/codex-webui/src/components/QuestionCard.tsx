import { Check, ChevronLeft, ChevronRight, CircleHelp, LoaderCircle } from "lucide-react";
import { useEffect, useRef, useState } from "react";
import type { QuestionAnswers, UiItem } from "../types";

type Item = Extract<UiItem, { type: "question" }>;
type Draft = Record<string, { choice: string; text: string }>;
const OTHER = "__custom__";

export function QuestionCard({
  item,
  threadId,
  disabled,
  respond,
}: {
  item: Item;
  threadId: string;
  disabled: boolean;
  respond: (answers: QuestionAnswers, dismiss?: boolean) => Promise<void>;
}) {
  const key = `codex-question:${threadId}:${item.id}`;
  const [draft, setDraft] = useState<Draft>(() => {
    try {
      const stored = JSON.parse(sessionStorage.getItem(key) || "{}");
      return Object.fromEntries(
        item.questions
          .filter(
            (question) =>
              !question.isSecret &&
              typeof stored?.[question.id]?.text === "string" &&
              typeof stored?.[question.id]?.choice === "string",
          )
          .map((question) => [question.id, stored[question.id]]),
      );
    } catch {
      return {};
    }
  });
  const [index, setIndex] = useState(0);
  const [expandedQuestion, setExpandedQuestion] = useState("");
  const [expandedOptions, setExpandedOptions] = useState<Record<string, boolean>>({});
  const [busy, setBusy] = useState(false);
  const submitting = useRef(false);
  const [error, setError] = useState("");
  const question = item.questions[index];
  const longQuestion = Boolean(
    question && (question.question.length > 180 || question.question.split("\n").length > 3),
  );
  const pending = item.status === "pending";
  const answerFor = (id: string) => {
    const value = draft[id];
    const question = item.questions.find((question) => question.id === id);
    if (!value || !question) return "";
    if (value.choice === OTHER) return question.isSecret ? value.text : value.text.trim();
    return question.options?.some((option) => option.label === value.choice) ? value.choice : "";
  };
  const answered = item.questions.filter((question) => answerFor(question.id)).length;
  const update = (value: { choice: string; text: string }) => {
    if (question) setDraft((old) => ({ ...old, [question.id]: value }));
    setError("");
  };

  useEffect(() => {
    try {
      if (!pending) {
        sessionStorage.removeItem(key);
        if (Object.keys(draft).length) setDraft({});
        return;
      }
      const safe = Object.fromEntries(
        item.questions
          .filter((question) => !question.isSecret && draft[question.id])
          .map((question) => [question.id, draft[question.id]]),
      );
      sessionStorage.setItem(key, JSON.stringify(safe));
    } catch {
      /* Drafts still work when browser storage is unavailable. */
    }
  }, [key, draft, pending, item.questions]);

  const submit = async (dismiss = false) => {
    if (submitting.current || disabled || !pending) return;
    if (!dismiss) {
      const missing = item.questions.findIndex((question) => !answerFor(question.id));
      if (missing >= 0) {
        setIndex(missing);
        setError("请选择一项或输入你的回答。");
        return;
      }
    }
    submitting.current = true;
    setBusy(true);
    setError("");
    try {
      await respond(
        Object.fromEntries(
          item.questions.map((question) => [question.id, { answers: [answerFor(question.id)] }]),
        ),
        dismiss,
      );
    } catch (cause) {
      setError(
        cause instanceof Error ? cause.message : "提交失败，你的回答已保留。",
      );
    } finally {
      submitting.current = false;
      setBusy(false);
    }
  };

  return (
    <section
      id={`interaction-${item.id}`}
      className={`question-card ${pending ? "pending" : "settled"}`}
      aria-label="Codex 提问"
      onKeyDown={(event) => {
        if (
          (event.ctrlKey || event.metaKey) &&
          event.key === "Enter" &&
          !event.nativeEvent.isComposing
        ) {
          event.preventDefault();
          void submit();
        }
      }}
    >
      <header>
        <span className="interaction-icon">
          {item.status === "answered" ? <Check /> : <CircleHelp />}
        </span>
        <div>
          <b>
            {pending
              ? item.blocking
                ? "需要你的输入"
                : "Codex 的提问"
              : item.status === "answered"
                ? "已提交回答"
                : item.status === "dismissed"
                  ? "提问已忽略"
                  : "提问已关闭"}
          </b>
          <small>
            {pending
              ? item.blocking
                ? "回答以继续当前任务"
                : "你做决定期间 Codex 可以继续工作"
              : item.status === "expired"
                ? "此问题已无需回答"
                : "已保存在此对话中"}
          </small>
        </div>
        {pending && item.questions.length > 1 && (
          <span className="question-progress">
            {answered}/{item.questions.length}
          </span>
        )}
      </header>
      {pending && question ? (
        <>
          {item.questions.length > 1 && (
            <nav className="question-tabs" aria-label="提问">
              {item.questions.map((entry, position) => (
                <button
                  type="button"
                  key={entry.id}
                  className={position === index ? "selected" : ""}
                  aria-current={position === index ? "step" : undefined}
                  onClick={() => setIndex(position)}
                >
                  {answerFor(entry.id) && <Check />}
                  <span>{entry.header || `Question ${position + 1}`}</span>
                </button>
              ))}
            </nav>
          )}
          <div className="question-body">
            <fieldset>
              <legend>
                <span
                  className={
                    longQuestion && expandedQuestion !== question.id
                      ? "question-text collapsed"
                      : "question-text"
                  }
                >
                  {question.question}
                </span>
                {longQuestion && (
                  <button
                    type="button"
                    className="question-expand"
                    aria-expanded={expandedQuestion === question.id}
                    onClick={() =>
                      setExpandedQuestion(expandedQuestion === question.id ? "" : question.id)
                    }
                  >
                    {expandedQuestion === question.id ? "收起" : "显示完整问题"}
                  </button>
                )}
              </legend>
              <div className="question-options">
                {question.options?.map((option, position) => {
                  const optionKey = `${question.id}:${position}`;
                  const longLabel =
                    option.label.length > 140 || option.label.split("\n").length > 2;
                  const longDescription = Boolean(
                    option.description &&
                    (option.description.length > 120 || option.description.split("\n").length > 2),
                  );
                  const expanded = Boolean(expandedOptions[optionKey]);
                  return (
                    <div
                      className={`question-option ${draft[question.id]?.choice === option.label ? "selected" : ""}`}
                      key={`${position}-${option.label}`}
                    >
                      <label className="question-option-control">
                        <input
                          type="radio"
                          name={`${key}:${question.id}`}
                          disabled={disabled || busy}
                          checked={draft[question.id]?.choice === option.label}
                          onChange={() =>
                            update({ choice: option.label, text: draft[question.id]?.text || "" })
                          }
                        />
                        <span>
                          <b
                            className={
                              longLabel && !expanded ? "option-label collapsed" : undefined
                            }
                          >
                            {option.label}
                          </b>
                          {option.description && (
                            <small
                              className={
                                longDescription && !expanded
                                  ? "option-description collapsed"
                                  : "option-description"
                              }
                            >
                              {option.description}
                            </small>
                          )}
                        </span>
                      </label>
                      {(longLabel || longDescription) && (
                        <button
                          type="button"
                          className="question-expand option-expand"
                          aria-expanded={expanded}
                          onClick={() =>
                            setExpandedOptions((old) => ({ ...old, [optionKey]: !old[optionKey] }))
                          }
                        >
                          {expanded
                            ? "收起"
                            : longLabel
                              ? "显示完整选项"
                              : "显示完整描述"}
                        </button>
                      )}
                    </div>
                  );
                })}
              </div>
              {(!question.options?.length || question.isOther) && (
                <div className="question-custom">
                  {Boolean(question.options?.length) && (
                    <label>
                      <input
                        type="radio"
                        name={`${key}:${question.id}`}
                        disabled={disabled || busy}
                        checked={draft[question.id]?.choice === OTHER}
                        onChange={() =>
                          update({ choice: OTHER, text: draft[question.id]?.text || "" })
                        }
                      />
                      <span>自行输入回答</span>
                    </label>
                  )}
                  {question.isSecret ? (
                    <input
                      aria-label="你的回答"
                      type="password"
                      autoComplete="off"
                      disabled={disabled || busy}
                      maxLength={16000}
                      value={draft[question.id]?.text || ""}
                      onChange={(event) => update({ choice: OTHER, text: event.target.value })}
                    />
                  ) : (
                    <textarea
                      aria-label="你的回答"
                      rows={3}
                      disabled={disabled || busy}
                      maxLength={16000}
                      placeholder="补充你的回答或选择其他偏好…"
                      value={draft[question.id]?.text || ""}
                      onChange={(event) => update({ choice: OTHER, text: event.target.value })}
                    />
                  )}
                </div>
              )}
            </fieldset>
          </div>
          {error && (
            <p className="interaction-error" role="alert">
              {error}
            </p>
          )}
          <footer>
            <div>
              {!item.blocking && (
                <button
                  type="button"
                  className="interaction-quiet"
                  disabled={disabled || busy}
                  onClick={() => void submit(true)}
                >
                  忽略</button>
              )}
              <span className="question-shortcut">Ctrl / ⌘ + Enter 提交</span>
            </div>
            <div>
              {index > 0 && (
                <button
                  type="button"
                  className="interaction-secondary"
                  disabled={busy}
                  onClick={() => setIndex(index - 1)}
                >
                  <ChevronLeft />
                  返回</button>
              )}
              {index < item.questions.length - 1 ? (
                <button
                  type="button"
                  className="interaction-primary"
                  disabled={disabled || busy || !answerFor(question.id)}
                  onClick={() => setIndex(index + 1)}
                >
                  下一步<ChevronRight />
                </button>
              ) : (
                <button
                  type="button"
                  className="interaction-primary"
                  disabled={disabled || busy || answered !== item.questions.length}
                  onClick={() => void submit()}
                >
                  {busy && <LoaderCircle />}
                  {busy ? "Submitting…" : item.blocking ? "提交并继续" : "提交回答"}
                </button>
              )}
            </div>
          </footer>
        </>
      ) : (
        <details className="question-receipt">
          <summary>
            {item.status === "answered" ? "查看问答内容" : "查看问题详情"}
          </summary>
          {item.questions.map((question) => (
            <div key={question.id}>
              <b>{question.question}</b>
              {item.answers?.[question.id] && (
                <p>{question.isSecret ? "••••••" : item.answers[question.id].answers.join("; ")}</p>
              )}
            </div>
          ))}
        </details>
      )}
    </section>
  );
}
