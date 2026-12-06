// 媒体模型选择器——按供应商分组，带搜索；选中项在按钮上直接可见。
// 和面板聊天页的 ModelPicker 是同一套思路（来源 → 模型 → 能力），但媒体模型
// 只有图片/视频两类，不需要品牌家族那层折叠。

import { useEffect, useMemo, useRef, useState } from "react";
import { PopupMenu } from "../components/PopupMenu";
import {
  CheckIcon, KeyboardArrowDownIcon, SearchIcon, SettingsIcon, StorageIcon,
} from "../components/icons";

export interface MediaModelOption {
  /** `provider|model`，和后端会话字段 mediaProvider|mediaModel 对齐。 */
  key: string;
  provider: string;
  providerLabel: string;
  model: string;
  kind: "image" | "video";
}

export function MediaModelPicker({
  options, value, kind, disabled, onPick, onManage,
}: {
  options: MediaModelOption[];
  value: string;
  kind: "image" | "video";
  disabled: boolean;
  onPick: (key: string) => void;
  onManage: () => void;
}) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const anchor = useRef<HTMLButtonElement | null>(null);
  const search = useRef<HTMLInputElement | null>(null);

  useEffect(() => {
    if (!open) {
      setQuery("");
      return;
    }
    // 触屏不自动聚焦：一点「媒体模型」就弹输入法，列表会被键盘顶掉。
    if (!window.matchMedia("(pointer: fine)").matches) return;
    const frame = requestAnimationFrame(() => requestAnimationFrame(() => search.current?.focus()));
    return () => cancelAnimationFrame(frame);
  }, [open]);

  const q = query.trim().toLowerCase();
  const groups = useMemo(() => {
    const map = new Map<string, { id: string; label: string; models: MediaModelOption[] }>();
    for (const option of options) {
      if (q && !option.model.toLowerCase().includes(q)
          && !option.providerLabel.toLowerCase().includes(q)) continue;
      let group = map.get(option.provider);
      if (!group) {
        group = { id: option.provider, label: option.providerLabel, models: [] };
        map.set(option.provider, group);
      }
      group.models.push(option);
    }
    return [...map.values()];
  }, [options, q]);

  const current = options.find((option) => option.key === value) ?? null;
  const kindLabel = kind === "image" ? "图片" : "视频";

  return (
    <>
      <button
        ref={anchor}
        type="button"
        className="studio-media-picker"
        disabled={disabled}
        onClick={() => {
          if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
          setOpen((state) => !state);
        }}
        title={current ? `${current.providerLabel} / ${current.model}` : `默认${kindLabel}模型`}
      >
        <span className="studio-media-picker-main">
          <span className="studio-media-picker-label">
            {current ? current.model : `默认${kindLabel}模型`}
          </span>
          <span className="studio-media-picker-provider">
            {current ? current.providerLabel : "由 agent 自行选择"}
          </span>
        </span>
        <KeyboardArrowDownIcon size={14} />
      </button>

      <PopupMenu
        open={open}
        anchor={anchor.current}
        onClose={() => setOpen(false)}
        className="studio-media-popup"
        repositionKey={q}
      >
        <div className="studio-media-popup-head">
          <SearchIcon size={14} />
          <input
            ref={search}
            value={query}
            placeholder={`搜索${kindLabel}模型或供应商`}
            onChange={(event) => setQuery(event.target.value)}
          />
        </div>
        <div className="studio-media-popup-list">
          <button
            type="button"
            className={`studio-media-popup-item${value === "" ? " is-selected" : ""}`}
            onClick={() => {
              onPick("");
              setOpen(false);
            }}
          >
            <span className="studio-media-popup-id">默认{kindLabel}模型</span>
            <span className="studio-media-popup-meta">交给 agent 按需求选</span>
            {value === "" && <CheckIcon size={14} />}
          </button>

          {groups.length === 0 && (
            <div className="studio-media-popup-empty">
              {options.length === 0
                ? `还没有可用的${kindLabel}模型：到「设置 → 媒体供应商」配 key 并拉取模型`
                : "没有匹配的模型"}
            </div>
          )}

          {groups.map((group) => (
            <div className="studio-media-popup-group" key={group.id}>
              <div className="studio-media-popup-group-head">
                <StorageIcon size={14} />
                <span className="studio-media-popup-group-label">{group.label}</span>
                <span className="studio-media-popup-count">{group.models.length}</span>
              </div>
              {group.models.map((option) => (
                <button
                  type="button"
                  key={option.key}
                  className={`studio-media-popup-item${option.key === value ? " is-selected" : ""}`}
                  onClick={() => {
                    onPick(option.key);
                    setOpen(false);
                  }}
                >
                  <span className="studio-media-popup-id">{option.model}</span>
                  {option.key === value && <CheckIcon size={14} />}
                </button>
              ))}
            </div>
          ))}
        </div>
        <div className="studio-media-popup-foot">
          <button
            type="button"
            onClick={() => {
              setOpen(false);
              onManage();
            }}
          >
            <SettingsIcon size={14} />
            管理媒体供应商
          </button>
        </div>
      </PopupMenu>
    </>
  );
}
