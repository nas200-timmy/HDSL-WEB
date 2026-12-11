// 媒体服务管理器：直接复用聊天「模型服务」的 DOM 与样式
// （chat-providers / chat-provider-list / chat-settings-card / chat-model-row）。
//
// 左侧一个服务组（MiniMax 同时有语言、图片、视频也只有一个条目）；右侧一次
// 只显示一个具体服务：多个媒体供应商（H3 Image / 海螺视频）用二级 tab 切换，
// 不再把多张连接卡上下堆在一起。key 由面板 /api/media/* 持有，调用仍走 Studio。

import { useCallback, useEffect, useMemo, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { api as panelApi } from "../../api";
import type {
  MediaServiceAccount, MediaServiceGroup, MediaServiceKey, MediaServiceModel,
  MediaServiceProvider,
} from "../../types";
import {
  AddIcon, CheckCircleIcon, DeleteIcon, ErrorIcon, RefreshIcon, SearchIcon,
} from "../../components/icons";
import { ModelCaps, capabilitySourceLabel } from "../../pages/chat/ModelCaps";
import type { StudioApi } from "../studioApi";

type Mode = "language" | "media";
type KindFilter = "all" | "image" | "video" | "audio";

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

function capabilityLabels(group: MediaServiceGroup, mode: Mode): string[] {
  const out: string[] = [];
  if (mode === "language") {
    if (group.llm.length > 0) out.push("语言");
    return out;
  }
  for (const cap of group.capabilities) {
    if (cap === "llm") continue;
    const label = cap === "image" ? "图片" : cap === "video" ? "视频" : cap === "audio" ? "语音" : cap;
    if (!out.includes(label)) out.push(label);
  }
  return out;
}

function modelCount(group: MediaServiceGroup, mode: Mode): number {
  if (mode === "language") {
    return group.llm.reduce((sum, account) => sum + (account.models?.length ?? 0), 0);
  }
  return group.media.reduce((sum, provider) => sum + provider.models.length, 0);
}

function configured(group: MediaServiceGroup): boolean {
  return group.media.some((provider) => provider.configured);
}

function providerLetter(label: string): string {
  return (label || "?").slice(0, 1).toUpperCase();
}

function kindLabel(kind?: string | null): string {
  return KIND_LABEL[kind ?? "unknown"] ?? kind ?? "未知";
}

function priceLabel(model: MediaServiceModel): string {
  if (model.unitCents == null || model.unitCents < 0) return "—";
  if (model.unitCents === 0) return "免费";
  const unit = model.unit ? `/${UNIT_LABEL[model.unit] ?? model.unit}` : "";
  return `¥${(model.unitCents / 100).toFixed(2)}${unit}`;
}

function hostOf(url?: string | null): string {
  if (!url) return "";
  try {
    return new URL(url).host;
  } catch {
    return url;
  }
}

export default function MediaServicesPanel({ api }: { api: StudioApi }) {
  const [params, setSearchParams] = useSearchParams();
  const mode: Mode = params.get("mode") === "language" ? "language" : "media";
  const [groups, setGroups] = useState<MediaServiceGroup[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [activeMediaId, setActiveMediaId] = useState<string | null>(null);
  const [activeLlmId, setActiveLlmId] = useState<string | null>(null);
  const [modelQuery, setModelQuery] = useState("");
  const [kindFilter, setKindFilter] = useState<KindFilter>("all");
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
      setLoadError((error as Error).message || "读取模型服务失败");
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

  const mediaProviders = selected?.media ?? [];
  const llmAccounts = selected?.llm ?? [];
  const provider = mediaProviders.find((item) => item.id === activeMediaId)
    ?? mediaProviders[0]
    ?? null;
  const account = llmAccounts.find((item) => item.id === activeLlmId)
    ?? llmAccounts[0]
    ?? null;

  useEffect(() => {
    if (provider && provider.id !== activeMediaId) setActiveMediaId(provider.id);
    if (account && account.id !== activeLlmId) setActiveLlmId(account.id);
  }, [provider, account, activeMediaId, activeLlmId]);

  const switchMode = (next: Mode) => {
    setSearchParams((current) => {
      const copy = new URLSearchParams(current);
      copy.set("mode", next);
      return copy;
    }, { replace: true });
    setKindFilter("all");
    setModelQuery("");
    setSelectedId(null);
    setActiveMediaId(null);
    setActiveLlmId(null);
  };

  const pickGroup = (id: string) => {
    setSelectedId(id);
    setActiveMediaId(null);
    setActiveLlmId(null);
    setKindFilter("all");
    setModelQuery("");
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

  const saveKey = (target: MediaServiceProvider) =>
    run(`save:${target.id}`, async () => {
      const draft = drafts[target.id] ?? EMPTY_DRAFT;
      if (!draft.key.trim()) {
        setNote(target.id, { tone: "error", text: "先填 API Key" });
        return;
      }
      await panelApi.addMediaKey(target.id, {
        key: draft.key.trim(),
        baseUrl: draft.baseUrl.trim() || null,
      });
      setDraft(target.id, EMPTY_DRAFT);
      await load();
      setNote(target.id, { tone: "ok", text: "已保存到面板（只回显尾号）" });
    });

  const deleteKey = (target: MediaServiceProvider, key: MediaServiceKey) =>
    run(`delete:${key.id}`, async () => {
      await panelApi.deleteMediaKey(target.id, key.id);
      await load();
      setNote(target.id, { tone: "info", text: "已删除该密钥" });
    });

  const testProvider = (target: MediaServiceProvider) =>
    run(`test:${target.id}`, async () => {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; hint?: string; error?: string }>(
        "providers/test",
        { provider: target.id },
      );
      const ok = result.ok !== false;
      setNote(target.id, {
        tone: ok ? "ok" : "error",
        text: ok
          ? `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${result.hint ? ` · ${result.hint}` : ""}`
          : result.hint || result.error || "连接失败",
      });
    });

  const pullModels = (target: MediaServiceProvider) =>
    run(`pull:${target.id}`, async () => {
      const result = await api.get<{ source?: string; models?: { id: string; kind?: string }[] }>(
        `providers/${target.id}/models`,
      );
      const list = result.models ?? [];
      setPulled((current) => ({
        ...current,
        [target.id]: { source: result.source ?? "static", count: list.length },
      }));
      setNote(target.id, {
        tone: "info",
        text: `拉到 ${list.length} 个模型，来源：${result.source ?? "static"}`,
      });
    });

  const visibleModels = (target: MediaServiceProvider) => {
    const needle = modelQuery.trim().toLowerCase();
    return target.models.filter((model) => {
      if (kindFilter !== "all" && model.kind !== kindFilter) return false;
      return !needle || model.id.toLowerCase().includes(needle);
    });
  };

  if (loading) {
    return (
      <div className="chat-settings-loading">
        <span className="spinner" />
        加载模型服务…
      </div>
    );
  }

  return (
    <div className="studio-media-page">
      <div className="studio-media-toolbar">
        <div className="chat-settings-tabs">
          <button
            type="button"
            className={`chat-settings-tab${mode === "language" ? " active" : ""}`}
            onClick={() => switchMode("language")}
          >
            语言模型
          </button>
          <button
            type="button"
            className={`chat-settings-tab${mode === "media" ? " active" : ""}`}
            onClick={() => switchMode("media")}
          >
            媒体模型
          </button>
        </div>
        <span className="spacer" />
        <span className="chat-settings-hint">
          {mode === "language"
            ? "语言账户与 key 在面板「账户」里管理；这里只读展示。"
            : "媒体 key 统一存在面板，Studio 启动时继承；生图 / 生视频仍由实例执行。"}
        </span>
        {mode === "language" && (
          <a className="btn btn-text" href="/accounts" target="_blank" rel="noreferrer">
            管理面板账户
          </a>
        )}
        <button className="btn btn-text" disabled={busy.reload} onClick={() => void run("reload", load)}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>

      {loadError && <div className="chat-probe bad"><div><ErrorIcon size={14} /><span>{loadError}</span></div></div>}

      <div className="chat-providers">
        <aside className="chat-provider-list">
          {mode === "media" && !selected?.demo && (
            <button
              className="chat-provider-add ripple-host"
              type="button"
              disabled={!selected}
              onClick={() => document.getElementById("studio-media-key-input")?.focus()}
            >
              <AddIcon size={16} />
              添加密钥
            </button>
          )}
          <label className="chat-search">
            <SearchIcon size={14} />
            <input
              value={query}
              placeholder="搜索服务"
              onChange={(event) => setQuery(event.target.value)}
            />
          </label>
          <div className="chat-provider-items">
            {visibleGroups.map((group) => {
              const ok = configured(group) || group.demo;
              return (
                <button
                  key={group.id}
                  type="button"
                  className={`chat-provider-item${group.id === selectedId ? " selected" : ""}`}
                  onClick={() => pickGroup(group.id)}
                >
                  <span className="chat-provider-avatar">{providerLetter(group.label)}</span>
                  <span className="chat-provider-text">
                    <span className="chat-provider-name">
                      {group.label}
                      {group.demo && <span className="studio-media-demo">演示</span>}
                    </span>
                    <span className="chat-provider-sub">
                      {capabilityLabels(group, mode).join(" · ") || "无模型"} · {modelCount(group, mode)} 个模型
                    </span>
                  </span>
                  <span
                    className={`chat-provider-dot${ok ? " ok" : " warn"}`}
                    title={ok ? "已配置" : "还没有 key"}
                  />
                </button>
              );
            })}
            {visibleGroups.length === 0 && (
              <div className="chat-provider-empty">
                {mode === "language" ? "还没有语言模型服务。" : "还没有媒体模型服务。"}
              </div>
            )}
          </div>
        </aside>

        <section className="chat-provider-detail">
          {!selected ? (
            <div className="chat-provider-detail-empty">
              <span className="chat-provider-empty-icon">🔌</span>
              <h2>{mode === "language" ? "还没有语言模型服务" : "还没有媒体模型服务"}</h2>
              <p>
                {mode === "language"
                  ? "到面板「账户」里添加一个模型服务，Studio 会在启动时继承。"
                  : "在左栏选择一个供应商，填好 API Key 后即可在生成里使用。"}
              </p>
            </div>
          ) : mode === "language" ? (
            <LanguageDetail
              group={selected}
              accounts={llmAccounts}
              account={account}
              onPickAccount={setActiveLlmId}
            />
          ) : (
            <MediaDetail
              group={selected}
              providers={mediaProviders}
              provider={provider}
              onPickProvider={setActiveMediaId}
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
    </div>
  );
}

function LanguageDetail({
  group, accounts, account, onPickAccount,
}: {
  group: MediaServiceGroup;
  accounts: MediaServiceAccount[];
  account: MediaServiceAccount | null;
  onPickAccount: (id: string) => void;
}) {
  if (!account) return <div className="chat-provider-empty">这个服务还没有可用账户。</div>;

  return (
    <>
      <header className="chat-provider-head">
        <span className="chat-provider-avatar large">{providerLetter(group.label)}</span>
        <div className="chat-provider-head-text">
          <h2>{group.label}</h2>
          <p>{capabilityLabels(group, "language").join(" · ")} · 只读（账户由面板持有）</p>
        </div>
        <span className="spacer" />
        <a className="btn btn-text" href="/accounts" target="_blank" rel="noreferrer">
          管理面板账户
        </a>
      </header>

      {accounts.length > 1 && (
        <div className="chat-settings-tabs">
          {accounts.map((item) => (
            <button
              key={item.id}
              type="button"
              className={`chat-settings-tab${item.id === account.id ? " active" : ""}`}
              onClick={() => onPickAccount(item.id)}
            >
              {item.label}
            </button>
          ))}
        </div>
      )}

      <div className="chat-settings-card">
        <div className="chat-settings-card-title">连接</div>
        <div className="chat-settings-form-grid">
          <label className="form-row">
            <span className="form-label">显示名称</span>
            <input className="input" value={account.label} readOnly />
          </label>
          <label className="form-row">
            <span className="form-label">API 密钥</span>
            <input className="input" value={account.maskedKey ?? ""} readOnly placeholder="未保存" />
          </label>
          <label className="form-row">
            <span className="form-label">API 地址</span>
            <input className="input" value={account.baseUrl ?? ""} readOnly placeholder="默认端点" />
          </label>
          <label className="form-row">
            <span className="form-label">默认模型</span>
            <input className="input" value={account.model ?? ""} readOnly placeholder="未指定" />
          </label>
        </div>
        <div className="chat-settings-hint">
          语言模型的账户与 key 统一在面板「账户」页管理；Studio 启动时继承，这里只读。
        </div>
      </div>

      <div className="chat-settings-card chat-model-card">
        <div className="chat-model-head">
          <div className="chat-settings-card-title">
            模型 <span className="chat-count">{(account.models ?? []).length}</span>
          </div>
          <span className="spacer" />
        </div>
        <div className="chat-model-list">
          {(account.models ?? []).length === 0 ? (
            <div className="chat-provider-empty">这个账户还没有模型列表。</div>
          ) : (account.models ?? []).map((model) => (
            <div className="chat-model-row" key={model.id}>
              <span className="chat-model-id" title={model.id}>{model.id}</span>
              <span className="chat-model-caps"><ModelCaps caps={model.capabilities} /></span>
              <span className={`chat-cap-source ${model.capabilities.source}`}>
                {capabilitySourceLabel(model.capabilities.source)}
              </span>
              <span className="chat-model-context">
                {Math.round(model.capabilities.maxContext / 1000)}K / {Math.round(model.capabilities.maxOutput / 1000)}K
              </span>
            </div>
          ))}
        </div>
        <div className="chat-settings-hint">
          能力徽标与面板聊天页同源：内置识别 / 模型目录 / 识图实测 / 手动覆盖。
        </div>
      </div>
    </>
  );
}

interface MediaDetailProps {
  group: MediaServiceGroup;
  providers: MediaServiceProvider[];
  provider: MediaServiceProvider | null;
  onPickProvider: (id: string) => void;
  drafts: Record<string, Draft>;
  busy: Record<string, boolean>;
  notes: Record<string, Feedback>;
  pulled: Record<string, { source: string; count: number }>;
  modelQuery: string;
  kindFilter: KindFilter;
  onModelQuery: (value: string) => void;
  onKindFilter: (value: KindFilter) => void;
  onDraft: (providerId: string, patch: Partial<Draft>) => void;
  onSave: (provider: MediaServiceProvider) => void;
  onDelete: (provider: MediaServiceProvider, key: MediaServiceKey) => void;
  onTest: (provider: MediaServiceProvider) => void;
  onPull: (provider: MediaServiceProvider) => void;
  visibleModels: (provider: MediaServiceProvider) => MediaServiceModel[];
}

function MediaDetail(props: MediaDetailProps) {
  const { group, provider } = props;
  if (!provider) return <div className="chat-provider-empty">这个服务还没有媒体供应商。</div>;

  const draft = props.drafts[provider.id] ?? EMPTY_DRAFT;
  const note = props.notes[provider.id];
  const pulled = props.pulled[provider.id];
  const usedKey = provider.keys[0];
  const rows = props.visibleModels(provider);
  const kinds = new Set(provider.models.map((model) => model.kind));

  return (
    <>
      <header className="chat-provider-head">
        <span className="chat-provider-avatar large">{providerLetter(group.label)}</span>
        <div className="chat-provider-head-text">
          <h2>{group.label}</h2>
          <p>
            {capabilityLabels(group, "media").join(" · ")}
            {group.demo ? " · 没有真实服务时的演示供应商" : " · 图片 / 视频生成"}
          </p>
        </div>
        <span className="spacer" />
        <span className={`studio-chip${provider.configured ? " is-on" : ""}`}>
          {provider.configured ? "已配置" : "未配置"}
        </span>
      </header>

      {props.providers.length > 1 && (
        <div className="chat-settings-tabs">
          {props.providers.map((item) => (
            <button
              key={item.id}
              type="button"
              className={`chat-settings-tab${item.id === provider.id ? " active" : ""}`}
              onClick={() => props.onPickProvider(item.id)}
            >
              {item.label}
            </button>
          ))}
        </div>
      )}

      <div className="chat-settings-card">
        <div className="chat-settings-card-title">连接</div>

        {provider.keys.length > 0 && (
          <div className="studio-media-keys">
            {provider.keys.map((key, index) => (
              <span className="chat-quick-chip studio-media-key" key={key.id}>
                {index === 0 && <span className="studio-media-key-used">使用中</span>}
                <span>{key.keyTail ? `…${key.keyTail}` : "…"}</span>
                <span className="studio-media-key-source">
                  {key.source === "account" ? "面板账户" : key.label || "用户密钥"}
                </span>
                {key.baseUrl && <span className="studio-media-key-host">{hostOf(key.baseUrl)}</span>}
                {key.removable !== false && (
                  <button
                    type="button"
                    className="studio-media-key-del"
                    title="删除该密钥"
                    disabled={props.busy[`delete:${key.id}`]}
                    onClick={() => props.onDelete(provider, key)}
                  >
                    <DeleteIcon size={11} />
                  </button>
                )}
              </span>
            ))}
          </div>
        )}

        {!group.demo ? (
          <>
            <div className="chat-settings-form-grid">
              <label className="form-row">
                <span className="form-label">API 密钥</span>
                <input
                  id="studio-media-key-input"
                  className="input"
                  type="password"
                  autoComplete="new-password"
                  placeholder={usedKey ? `已保存 …${usedKey.keyTail}` : "sk-…"}
                  value={draft.key}
                  onChange={(event) => props.onDraft(provider.id, { key: event.target.value })}
                />
              </label>
              <label className="form-row">
                <span className="form-label">Base URL（留空用供应商默认）</span>
                <input
                  className="input"
                  placeholder={usedKey?.baseUrl ?? "https://…"}
                  value={draft.baseUrl}
                  onChange={(event) => props.onDraft(provider.id, { baseUrl: event.target.value })}
                />
              </label>
            </div>
            <div className="chat-provider-actions">
              <button
                className="btn btn-raised"
                disabled={props.busy[`save:${provider.id}`]}
                onClick={() => props.onSave(provider)}
              >
                保存
              </button>
              <button
                className="btn btn-outline"
                disabled={props.busy[`test:${provider.id}`]}
                onClick={() => props.onTest(provider)}
              >
                测试连接
              </button>
              <button
                className="btn btn-outline"
                disabled={props.busy[`pull:${provider.id}`]}
                onClick={() => props.onPull(provider)}
                title="向供应商要实时模型目录；失败时回退静态清单"
              >
                <RefreshIcon size={14} /> 拉取模型
              </button>
            </div>
          </>
        ) : (
          <div className="chat-settings-hint">
            内置演示不需要 key；配置真实媒体服务后它会自动隐藏。
          </div>
        )}

        {note && (
          <div className={`chat-probe ${note.tone === "error" ? "bad" : "good"}`}>
            <div>
              {note.tone === "error" ? <ErrorIcon size={14} /> : <CheckCircleIcon size={14} />}
              <span>{note.text}</span>
            </div>
          </div>
        )}
      </div>

      <div className="chat-settings-card chat-model-card">
        <div className="chat-model-head">
          <div className="chat-settings-card-title">
            模型 <span className="chat-count">{provider.models.length}</span>
          </div>
          <span className="spacer" />
          <label className="chat-search compact">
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
                    className={`chat-quick-chip studio-media-kind${props.kindFilter === kind ? " active" : ""}`}
                    onClick={() => props.onKindFilter(kind)}
                  >
                    {kind === "all" ? "全部" : kindLabel(kind)}
                  </button>
                ))}
            </div>
          )}
        </div>

        <div className="chat-model-list">
          {rows.length === 0 ? (
            <div className="chat-provider-empty">没有匹配的模型。</div>
          ) : rows.map((model) => (
            <div className="chat-model-row" key={model.id}>
              <span className="chat-model-id" title={model.id}>{model.id}</span>
              <span className="chat-model-caps">
                <span className={`chat-cap-badge ${model.kind}`}>{kindLabel(model.kind)}</span>
              </span>
              <span className="chat-cap-source">{model.source === "cloud" ? "实时" : "静态"}</span>
              <span className="chat-model-context">{priceLabel(model)}</span>
              <span className="chat-model-context">{model.version ? `v${model.version}` : ""}</span>
            </div>
          ))}
        </div>

        <div className="chat-settings-hint">
          {pulled
            ? `最近一次拉取：${pulled.source} · ${pulled.count} 个模型。`
            : "模型目录来自面板内置清单；「拉取模型」会问供应商实时目录，失败时回退静态清单。"}
        </div>
      </div>
    </>
  );
}
