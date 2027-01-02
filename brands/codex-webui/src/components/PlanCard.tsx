import { ArrowUpRight, ClipboardList, LoaderCircle, Pencil } from "lucide-react";
import { useRef, useState, type ReactNode } from "react";
import type { UiItem } from "../types";

export function PlanCard({
  item,
  actionable,
  disabled,
  children,
  implement,
  revise,
}: {
  item: Extract<UiItem, { type: "plan" }>;
  actionable: boolean;
  disabled: boolean;
  children: ReactNode;
  implement: () => Promise<boolean>;
  revise: () => void;
}) {
  const [busy, setBusy] = useState(false);
  const lock = useRef(false);
  const [error, setError] = useState("");
  const run = async () => {
    if (lock.current || disabled) return;
    lock.current = true;
    setBusy(true);
    setError("");
    try {
      if (!(await implement())) setError("无法开始执行，请重试。");
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : "无法开始执行。");
    } finally {
      lock.current = false;
      setBusy(false);
    }
  };
  return (
    <section className="plan-card">
      <header>
        <span className="interaction-icon">
          {item.streaming ? <LoaderCircle /> : <ClipboardList />}
        </span>
        <div>
          <b>{item.streaming ? "正在制定方案" : "提议的计划"}</b>
          <small>
            {actionable
              ? "审阅计划，然后决定下一步操作"
              : item.streaming
                ? "Codex 正在按方案推进"
                : "计划已保存在此对话中"}
          </small>
        </div>
      </header>
      <details open={item.streaming || actionable}>
        <summary>查看计划</summary>
        <div className="assistant-body plan-body">{children}</div>
      </details>
      {actionable && (
        <footer>
          <button
            type="button"
            className="interaction-secondary"
            disabled={disabled || busy}
            onClick={revise}
          >
            <Pencil />
            修改计划</button>
          <button
            type="button"
            className="interaction-primary"
            disabled={disabled || busy}
            onClick={() => void run()}
          >
            {busy ? <LoaderCircle /> : <ArrowUpRight />}
            {busy ? "Starting…" : "实施此计划"}
          </button>
        </footer>
      )}
      {error && (
        <p className="interaction-error" role="alert">
          {error}
        </p>
      )}
    </section>
  );
}
