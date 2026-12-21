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
import { api } from "../api";
import { toast } from "../store";
import { errMsg } from "../utils";
import type { ChatReasoningBatch } from "../types";

/** 方言的中文说法：与能力弹窗里的标签保持一致。 */
export function reasoningDialectLabel(dialect: string | undefined): string {
  switch (dialect) {
    case "dashscope": return "百炼 enable_thinking + thinking_budget";
    case "dashscope-toggle": return "百炼 enable_thinking（开关）";
    case "effort": return "reasoning_effort";
    case "thinking": return "thinking.type（开关）";
    case "none": return "不发思考字段";
    case "": case undefined: return "按模型名推断";
    default: return dialect;
  }
}

/**
 * 一键探测当前模型源（账户）所有可聊天模型的思考档位。
 *
 * 后端异步跑一个批次（POST /reasoning-batch），这里每 2 秒轮询进度，
 * 每个模型测完就把统一档位声明写进 chat_model_capability（source=probe）。
 * 批次只存在内存里（面板重启即丢），进度是顺手展示的，结果本身已写库。
 */
export function ReasoningBatchControl({
  accountName,
  onFinished,
}: {
  accountName: string;
  /** 批次结束（或每完成一个模型）时回调，宿主用它刷新模型能力列表。 */
  onFinished?: () => void;
}) {
  const [batch, setBatch] = useState<ChatReasoningBatch | null>(null);
  const [busy, setBusy] = useState(false);
  const onFinishedRef = useRef(onFinished);
  onFinishedRef.current = onFinished;
  const knownDoneRef = useRef(0);

  // 切换账户时读一次当前批次（可能上一次还没跑完）。
  useEffect(() => {
    let alive = true;
    setBatch(null);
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

  // 批次未结束时每 2 秒轮询；有新结果就通知宿主刷新能力。
  useEffect(() => {
    if (!accountName || !batch || batch.finished) return;
    const timer = window.setInterval(() => {
      void api.chat.reasoningBatch(accountName).then((state) => {
        setBatch(state);
        if (state.done > knownDoneRef.current) {
          knownDoneRef.current = state.done;
          onFinishedRef.current?.();
        }
        if (state.finished) onFinishedRef.current?.();
      }).catch(() => {
        // 面板重启后批次消失（404）；下一轮轮询会停，这里不弹错。
      });
    }, 2000);
    return () => window.clearInterval(timer);
  }, [accountName, batch?.finished]);

  const start = async () => {
    if (!accountName) return;
    setBusy(true);
    try {
      const state = await api.chat.startReasoningBatch(accountName);
      knownDoneRef.current = 0;
      setBatch(state);
      if (state.total === 0) {
        toast("info", "当前源没有可探测的聊天模型（已跳过图像/语音/视频/向量模型）");
      } else {
        toast("info", `开始探测 ${state.total} 个模型的思考档位，每完成一个就写入统一声明`);
      }
    } catch (error) {
      toast("error", `批量探测失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const cancel = async () => {
    if (!accountName) return;
    try {
      await api.chat.cancelReasoningBatch(accountName);
      setBatch((current) => current ? { ...current, cancelled: true } : current);
    } catch (error) {
      toast("error", `取消失败：${errMsg(error)}`);
    }
  };

  const running = batch !== null && !batch.finished;
  const probed = batch?.results.filter((item) => item.verdict === "probed").length ?? 0;
  const unsupported = batch?.results.filter((item) => item.verdict === "unsupported").length ?? 0;
  const errors = batch?.results.filter((item) => item.verdict === "error").length ?? 0;

  return (
    <div className="chat-vision-test">
      <div className="chat-vision-test-head">
        <span>思考档位 · 一键探测全部模型</span>
        <span className="spacer" />
        {running ? (
          <button className="btn btn-outline" onClick={() => void cancel()}>取消</button>
        ) : (
          <button className="btn btn-outline" disabled={busy || !accountName} onClick={() => void start()}>
            {busy ? "启动中…" : "一键探测当前源"}
          </button>
        )}
      </div>
      <div className="hint">
        对当前源的所有聊天模型逐个发最小请求，确认每个模型真实接受的思考字段与档位，
        结论写入统一档位声明（聊天与应急 Agent 共用）。会自动跳过图像、语音、视频、
        向量等非聊天模型；每个模型消耗几次很小的请求。
      </div>
      {batch && (
        <div className="chat-vision-answer">
          <div>
            {batch.finished
              ? (batch.cancelled
                ? `已取消 · ${batch.done}/${batch.total}`
                : `完成 · ${batch.done}/${batch.total} · 测出 ${probed} 个方言 · 不支持 ${unsupported} · 失败 ${errors}`)
              : `进行中 · ${batch.done}/${batch.total}（已测出 ${probed}）`}
          </div>
          {batch.results.filter((item) => item.model).map((item) => (
            <div key={item.model}>
              {item.model}：
              {item.verdict === "probed"
                ? `${reasoningDialectLabel(item.dialect)}${item.efforts?.length ? ` · 档位 ${item.efforts.join("/")}` : ""}${item.canDisable ? " · 可关闭" : " · 不可关闭"}`
                : item.verdict === "unsupported"
                  ? `未测出可用方言${item.error ? `（${item.error}）` : ""}`
                  : `失败${item.error ? `：${item.error}` : ""}`}
            </div>
          ))}
        </div>
      )}
    </div>
  );
}
