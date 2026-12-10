// 媒体服务管理器：左列表 + 右详情，和聊天模型管理同一套用法。
// 语言模式只读展示面板账户；媒体模式的 key 由面板 /api/media/* 持有，
// 生成调用仍由 Studio 的 provider 执行（测试连接 / 拉取模型走 Studio 代理）。

import { useCallback, useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api as panelApi } from "../../api";
import type {
  MediaServiceGroup, MediaServiceKey, MediaServiceModel, MediaServiceProvider,
} from "../../types";
import { AddIcon, DeleteIcon, RefreshIcon, SearchIcon } from "../../components/icons";
import { ModelCaps, capabilitySourceLabel } from "../../pages/chat/ModelCaps";
import type { StudioApi } from "../studioApi";

type Mode = "language" | "media";

interface Draft {
  key: string;
  baseUrl: string;
}

interface Feedback {
  tone: "ok" | "error" | "info";
  text: string;
}

const EMPTY_DRAFT: Draft = { key: "", baseUrl: "" };

const KIND_LABEL: Record<string, string> = {
  image: "图片", video: "视频", audio: "语音", text: "文本", unknown: "未知",
};

const UNIT_LABEL: Record<string, string> = {
  image: "张", second: "秒",
};

function capabilityLabels(group: MediaServiceGroup): string[] {
  const out: string[] = [];
  if (group.llm.length > 0) out.push("语言");
  for (const cap of group.capabilities) {
    if (cap === "llm") continue;
    const label = cap === "image" ? "图片" : cap === "video" ? "视频" : cap === "audio" ? "语音" : cap;
    if (!out.includes(label)) out.push(label);
  }
  return out;
}

function modelCount(group: MediaServiceGroup): number {
  const media = group.media.reduce((sum, provider) => sum + provider.models.length, 0);
  const llm = group.llm.reduce((sum, account) => sum + (account.models?.length ?? 0), 0);
  return media + llm;
}

function configured(group: MediaServiceGroup): boolean {
  return group.media.some((provider) => provider.configured);
}

function providerLetter(group: MediaServiceGroup): string {
  return (group.label || group.id).slice(0, 1).toUpperCase();
}

function priceLabel(model: MediaServiceModel): string {
  if (model.unitCents == null || model.unitCents < 0) return "—";
  if (model.unitCents === 0) return "免费";
  const unit = model.unit ? `/${UNIT_LABEL[model.unit] ?? model.unit}` : "";
  return `¥${(model.unitCents / 100).toFixed(2)}${unit}`;
}

function kindLabel(kind?: string | null): string {
  return KIND_LABEL[kind ?? "unknown"] ?? kind ?? "未知";
}

export default function MediaServicesPanel({ api }: { api: StudioApi }) {
  const [params, setSearchParams] = useSearchParams();
  const mode: Mode = params.get("mode") === "language" ? "language" : "media";
  const [groups, setGroups] = useState<MediaServiceGroup[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [modelQuery, setModelQuery] = useState("");
  const [kindFilter, setKindFilter] = useState<"all" | "image" | "video" | "audio">("all");
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [busy, setBusy] = useState<Record<string, boolean>>({});
  const [notes, setNotes] = useState<Record<string, Feedback>>({});
  const [pulled, setPulled] = useState<Record<string, { source: string; count: number }>>({});

  const load = useCallback(async () => {
    setLoadError(null);
    try {
      const result = await panelApi.mediaProviders();
      setGroups(Array.isArray(result.services) ? result.services : []);
    } catch (error) {
      setLoadError((error as Error).message || "读取媒体服务失败");
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  const visibleGroups = useMemo(() => {
    const usable = groups.filter((group) =>
      mode === "language" ? group.llm.length > 0 : group.media.length > 0);
    const needle = query.trim().toLowerCase();
    if (!needle) return usable;
    return usable.filter((group) =>
      group.label.toLowerCase().includes(needle)
      || group.id.toLowerCase().includes(needle)
      || group.llm.some((account) => account.label.toLowerCase().includes(needle))
      || group.media.some((provider) => provider.label.toLowerCase().includes(needle)));
  }, [groups, mode, query]);

  useEffect(() => {
    if (visibleGroups.length === 0) {
      if (selectedId !== null) setSelectedId(null);
      return;
    }
    if (!selectedId || !visibleGroups.some((group) => group.id === selectedId)) {
      setSelectedId(visibleGroups[0].id);
    }
  }, [visibleGroups, selectedId]);

  const selected = visibleGroups.find((group) => group.id === selectedId) ?? null;

  const switchMode = (next: Mode) => {
    setSearchParams((current) => {
      const copy = new URLSearchParams(current);
      copy.set("mode", next);
      return copy;
    }, { replace: true });
    setKindFilter("all");
    setModelQuery("");
    setSelectedId(null);
  };

  const setDraft = (providerId: string, patch: Partial<Draft>) =>
    setDrafts((current) => ({
      ...current,
      [providerId]: { ...(current[providerId] ?? EMPTY_DRAFT), ...patch },
    }));

  const setNote = (id: string, value: Feedback | null) =>
    setNotes((current) => {
      const next = { ...current };
      if (value) next[id] = value;
      else delete next[id];
      return next;
    });

  const run = async (id: string, task: () => Promise<void>) => {
    setBusy((current) => ({ ...current, [id]: true }));
    try {
      await task();
    } catch (error) {
      setNote(id, { tone: "error", text: `操作失败：${(error as Error).message}` });
    } finally {
      setBusy((current) => ({ ...current, [id]: false }));
    }
  };

  const saveKey = (provider: MediaServiceProvider) =>
    run(`save:${provider.id}`, async () => {
      const draft = drafts[provider.id] ?? EMPTY_DRAFT;
      if (!draft.key.trim()) {
        setNote(provider.id, { tone: "error", text: "先填 API Key" });
        return;
      }
      await panelApi.addMediaKey(provider.id, {
        key: draft.key.trim(),
        baseUrl: draft.baseUrl.trim() || null,
      });
      setDraft(provider.id, EMPTY_DRAFT);
      await load();
      setNote(provider.id, { tone: "ok", text: "已保存到面板（只回显尾号）" });
    });

  const deleteKey = (provider: MediaServiceProvider, key: MediaServiceKey) =>
    run(`delete:${key.id}`, async () => {
      await panelApi.deleteMediaKey(provider.id, key.id);
      await load();
      setNote(provider.id, { tone: "info", text: "已删除该密钥" });
    });

  const testProvider = (provider: MediaServiceProvider) =>
    run(`test:${provider.id}`, async () => {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; hint?: string; error?: string }>(
        "providers/test",
        { provider: provider.id },
      );
      const ok = result.ok !== false;
      setNote(provider.id, {
        tone: ok ? "ok" : "error",
        text: ok
          ? `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${result.hint ? ` · ${result.hint}` : ""}`
          : result.hint || result.error || "连接失败",
      });
    });

  const pullModels = (provider: MediaServiceProvider) =>
    run(`pull:${provider.id}`, async () => {
      const result = await api.get<{ source?: string; models?: { id: string; kind?: string }[] }>(
        `providers/${provider.id}/models`,
      );
      const list = result.models ?? [];
      setPulled((current) => ({
        ...current,
        [provider.id]: { source: result.source ?? "static", count: list.length },
      }));
      setNote(provider.id, {
        tone: "info",
        text: `拉到 ${list.length} 个模型，来源：${result.source ?? "static"}`,
      });
    });

  const visibleModels = (provider: MediaServiceProvider) => {
    const needle = modelQuery.trim().toLowerCase();
    return provider.models.filter((model) => {
      if (kindFilter !== "all" && model.kind !== kindFilter) return false;
      return !needle || model.id.toLowerCase().includes(needle);
    });
  };

  if (loading) {
    return (
      <div className="studio-loading" style={{ height: 240 }}>
        <span className="spinner" />
        加载媒体服务…
      </div>
    );
  }

  return (
    <>
      <div className="studio-media-toolbar">
        <button
          type="button"
          className={`studio-media-mode${mode === "language" ? " is-active" : ""}`}
          aria-pressed={mode === "language"}
          onClick={() => switchMode("language")}
        >
          <span className="studio-media-radio">{mode === "language" ? "●" : "○"}</span>
          语言模型
        </button>
        <button
          type="button"
          className={`studio-media-mode${mode === "media" ? " is-active" : ""}`}
          aria-pressed={mode === "media"}
          onClick={() => switchMode("media")}
        >
          <span className="studio-media-radio">{mode === "media" ? "●" : "○"}</span>
          媒体模型
        </button>
        <span className="spacer" />
        <span className="studio-muted">
          {mode === "language"
            ? "语言模型的账户与 key 在面板「账户」里管理；这里只读展示。"
            : "媒体 key 统一存在面板，Studio 启动时继承；生图 / 生视频仍由实例执行。"}
        </span>
        {mode === "language" && (
          <a className="btn btn-text" href="/accounts" target="_blank" rel="noreferrer">
            管理面板账户
          </a>
        )}
        <button className="btn btn-text" disabled={busy.reload} onClick={() => void run("reload", load)}>
          <RefreshIcon size={15} /> 刷新
        </button>
      </div>

      {loadError && <div className="studio-note is-error">{loadError}</div>}

      <div className="studio-media-layout">
        <aside className="studio-media-list">
          <label className="studio-media-search">
            <SearchIcon size={14} />
            <input
              value={query}
              placeholder="搜索服务"
              onChange={(event) => setQuery(event.target.value)}
            />
          </label>
          <div className="studio-media-items">
            {visibleGroups.map((group) => (
              <button
                key={group.id}
                type="button"
                className={`studio-media-item${group.id === selectedId ? " is-active" : ""}`}
                onClick={() => setSelectedId(group.id)}
              >
                <span className="studio-media-avatar">{providerLetter(group)}</span>
                <span className="studio-media-text">
                  <span className="studio-media-name">
                    {group.label}
                    {group.demo && <span className="studio-chip">演示</span>}
                  </span>
                  <span className="studio-media-sub">
                    {capabilityLabels(group).join(" · ") || "无模型"} · {modelCount(group)} 个模型
                  </span>
                </span>
                <span
                  className={`studio-media-dot${configured(group) || group.demo ? " is-ok" : ""}`}
                  title={configured(group) || group.demo ? "已配置" : "还没有 key"}
                />
              </button>
            ))}
            {visibleGroups.length === 0 && (
              <div className="studio-media-empty">
                {mode === "language" ? "还没有语言模型服务。" : "还没有媒体模型服务。"}
              </div>
            )}
          </div>
        </aside>

        <section className="studio-media-detail">
          {!selected ? (
            <div className="studio-media-empty-detail">
              <span className="studio-media-empty-icon">🔌</span>
              <h2>{mode === "language" ? "还没有语言模型服务" : "还没有媒体模型服务"}</h2>
              <p>
                {mode === "language"
                  ? "到面板「账户」里添加一个模型服务，Studio 会在启动时继承。"
                  : "在左栏选择一个供应商，填好 API Key 后即可在生成里使用。"}
              </p>
            </div>
          ) : mode === "language" ? (
            <LanguageDetail group={selected} />
          ) : (
            <MediaDetail
              group={selected}
              drafts={drafts}
              busy={busy}
              notes={notes}
              pulled={pulled}
              modelQuery={modelQuery}
              kindFilter={kindFilter}
              onModelQuery={setModelQuery}
              onKindFilter={setKindFilter}
              onDraft={setDraft}
              onSave={saveKey}
              onDelete={deleteKey}
              onTest={testProvider}
              onPull={pullModels}
              visibleModels={visibleModels}
            />
          )}
        </section>
      </div>
    </>
  );
}

function LanguageDetail({ group }: { group: MediaServiceGroup }) {
  return (
    <>
      <header className="studio-media-head">
        <span className="studio-media-avatar large">{providerLetter(group)}</span>
        <div className="studio-media-head-text">
          <h2>{group.label}</h2>
          <p>{capabilityLabels(group).join(" · ")} · 只读（账户由面板持有）</p>
        </div>
      </header>
      {group.llm.map((account) => (
        <div className="studio-settings-card" key={account.id}>
          <div className="studio-media-provider-head">
            <span className="studio-media-name">{account.label}</span>
            <span className="studio-chip">{account.vendor}</span>
            {account.maskedKey && <span className="studio-key-tail">{account.maskedKey}</span>}
          </div>
          <div className="studio-media-hint">{account.baseUrl || "默认端点"}</div>
          <div className="studio-model-list">
            {(account.models ?? []).map((model) => (
              <div className="studio-model-row" key={model.id}>
                <span className="studio-model-id" title={model.id}>{model.id}</span>
                <span className="studio-model-caps"><ModelCaps caps={model.capabilities} /></span>
                <span className={`chat-cap-source ${model.capabilities.source}`}>
                  {capabilitySourceLabel(model.capabilities.source)}
                </span>
                <span className="studio-model-meta">
                  {Math.round(model.capabilities.maxContext / 1000)}K / {Math.round(model.capabilities.maxOutput / 1000)}K
                </span>
              </div>
            ))}
            {(account.models ?? []).length === 0 && (
              <div className="studio-media-empty">这个账户还没有模型列表。</div>
            )}
          </div>
        </div>
      ))}
    </>
  );
}

interface MediaDetailProps {
  group: MediaServiceGroup;
  drafts: Record<string, Draft>;
  busy: Record<string, boolean>;
  notes: Record<string, Feedback>;
  pulled: Record<string, { source: string; count: number }>;
  modelQuery: string;
  kindFilter: "all" | "image" | "video" | "audio";
  onModelQuery: (value: string) => void;
  onKindFilter: (value: "all" | "image" | "video" | "audio") => void;
  onDraft: (providerId: string, patch: Partial<Draft>) => void;
  onSave: (provider: MediaServiceProvider) => void;
  onDelete: (provider: MediaServiceProvider, key: MediaServiceKey) => void;
  onTest: (provider: MediaServiceProvider) => void;
  onPull: (provider: MediaServiceProvider) => void;
  visibleModels: (provider: MediaServiceProvider) => MediaServiceModel[];
}

function MediaDetail(props: MediaDetailProps) {
  const { group } = props;
  const kinds = new Set(group.media.flatMap((provider) => provider.models.map((model) => model.kind)));
  return (
    <>
      <header className="studio-media-head">
        <span className="studio-media-avatar large">{providerLetter(group)}</span>
        <div className="studio-media-head-text">
          <h2>{group.label}</h2>
          <p>
            {capabilityLabels(group).join(" · ")}
            {group.demo ? " · 没有真实服务时的演示供应商" : " · 图片 / 视频生成"}
          </p>
        </div>
        <span className="spacer" />
        {group.capabilities.filter((cap) => cap !== "llm").map((cap) => (
          <span className="studio-chip" key={cap}>{kindLabel(cap)}</span>
        ))}
      </header>

      {group.media.map((provider) => {
        const draft = props.drafts[provider.id] ?? EMPTY_DRAFT;
        const note = props.notes[provider.id];
        const pulled = props.pulled[provider.id];
        const rows = props.visibleModels(provider);
        return (
          <div className="studio-settings-card" key={provider.id}>
            <div className="studio-media-provider-head">
              <span className="studio-media-name">{provider.label}</span>
              <span className={`studio-chip${provider.configured ? " is-on" : ""}`}>
                {provider.configured ? "已配置" : "未配置"}
              </span>
              {provider.capabilities.map((cap) => (
                <span className="studio-chip" key={cap}>{cap}</span>
              ))}
              {pulled && (
                <span className="studio-chip">目录：{pulled.source} · {pulled.count}</span>
              )}
              <span className="spacer" />
              {!group.demo && (
                <>
                  <button
                    className="btn btn-text"
                    disabled={props.busy[`test:${provider.id}`]}
                    onClick={() => props.onTest(provider)}
                  >
                    <RefreshIcon size={15} /> 测试连接
                  </button>
                  <button
                    className="btn btn-text"
                    disabled={props.busy[`pull:${provider.id}`]}
                    onClick={() => props.onPull(provider)}
                  >
                    拉取模型
                  </button>
                </>
              )}
            </div>

            {!group.demo && (
              <>
                {provider.keys.length > 0 && (
                  <div className="studio-key-list">
                    {provider.keys.map((key, index) => (
                      <span className="studio-key" key={key.id}>
                        <span className="studio-key-tail">{key.keyTail || "…"}</span>
                        {key.baseUrl && <span className="studio-key-url">{key.baseUrl}</span>}
                        <span className="studio-chip">
                          {key.source === "account" ? "面板账户" : key.label || "用户密钥"}
                        </span>
                        {index === 0 && <span className="studio-chip is-on">使用中</span>}
                        {key.removable !== false && (
                          <button
                            className="studio-key-delete"
                            title="删除该密钥"
                            disabled={props.busy[`delete:${key.id}`]}
                            onClick={() => props.onDelete(provider, key)}
                          >
                            <DeleteIcon size={13} />
                          </button>
                        )}
                      </span>
                    ))}
                  </div>
                )}

                <div className="studio-key-form">
                  <input
                    className="studio-input"
                    type="password"
                    autoComplete="new-password"
                    placeholder="API Key"
                    value={draft.key}
                    onChange={(event) => props.onDraft(provider.id, { key: event.target.value })}
                  />
                  <input
                    className="studio-input"
                    placeholder="Base URL（可空，走供应商默认）"
                    value={draft.baseUrl}
                    onChange={(event) => props.onDraft(provider.id, { baseUrl: event.target.value })}
                  />
                  <button
                    className="btn btn-raised"
                    disabled={props.busy[`save:${provider.id}`]}
                    onClick={() => props.onSave(provider)}
                  >
                    <AddIcon size={15} /> 保存密钥
                  </button>
                </div>
              </>
            )}

            {note && <div className={`studio-note is-${note.tone}`}>{note.text}</div>}

            <div className="studio-model-head">
              <div className="studio-media-name">模型 <span className="studio-count">{provider.models.length}</span></div>
              <span className="spacer" />
              <label className="studio-media-search compact">
                <SearchIcon size={13} />
                <input
                  value={props.modelQuery}
                  placeholder="搜索模型"
                  onChange={(event) => props.onModelQuery(event.target.value)}
                />
              </label>
              {kinds.size > 0 && (
                <div className="studio-media-kinds">
                  {(["all", "image", "video", "audio"] as const)
                    .filter((kind) => kind === "all" || kinds.has(kind))
                    .map((kind) => (
                      <button
                        key={kind}
                        type="button"
                        className={`studio-media-kind${props.kindFilter === kind ? " is-active" : ""}`}
                        onClick={() => props.onKindFilter(kind)}
                      >
                        {kind === "all" ? "全部" : kindLabel(kind)}
                      </button>
                    ))}
                </div>
              )}
            </div>

            <div className="studio-model-list">
              {rows.length === 0 ? (
                <div className="studio-media-empty">没有匹配的模型。</div>
              ) : rows.map((model) => (
                <div className="studio-model-row" key={model.id}>
                  <span className="studio-model-id" title={model.id}>{model.id}</span>
                  <span className={`studio-kind-badge ${model.kind}`}>{kindLabel(model.kind)}</span>
                  <span className="studio-model-meta">{priceLabel(model)}</span>
                  <span className="studio-model-meta">
                    {model.version ? `v${model.version}` : ""}
                  </span>
                  <span className="studio-chip">
                    {model.source === "cloud" ? "实时" : "静态"}
                  </span>
                </div>
              ))}
            </div>
            <div className="studio-media-hint">
              模型目录来自面板内置清单；「拉取模型」会问供应商实时目录，失败时仍回退静态清单。
            </div>
          </div>
        );
      })}
    </>
  );
}
