/*
 * HDSL-web
 * Copyright (C) 2026  HDSL-web contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
import { useEffect, useRef, useState } from "react";
import { api, ApiError } from "../api";
import { toast } from "../store";
import { errMsg } from "../utils";
import type { ChatReasoningBatch, ChatReasoningTest } from "../types";
import { CloseIcon, RefreshIcon } from "./icons";
import { ProgressBar } from "./ProgressBar";

export function reasoningDialectLabel(dialect: string | undefined): string {
  switch (dialect) {
    case "dashscope": return "百炼 enable_thinking + thinking_budget";
    case "dashscope-toggle": return "百炼 enable_thinking（开关）";
    case "effort": return "reasoning_effort";
    case "thinking": return "thinking.type（开关）";
    case "output-config-effort": return "Anthropic output_config.effort";
    case "kimi-output-config": return "Kimi output_config.effort（含 none）";
    case "adaptive-thinking": return "thinking.type adaptive/disabled";
    case "anthropic-budget": return "Anthropic thinking.budget_tokens";
    case "none": return "不发思考字段";
    case "": case undefined: return "按模型名推断";
    default: return dialect;
  }
}

function verdictLabel(verdict: ChatReasoningTest["verdict"]): string {
  switch (verdict) {
    case "probed": return "已识别";
    case "unsupported": return "未识别";
    case "skipped": return "无需探测";
    default: return "失败";
  }
}

function resultDetail(item: ChatReasoningTest): string {
  if (item.verdict === "probed") {
    return `${reasoningDialectLabel(item.dialect)}${item.efforts?.length ? ` · 档位 ${item.efforts.join(" / ")}` : ""}${item.canDisable ? " · 可关闭思考" : " · 不可关闭思考"}`;
  }
  if (item.verdict === "skipped") {
    return item.error ?? "该协议使用固定思考参数，未修改现有设置。";
  }
  if (item.verdict === "unsupported") {
    return `没有验证到可用的思考参数，已保留现有设置。${item.error ? ` ${item.error}` : ""}`;
  }
  return item.error ?? "请求未完成，已保留现有设置。";
}

export function ReasoningBatchControl({
  accountName,
  onFinished,
}: {
  accountName: string;
  onFinished?: () => void;
}) {
  const [batch, setBatch] = useState<ChatReasoningBatch | null>(null);
  const [busy, setBusy] = useState(false);
  const [cancelBusy, setCancelBusy] = useState(false);
  const onFinishedRef = useRef(onFinished);
  const accountRef = useRef(accountName);
  const knownDoneRef = useRef(0);
  onFinishedRef.current = onFinished;
  accountRef.current = accountName;

  useEffect(() => {
    let alive = true;
    setBatch(null);
    setBusy(false);
    setCancelBusy(false);
    knownDoneRef.current = 0;
    if (!accountName) return;
    void api.chat.reasoningBatch(accountName).then((state) => {
      if (alive) setBatch(state);
    }).catch(() => {
      if (alive) setBatch(null);
    });
    return () => {
      alive = false;
    };
  }, [accountName]);

  useEffect(() => {
    if (!batch || batch.done <= knownDoneRef.current) return;
    knownDoneRef.current = batch.done;
    onFinishedRef.current?.();
  }, [batch?.done]);

  useEffect(() => {
    if (!accountName || !batch || batch.finished) return;
    let alive = true;
    let timer = 0;
    const poll = async () => {
      try {
        const state = await api.chat.reasoningBatch(accountName);
        if (!alive) return;
        setBatch(state);
        if (!state.finished) {
          timer = window.setTimeout(() => void poll(), state.cancelled ? 300 : 1500);
        }
      } catch {
        if (alive) setBatch(null);
      }
    };
    timer = window.setTimeout(() => void poll(), batch.cancelled ? 300 : 1500);
    return () => {
      alive = false;
      window.clearTimeout(timer);
    };
  }, [accountName, batch?.finished, batch?.cancelled]);

  const start = async () => {
    if (!accountName) return;
    const target = accountName;
    setBusy(true);
    try {
      const state = await api.chat.startReasoningBatch(target);
      if (accountRef.current !== target) return;
      knownDoneRef.current = 0;
      setBatch(state);
      if (state.total === 0) {
        toast("info", "当前来源没有可探测的聊天模型");
      } else {
        toast("info", `已开始探测 ${state.total} 个模型，识别成功后自动保存`);
      }
    } catch (error) {
      if (accountRef.current !== target) return;
      if (error instanceof ApiError && error.status === 409) {
        try {
          const current = await api.chat.reasoningBatch(target);
          if (accountRef.current === target) {
            setBatch(current);
            toast("info", "该来源已有探测任务，已同步当前进度");
          }
          return;
        } catch {
          // 任务可能刚好结束，回退到普通错误提示。
        }
      }
      if (accountRef.current === target) {
        toast("error", `无法启动探测：${errMsg(error)}`);
      }
    } finally {
      if (accountRef.current === target) setBusy(false);
    }
  };

  const cancel = async () => {
    if (!accountName || cancelBusy) return;
    const target = accountName;
    setCancelBusy(true);
    try {
      const response = await api.chat.cancelReasoningBatch(target);
      if (accountRef.current !== target) return;
      setBatch(response.batch);
      toast("info", response.batch?.finished ? "探测已取消，已完成的结果已保留" : "正在取消探测，已完成的结果会保留");
    } catch (error) {
      if (accountRef.current === target) {
        toast("error", `取消失败：${errMsg(error)}`);
      }
    } finally {
      if (accountRef.current === target) setCancelBusy(false);
    }
  };

  const running = batch !== null && !batch.finished;
  const results = batch?.results.filter((item) => item.model) ?? [];
  const probed = results.filter((item) => item.verdict === "probed").length;
  const unsupported = results.filter((item) => item.verdict === "unsupported").length;
  const skipped = results.filter((item) => item.verdict === "skipped").length;
  const errors = results.filter((item) => item.verdict === "error").length;
  const status = busy
    ? "正在创建探测任务…"
    : batch?.finished
      ? batch.cancelled ? "已取消，保留已完成的结果" : "本轮探测完成"
      : batch?.cancelled
        ? "正在停止请求并保留已完成的结果…"
        : "正在探测，最多同时测试 3 个模型";

  return (
    <section className="reasoning-probe-card" aria-label="思考参数实测">
      <div className="reasoning-probe-head">
        <div className="reasoning-probe-heading">
          <div className="reasoning-probe-title">思考参数实测</div>
          <p className="reasoning-probe-desc">
            发送少量最小请求，验证各模型实际接受的思考参数与档位。识别成功后自动保存，聊天与应急 Agent 共用；未识别或失败不会覆盖现有设置。
          </p>
        </div>
        {running ? (
          <button
            className="btn btn-outline reasoning-probe-action"
            disabled={cancelBusy || batch?.cancelled}
            onClick={() => void cancel()}
          >
            <CloseIcon size={14} />
            {batch?.cancelled ? "正在停止…" : cancelBusy ? "取消中…" : "取消探测"}
          </button>
        ) : (
          <button className="btn btn-outline reasoning-probe-action" disabled={busy || !accountName} onClick={() => void start()}>
            <RefreshIcon size={14} />
            {busy ? "正在启动…" : batch ? "重新探测当前源" : "探测当前源"}
          </button>
        )}
      </div>
      <div className="reasoning-probe-note">非聊天模型会自动跳过，最多同时测试 3 个模型；探测会产生少量 API 调用费用。</div>

      {batch && (
        <div className={`reasoning-probe-status${batch.cancelled ? " cancelled" : ""}`} aria-live="polite">
          <div className="reasoning-probe-status-head">
            <span>{status}</span>
            <strong>{batch.done} / {batch.total}</strong>
          </div>
          <ProgressBar fraction={batch.total > 0 ? batch.done / batch.total : 1} />
          {batch.total === 0 ? (
            <div className="reasoning-probe-empty">当前来源没有可探测的聊天模型。</div>
          ) : (
            <div className="reasoning-probe-stats">
              <span className="probed">已识别 <strong>{probed}</strong></span>
              <span>未识别 <strong>{unsupported}</strong></span>
              <span className="skipped">无需探测 <strong>{skipped}</strong></span>
              <span className="error">失败 <strong>{errors}</strong></span>
            </div>
          )}
          {results.length > 0 && (
            <details className="reasoning-probe-details">
              <summary>查看各模型结果 <span>{results.length}</span></summary>
              <div className="reasoning-probe-results">
                {results.map((item) => (
                  <div className={`reasoning-probe-result ${item.verdict}`} key={item.model}>
                    <div className="reasoning-probe-result-head">
                      <span className="reasoning-probe-model" title={item.model}>{item.model}</span>
                      <span className={`reasoning-probe-verdict ${item.verdict}`}>{verdictLabel(item.verdict)}</span>
                    </div>
                    <div className="reasoning-probe-result-detail">{resultDetail(item)}</div>
                  </div>
                ))}
              </div>
            </details>
          )}
        </div>
      )}
    </section>
  );
}
