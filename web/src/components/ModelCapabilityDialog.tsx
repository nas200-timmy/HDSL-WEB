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
import { useEffect, useState } from "react";
import { api } from "../api";
import { Dialog } from "./Dialog";
import { toast } from "../store";
import { errMsg } from "../utils";
import { capabilitySourceLabel } from "../pages/chat/ModelCaps";
import type { ChatModelCapabilities } from "../types";

/// 手动改一个模型的能力，最重要的是**上下文上限**：自动判断（内置模型表 →
/// models.dev 目录）把窗口算小了/算大了时，用户能在模型管理里直接改。保存后
/// 写入聊天能力库（source=manual，压过所有自动判断），聊天页与救援工作台都用
/// 同一个值算占用环和自动压缩阈值。
///
/// 与聊天设置页的能力弹窗同一套字段与语义（同一 API），但更短：不需要先打开
/// 聊天 profile，任意面板账户的任意模型都能改。
export function ModelCapabilityDialog({
  open,
  accountName,
  modelId,
  caps,
  loading,
  onClose,
  onSaved,
}: {
  open: boolean;
  accountName: string;
  modelId: string;
  caps: ChatModelCapabilities | null;
  loading?: boolean;
  onClose: () => void;
  onSaved: (modelId: string, caps: ChatModelCapabilities) => void;
}) {
  const [form, setForm] = useState<ChatModelCapabilities | null>(caps);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    setForm(caps);
  }, [caps]);

  const save = async (reset: boolean) => {
    if (!form) return;
    setBusy(true);
    try {
      const next = await api.chat.saveCapability(accountName, reset
        ? { model: modelId, reset: true }
        : {
            model: modelId,
            vision: form.vision,
            files: form.files,
            reasoning: form.reasoning,
            tools: form.tools,
            maxContext: Math.max(0, Math.round(form.maxContext || 0)),
            maxOutput: Math.max(0, Math.round(form.maxOutput || 0)),
          });
      toast("success", reset ? "已恢复自动判断" : "模型能力已保存（手动覆盖）");
      onSaved(modelId, next.capabilities);
      onClose();
    } catch (error) {
      toast("error", `保存能力失败：${errMsg(error)}`);
    } finally {
      setBusy(false);
    }
  };

  const setNumber = (key: "maxContext" | "maxOutput", raw: string) => {
    if (!form) return;
    const value = Number(raw);
    setForm({ ...form, [key]: Number.isFinite(value) ? value : 0 });
  };

  return (
    <Dialog open={open} title={`模型能力 · ${modelId}`} onClose={busy ? undefined : onClose}>
      {loading && !form ? (
        <div className="hint">正在读取当前模型能力…</div>
      ) : !form ? (
        <div className="hint">读取不到这个模型的能力，稍后重试。</div>
      ) : (
        <>
          <div className="chat-capability-grid">
            {(["vision", "files", "reasoning", "tools"] as const).map((key) => (
              <label className="chat-capability-toggle" key={key}>
                <input
                  type="checkbox"
                  checked={form[key]}
                  onChange={() => setForm({ ...form, [key]: !form[key] })}
                />
                <span>
                  {key === "vision" ? "图片" : key === "files" ? "原生文件（PDF）" : key === "reasoning" ? "思考" : "工具（仅标记）"}
                </span>
              </label>
            ))}
          </div>
          <div className="chat-settings-form-grid">
            <label className="form-row">
              <span className="form-label">上下文上限（tokens）</span>
              <input
                className="input"
                type="number"
                min={0}
                step={1000}
                value={form.maxContext}
                onChange={(event) => setNumber("maxContext", event.target.value)}
              />
            </label>
            <label className="form-row">
              <span className="form-label">输出上限（tokens）</span>
              <input
                className="input"
                type="number"
                min={0}
                step={1000}
                value={form.maxOutput}
                onChange={(event) => setNumber("maxOutput", event.target.value)}
              />
            </label>
          </div>
          <div className="chat-capability-source">
            当前来源：{capabilitySourceLabel(form.source)}
            {form.source === "builtin" && " · 按模型名从内置模型表自动判断"}
            {form.source === "catalog" && " · 来自 models.dev 模型目录（外部数据，可能偏小）"}
            {form.source === "unknown" && " · 模型名没匹配到内置表，可在这里手动填写"}
            {form.source === "manual" && " · 你手动改过的值会一直覆盖自动判断，直到恢复默认"}
            {form.source === "probe" && " · 实测得出的结论，压过自动判断，直到恢复默认"}
          </div>
          <div className="hint">
            上下文上限填错会让占用环和自动压缩阈值跟着错（比如 1M 的模型被当成 256K，就会显示超 100% 并提前压缩）。
            保存后聊天页与应急 Agent 都按这里的值计算；点「恢复默认」回到内置模型表 / models.dev 的自动判断。
          </div>
          <div className="dialog-actions">
            <button className="btn btn-text" disabled={busy} onClick={() => void save(true)}>恢复默认</button>
            <span style={{ flex: 1 }} />
            <button className="btn btn-text dim" disabled={busy} onClick={onClose}>取消</button>
            <button className="btn btn-raised" disabled={busy} onClick={() => void save(false)}>
              {busy ? "保存中…" : "保存"}
            </button>
          </div>
        </>
      )}
    </Dialog>
  );
}
