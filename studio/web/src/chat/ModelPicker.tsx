import { ReactNode, useEffect, useMemo, useRef, useState } from "react";
import Icon from "../components/ui/Icon";

export interface Badge {
  text: string;
  tone?: "accent" | "warm" | "plain";
}

export interface ModelGroup {
  service: string;
  label: string;
  currentModel?: string;
  models: string[];
}

export interface TreeModel {
  id: string;
  family: string;
  badges?: Badge[];
}

export interface TreeSource {
  id: string;
  label: string;
  models: TreeModel[];
}

/** 模型家族按 id 猜（与面板同一套规则），不依赖额外目录。 */
export function modelFamily(id: string): string {
  const leaf = id.split("/").pop()?.toLowerCase() ?? id.toLowerCase();
  if (leaf.includes("qwen") || leaf.includes("qwq")) return "Qwen";
  if (leaf.includes("deepseek")) return "DeepSeek";
  if (leaf.includes("kimi") || leaf.includes("moonshot")) return "Kimi";
  if (leaf.includes("glm") || leaf.includes("zhipu")) return "GLM";
  if (leaf.includes("minimax")) return "MiniMax";
  if (leaf.includes("hunyuan") || /^hy[0-9]/.test(leaf)) return "混元";
  if (leaf.includes("doubao")) return "豆包";
  if (leaf.includes("claude")) return "Claude";
  if (leaf.includes("gemini") || leaf.includes("gemma")) return "Gemini";
  if (/^(gpt|o[1-9]|chatgpt)/.test(leaf)) return "OpenAI";
  if (leaf.includes("grok")) return "Grok";
  if (leaf.includes("llama")) return "Llama";
  if (leaf.includes("mistral") || leaf.includes("mixtral")) return "Mistral";
  if (leaf.includes("ernie") || leaf.includes("wenxin")) return "文心";
  return "其他";
}

const FAMILY_ORDER = ["Qwen", "DeepSeek", "Kimi", "GLM", "MiniMax", "混元", "豆包",
  "Claude", "Gemini", "OpenAI", "Grok", "Llama", "Mistral", "文心", "其他"];

function readSet(key: string): Set<string> {
  try {
    const value = JSON.parse(localStorage.getItem(key) ?? "[]") as unknown;
    return new Set(Array.isArray(value)
      ? value.filter((item): item is string => typeof item === "string")
      : []);
  } catch {
    return new Set();
  }
}

function writeSet(key: string, value: Set<string>) {
  try {
    localStorage.setItem(key, JSON.stringify([...value]));
  } catch {
    /* 存储被禁用也不影响使用 */
  }
}

function familiesOf(models: TreeModel[]): Array<[string, TreeModel[]]> {
  const map = new Map<string, TreeModel[]>();
  for (const model of models) {
    const list = map.get(model.family);
    if (list) list.push(model);
    else map.set(model.family, [model]);
  }
  return [...map.entries()].sort((a, b) => {
    const left = FAMILY_ORDER.indexOf(a[0]);
    const right = FAMILY_ORDER.indexOf(b[0]);
    return (left < 0 ? 99 : left) - (right < 0 ? 99 : right);
  });
}

/**
 * 模型选择器（面板 chat/ModelPicker 的结构）：来源（盘符）→ 家族（文件夹）
 * → 模型（文件）。搜索、隐藏来源、能力标签、底部管理入口都在这里。
 * 语言模型和生成模型共用这一棵树。
 */
export function TreePicker({
  sources,
  source,
  model,
  label,
  disabled,
  hideKey,
  searchPlaceholder,
  allowDefault,
  defaultLabel = "默认模型",
  onOpen,
  onRefresh,
  refreshing,
  onPick,
  footer,
}: {
  sources: TreeSource[];
  source: string;
  model: string;
  label: string;
  disabled?: boolean;
  hideKey: string;
  searchPlaceholder: string;
  allowDefault?: boolean;
  defaultLabel?: string;
  onOpen?: () => void;
  onRefresh?: () => void;
  refreshing?: boolean;
  onPick: (source: string, model: string) => void;
  footer?: ReactNode;
}) {
  const [open, setOpen] = useState(false);
  const [query, setQuery] = useState("");
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set());
  const [hidden, setHidden] = useState<Set<string>>(() => readSet(`${hideKey}.hidden`));
  const [showHidden, setShowHidden] = useState(false);
  const root = useRef<HTMLDivElement | null>(null);
  const searchRef = useRef<HTMLInputElement | null>(null);
  // onOpen 每次渲染都是新函数；只用 ref 调它，避免打开面板时反复触发拉取。
  const onOpenRef = useRef(onOpen);
  onOpenRef.current = onOpen;

  useEffect(() => writeSet(`${hideKey}.hidden`, hidden), [hidden, hideKey]);

  useEffect(() => {
    if (!open) {
      setQuery("");
      return;
    }
    onOpenRef.current?.();
    const onDown = (event: MouseEvent) => {
      if (root.current && !root.current.contains(event.target as Node)) setOpen(false);
    };
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") setOpen(false);
    };
    document.addEventListener("mousedown", onDown);
    document.addEventListener("keydown", onKey);
    const frame = requestAnimationFrame(() => searchRef.current?.focus());
    return () => {
      document.removeEventListener("mousedown", onDown);
      document.removeEventListener("keydown", onKey);
      cancelAnimationFrame(frame);
    };
  }, [open]);

  const toggle = (id: string) =>
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });

  const hide = (id: string) =>
    setHidden((prev) => {
      const next = new Set(prev);
      next.add(id);
      return next;
    });

  const unhide = (id: string) =>
    setHidden((prev) => {
      const next = new Set(prev);
      next.delete(id);
      return next;
    });

  const q = query.trim().toLowerCase();
  const filtered = useMemo(
    () =>
      sources
        .map((item) => ({
          ...item,
          models: item.models.filter((m) => !q || m.id.toLowerCase().includes(q)),
        }))
        .filter((item) =>
          !q || item.models.length > 0 || item.label.toLowerCase().includes(q)
        ),
    [sources, q]
  );
  const visibleSources = filtered.filter((item) => !hidden.has(item.id) || !!q);
  const hiddenSources = filtered.filter((item) => hidden.has(item.id) && !q);

  const pick = (nextSource: string, nextModel: string) => {
    onPick(nextSource, nextModel);
    setOpen(false);
  };

  return (
    <div className="model-picker" ref={root}>
      <button
        type="button"
        className={`chat-select model-picker-btn${open ? " is-open" : ""}`}
        disabled={disabled}
        onClick={() => setOpen((value) => !value)}
      >
        <span className="model-picker-label">{label}</span>
        <span className="model-picker-caret">▾</span>
      </button>

      {open && (
        <div className="model-picker-pop popover">
          <div className="model-picker-head">
            <label className="model-picker-search">
              <Icon name="search" />
              <input
                ref={searchRef}
                value={query}
                placeholder={searchPlaceholder}
                onChange={(event) => setQuery(event.target.value)}
              />
            </label>
            {onRefresh && (
              <button
                type="button"
                className="model-picker-icon"
                title="刷新列表（会写回本地缓存）"
                onClick={onRefresh}
              >
                {refreshing ? "…" : "⟳"}
              </button>
            )}
          </div>

          <div className="model-picker-list">
            {allowDefault && (
              <button
                type="button"
                className="model-picker-file root"
                onClick={() => pick("", "")}
              >
                <span>{defaultLabel}</span>
                {!source && !model && <span className="model-picker-check">✓</span>}
              </button>
            )}

            {visibleSources.length === 0 && hiddenSources.length === 0 ? (
              <div className="model-picker-empty">
                还没有可选的模型。配置 key 后点右上角刷新，或去下面的管理入口。
              </div>
            ) : (
              visibleSources.map((item) => {
                const isOpen = expanded.has(item.id) || !!q;
                return (
                  <div key={item.id} className="model-picker-source">
                    <div className="model-picker-row">
                      <button
                        type="button"
                        className="model-picker-toggle"
                        onClick={() => toggle(item.id)}
                      >
                        <span className="model-picker-chevron">{isOpen ? "▾" : "▸"}</span>
                        <Icon name="layers" />
                        <span className="model-picker-name">{item.label}</span>
                        <span className="model-picker-count">{item.models.length}</span>
                      </button>
                      <button
                        type="button"
                        className="model-picker-hide"
                        onClick={() => hide(item.id)}
                      >
                        隐藏
                      </button>
                    </div>
                    {isOpen &&
                      familiesOf(item.models).map(([family, models]) => (
                        <div key={`${item.id}-${family}`} className="model-picker-family">
                          <div className="model-picker-family-title">
                            <Icon name="folder" />
                            {family}
                            <span className="model-picker-count">{models.length}</span>
                          </div>
                          {models.map((m) => (
                            <button
                              key={m.id}
                              type="button"
                              className="model-picker-file"
                              onClick={() => pick(item.id, m.id)}
                              title={m.id}
                            >
                              <span className="model-picker-model-id">{m.id}</span>
                              {(m.badges ?? []).map((badge) => (
                                <span
                                  key={badge.text}
                                  className={`model-badge ${badge.tone ?? "plain"}`}
                                >
                                  {badge.text}
                                </span>
                              ))}
                              {item.id === source && model === m.id && (
                                <span className="model-picker-check">✓</span>
                              )}
                            </button>
                          ))}
                        </div>
                      ))}
                  </div>
                );
              })
            )}

            {hiddenSources.length > 0 && (
              <div className="model-picker-hidden">
                <button
                  type="button"
                  className="model-picker-row folder"
                  onClick={() => setShowHidden((value) => !value)}
                >
                  <span className="model-picker-chevron">{showHidden ? "▾" : "▸"}</span>
                  <span className="model-picker-name">已隐藏（{hiddenSources.length}）</span>
                </button>
                {showHidden &&
                  hiddenSources.map((item) => (
                    <div key={item.id} className="model-picker-row">
                      <span className="model-picker-name dim">{item.label}</span>
                      <button
                        type="button"
                        className="model-picker-hide"
                        onClick={() => unhide(item.id)}
                      >
                        显示
                      </button>
                    </div>
                  ))}
              </div>
            )}
          </div>

          {footer && <div className="model-picker-foot">{footer}</div>}
        </div>
      )}
    </div>
  );
}

/** 语言模型选择器：服务 → 家族 → 模型，能力标签来自 models.dev。 */
export default function ModelPicker({
  groups,
  caps,
  service,
  model,
  disabled,
  onOpen,
  onPick,
  onRefresh,
  onManage,
  onAdd,
  refreshing,
}: {
  groups: ModelGroup[];
  caps: Record<string, Record<string, { vision?: boolean; reasoning?: boolean; tools?: boolean }>>;
  service: string;
  model: string;
  disabled?: boolean;
  onOpen: () => void;
  onPick: (service: string, model: string) => void;
  onRefresh: () => void;
  onManage: () => void;
  onAdd: () => void;
  refreshing?: boolean;
}) {
  const sources: TreeSource[] = groups.map((group) => {
    const ids = new Set(group.models);
    if (group.currentModel) ids.add(group.currentModel);
    return {
      id: group.service,
      label: group.label,
      models: [...ids].map((id) => {
        const flags = caps[group.service]?.[id];
        const badges: Badge[] = [];
        if (flags?.vision) badges.push({ text: "图片", tone: "accent" });
        if (flags?.reasoning) badges.push({ text: "思考", tone: "warm" });
        if (flags?.tools) badges.push({ text: "工具", tone: "warm" });
        return { id, family: modelFamily(id), badges };
      }),
    };
  });

  const current = groups.find((item) => item.service === service);
  const label = !service
    ? "默认模型"
    : `${current?.label ?? service}${model ? ` · ${model}` : ""}`;

  return (
    <TreePicker
      sources={sources}
      source={service}
      model={model}
      label={label}
      disabled={disabled}
      hideKey="studio.modelPicker"
      searchPlaceholder="搜索模型、品牌或来源"
      allowDefault
      onOpen={onOpen}
      onRefresh={onRefresh}
      refreshing={refreshing}
      onPick={onPick}
      footer={
        <>
          <button type="button" className="model-picker-foot-btn" onClick={onAdd}>
            <Icon name="plus" />
            添加模型服务
          </button>
          <button type="button" className="model-picker-foot-btn" onClick={onManage}>
            <Icon name="sliders" />
            管理模型服务
          </button>
        </>
      }
    />
  );
}
