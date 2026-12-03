import { useEffect, useRef, useState } from "react";
import { fmtCents } from "../api";
import Icon from "../components/ui/Icon";
import { useToast } from "../components/ui";
import ModelPicker, { ModelGroup } from "./ModelPicker";
import MediaPicker, { MediaOption } from "./MediaPicker";

const RATIOS: [string, string][] = [
  ["1:1", "1024x1024"],
  ["16:9", "1280x720"],
  ["9:16", "720x1280"],
  ["3:4", "864x1152"],
];

export interface RefImage {
  id: string;
  url: string;
}

/** 输入区（面板 chat/Composer 的移植）：多行、参考图、模式与模型都在这一条里。 */
export default function Composer({
  text,
  onText,
  onSend,
  onStop,
  streaming,
  sending,
  disabled,
  mode,
  onMode,
  llmReady,
  llmGroups,
  llmService,
  llmModel,
  onLlmPick,
  onLlmOpen,
  onLlmRefresh,
  llmRefreshing,
  llmCaps,
  onManageModels,
  onAddModels,
  effort,
  onEffort,
  mediaOptions,
  mediaValue,
  onMedia,
  onManageMedia,
  size,
  onSize,
  n,
  onN,
  draft,
  onDraft,
  seconds,
  onSeconds,
  refs,
  onAddRefs,
  onRemoveRef,
  uploading,
  estimate,
  onEnhance,
  enhancing,
  placeholder,
}: {
  text: string;
  onText: (value: string) => void;
  onSend: () => void;
  onStop: () => void;
  streaming: boolean;
  sending: boolean;
  disabled?: boolean;
  mode: "agent" | "direct";
  onMode: (mode: "agent" | "direct") => void;
  llmReady: boolean;
  llmGroups: ModelGroup[];
  llmService: string;
  llmModel: string;
  onLlmPick: (service: string, model: string) => void;
  onLlmOpen: () => void;
  onLlmRefresh: () => void;
  llmRefreshing?: boolean;
  llmCaps: Record<string, Record<string, { vision?: boolean; reasoning?: boolean; tools?: boolean }>>;
  onManageModels: () => void;
  onAddModels: () => void;
  effort: string;
  onEffort: (value: string) => void;
  mediaOptions: MediaOption[];
  mediaValue: string;
  onMedia: (value: string) => void;
  onManageMedia: () => void;
  size: string;
  onSize: (value: string) => void;
  n: number;
  onN: (value: number) => void;
  draft: boolean;
  onDraft: (value: boolean) => void;
  seconds: number;
  onSeconds: (value: number) => void;
  refs: RefImage[];
  onAddRefs: (files: FileList) => void;
  onRemoveRef: (id: string) => void;
  uploading: boolean;
  estimate: number | null;
  onEnhance: () => void;
  enhancing: boolean;
  placeholder: string;
}) {
  const toast = useToast();
  const areaRef = useRef<HTMLTextAreaElement | null>(null);
  const fileRef = useRef<HTMLInputElement | null>(null);
  const [composing, setComposing] = useState(false);
  const [dragging, setDragging] = useState(false);
  const mediaCurrent = mediaOptions.find(
    (option) => `${option.provider}|${option.model}` === mediaValue
  );

  useEffect(() => {
    const area = areaRef.current;
    if (!area) return;
    area.style.height = "0px";
    area.style.height = Math.min(220, Math.max(52, area.scrollHeight)) + "px";
  }, [text]);

  const fileOk = (file: File) => {
    if (!file.type.startsWith("image/")) {
      toast("info", "参考图只接受图片");
      return false;
    }
    if (file.size > 20 * 1024 * 1024) {
      toast("error", `${file.name} 超过 20 MB`);
      return false;
    }
    return true;
  };

  const pickFiles = (files: FileList | null) => {
    if (!files) return;
    const images = Array.from(files).filter(fileOk);
    if (images.length === 0) return;
    const transfer = new DataTransfer();
    for (const file of images) transfer.items.add(file);
    onAddRefs(transfer.files);
  };

  return (
    <div
      className={`chat-composer${dragging ? " dragging" : ""}`}
      onDragOver={(event) => {
        event.preventDefault();
        setDragging(true);
      }}
      onDragLeave={() => setDragging(false)}
      onDrop={(event) => {
        event.preventDefault();
        setDragging(false);
        pickFiles(event.dataTransfer.files);
      }}
    >
      {dragging && <div className="chat-drop-hint">松开上传参考图</div>}
      {refs.length > 0 && (
        <div className="chat-pending">
          {refs.map((ref) => (
            <span className="chat-pending-chip" key={ref.id}>
              <img className="chat-pending-thumb" src={ref.url} alt="参考图" />
              <span className="chat-pending-name">参考图</span>
              <button type="button" className="chat-pending-remove" title="移除" onClick={() => onRemoveRef(ref.id)}>
                <Icon name="x" />
              </button>
            </span>
          ))}
        </div>
      )}

      <div className="chat-compose-row">
        <button
          type="button"
          className="chat-tool"
          title="上传参考图（会先进素材库）"
          disabled={disabled || uploading}
          onClick={() => fileRef.current?.click()}
        >
          <Icon name="plus" />
        </button>
        <input
          ref={fileRef}
          type="file"
          hidden
          multiple
          accept="image/*"
          onChange={(event) => {
            pickFiles(event.target.files);
            event.target.value = "";
          }}
        />
        <textarea
          ref={areaRef}
          className="chat-input"
          value={text}
          rows={1}
          placeholder={placeholder}
          disabled={disabled}
          onChange={(event) => onText(event.target.value)}
          onCompositionStart={() => setComposing(true)}
          onCompositionEnd={() => setComposing(false)}
          onPaste={(event) => {
            const files = Array.from(event.clipboardData.files);
            if (files.length > 0) {
              event.preventDefault();
              pickFiles(event.clipboardData.files);
            }
          }}
          onKeyDown={(event) => {
            if (event.key === "Enter" && !event.shiftKey && !composing) {
              event.preventDefault();
              if (!streaming && !disabled) onSend();
            }
          }}
        />
      </div>

      <div className="chat-composer-bar">
        <div className="chat-bar-main">
          {llmReady && (
            <span className="chat-modes">
              <button
                type="button"
                className={`chat-mode${mode === "agent" ? " is-on" : ""}`}
                onClick={() => onMode("agent")}
              >
                Agent 模式
              </button>
              <button
                type="button"
                className={`chat-mode${mode === "direct" ? " is-on" : ""}`}
                onClick={() => onMode("direct")}
              >
                直接生成
              </button>
            </span>
          )}
          {mode === "direct" && llmReady && (
            <button
              type="button"
              className="chat-tool chat-tool-wide"
              title="让语言模型把口语改写成结构化提示词"
              disabled={!text.trim() || enhancing}
              onClick={onEnhance}
            >
              {enhancing ? "优化中…" : "优化提示词"}
            </button>
          )}
          {mode === "agent" && llmReady && (
            <>
              <ModelPicker
                groups={llmGroups}
                service={llmService}
                model={llmModel}
                onOpen={onLlmOpen}
                onPick={onLlmPick}
                onRefresh={onLlmRefresh}
                onManage={onManageModels}
                onAdd={onAddModels}
                caps={llmCaps}
                refreshing={llmRefreshing}
              />
              <select
                className="chat-select"
                value={effort}
                title="思考强度 reasoning_effort"
                onChange={(event) => onEffort(event.target.value)}
              >
                <option value="">思考：默认</option>
                <option value="off">思考：关</option>
                <option value="low">思考：低</option>
                <option value="medium">思考：中</option>
                <option value="high">思考：高</option>
              </select>
            </>
          )}
          <MediaPicker
            options={mediaOptions}
            value={mediaValue}
            onPick={onMedia}
            onManage={onManageMedia}
          />
          {mediaCurrent?.demo && (
            <span className="chat-demo-hint" title="内置演示只在本机画噪点占位图，不会调用任何真实模型">
              内置演示 · 占位图
            </span>
          )}
          {mode === "direct" &&
            (mediaCurrent?.kind === "T2V" ? (
              <select
                className="chat-select"
                value={seconds}
                title="视频时长"
                onChange={(event) => onSeconds(Number(event.target.value))}
              >
                <option value={3}>3 秒</option>
                <option value={5}>5 秒</option>
                <option value={10}>10 秒</option>
              </select>
            ) : (
              <>
                <span className="chat-chips" title="画幅比例">
                  {RATIOS.map(([label, value]) => (
                    <button
                      key={value}
                      type="button"
                      className={`chat-chip${size === value ? " is-on" : ""}`}
                      onClick={() => onSize(value)}
                    >
                      {label}
                    </button>
                  ))}
                </span>
                <span className="chat-chips" title="张数">
                  {[1, 2, 3, 4].map((count) => (
                    <button
                      key={count}
                      type="button"
                      className={`chat-chip${n === count ? " is-on" : ""}`}
                      onClick={() => onN(count)}
                    >
                      ×{count}
                    </button>
                  ))}
                </span>
                <span className="chat-chips" title="档位">
                  <button
                    type="button"
                    className={`chat-chip${!draft ? " is-on" : ""}`}
                    onClick={() => onDraft(false)}
                  >
                    正式
                  </button>
                  <button
                    type="button"
                    className={`chat-chip${draft ? " is-on" : ""}`}
                    onClick={() => onDraft(true)}
                  >
                    草稿
                  </button>
                </span>
              </>
            ))}
          {estimate !== null && mode === "direct" && (
            <span className="price text-xs">≈ {fmtCents(estimate)}</span>
          )}
        </div>

        {streaming ? (
          <button type="button" className="chat-send stop" onClick={onStop} title="停止生成">
            <span className="chat-stop-square" />
          </button>
        ) : (
          <button
            type="button"
            className="chat-send"
            onClick={onSend}
            disabled={disabled || sending || uploading || !text.trim()}
            title="发送"
          >
            <span>发送</span>
            <span className="chat-send-key">↵</span>
          </button>
        )}
      </div>
    </div>
  );
}
