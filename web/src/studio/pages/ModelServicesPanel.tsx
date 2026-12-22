// 统一的模型管理：厂商 → 独立来源（语言账户 / 媒体供应商），不再把同厂商的
// 按量、订阅与媒体 key 混成一锅。每个来源独立绑定账户/密钥/测试；模型列表按
// 「大语言模型」与「生图 / 视频」分流，并可按来源与细分类型筛选。

import { useCallback, useEffect, useMemo, useState } from "react";
import { api as panelApi } from "../../api";
import type {
  ChatModelCapabilities, MediaServiceAccount, MediaServiceGroup,
  MediaServiceKey, MediaServiceModel, MediaServiceProvider,
} from "../../types";
import {
  AddIcon, CheckCircleIcon, DeleteIcon, ErrorIcon, PowerIcon, RefreshIcon, SearchIcon,
} from "../../components/icons";
import { ModelCaps, capabilitySourceLabel } from "../../pages/chat/ModelCaps";
import type { StudioApi } from "../studioApi";

type MediaKind = "image" | "video" | "audio" | "text" | "unknown";
type CategoryFilter = "all" | "llm" | "media";
type KindFilter = "all" | "language" | MediaKind;

interface Draft {
  key: string;
  baseUrl: string;
}

interface Feedback {
  tone: "ok" | "error" | "info";
  text: string;
}

interface SourceItem {
  id: string;
  vendorId: string;
  vendorLabel: string;
  kind: "llm" | "media";
  title: string;
  tag: string;
  configured: boolean;
  modelCount: number;
  account?: MediaServiceAccount;
  provider?: MediaServiceProvider;
}

interface ModelRow {
  sourceId: string;
  sourceLabel: string;
  category: "llm" | "media";
  kind: "language" | MediaKind;
  key: string;
  id: string;
  caps?: ChatModelCapabilities;
  model?: MediaServiceModel;
}

const EMPTY_DRAFT: Draft = { key: "", baseUrl: "" };

const KIND_LABEL: Record<string, string> = {
  language: "语言", image: "图片", video: "视频", audio: "语音", text: "文本", unknown: "未知",
};

const UNIT_LABEL: Record<string, string> = {
  image: "张", second: "秒",
};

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

function mediaKind(kind: string): MediaKind {
  return kind === "image" || kind === "video" || kind === "audio" || kind === "text"
    ? kind : "unknown";
}

function accountTag(account: MediaServiceAccount): string {
  const text = `${account.vendor} ${account.baseUrl ?? ""} ${account.label}`.toLowerCase();
  if (text.includes("token-plan") || text.includes("coding-plan") || text.includes("coding_plan")) return "订阅";
  if (text.includes("dashscope") || text.includes("aliyun")) return "按量";
  return "语言账户";
}

function sourcesOf(group: MediaServiceGroup): SourceItem[] {
  const out: SourceItem[] = [];
  for (const account of group.llm) {
    out.push({
      id: `llm:${account.id}`,
      vendorId: group.id,
      vendorLabel: group.label,
      kind: "llm",
      title: account.label,
      tag: accountTag(account),
      configured: Boolean(account.maskedKey),
      modelCount: account.models?.length ?? 0,
      account,
    });
  }
  for (const provider of group.media) {
    out.push({
      id: `media:${provider.id}`,
      vendorId: group.id,
      vendorLabel: group.label,
      kind: "media",
      title: provider.label,
      tag: provider.id === "wan" ? "独立密钥" : "媒体",
      configured: provider.configured,
      modelCount: provider.models.length,
      provider,
    });
  }
  return out;
}

function rowsOf(sources: SourceItem[]): ModelRow[] {
  const rows: ModelRow[] = [];
  for (const source of sources) {
    if (source.kind === "llm" && source.account) {
      for (const model of source.account.models ?? []) {
        rows.push({
          sourceId: source.id,
          sourceLabel: source.title,
          category: "llm",
          kind: "language",
          key: `${source.id}:${model.id}`,
          id: model.id,
          caps: model.capabilities,
        });
      }
    } else if (source.kind === "media" && source.provider) {
      for (const model of source.provider.models) {
        rows.push({
          sourceId: source.id,
          sourceLabel: source.title,
          category: "media",
          kind: mediaKind(model.kind),
          key: `${source.id}:${model.id}`,
          id: model.id,
          model,
        });
      }
    }
  }
  return rows;
}

export default function ModelServicesPanel({ api }: { api: StudioApi }) {
  const [groups, setGroups] = useState<MediaServiceGroup[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [selectedVendorId, setSelectedVendorId] = useState<string | null>(null);
  const [selectedSourceId, setSelectedSourceId] = useState<string>("all");
  const [modelQuery, setModelQuery] = useState("");
  const [categoryFilter, setCategoryFilter] = useState<CategoryFilter>("all");
  const [kindFilter, setKindFilter] = useState<KindFilter>("all");
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [bindDrafts, setBindDrafts] = useState<Record<string, string>>({});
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

  const sourcesByVendor = useMemo(() => {
    const map = new Map<string, SourceItem[]>();
    for (const group of groups) {
      const sources = sourcesOf(group);
      if (sources.length > 0) map.set(group.id, sources);
    }
    return map;
  }, [groups]);

  const visibleGroups = useMemo(() => {
    const needle = query.trim().toLowerCase();
    return groups.filter((group) => {
      const sources = sourcesByVendor.get(group.id) ?? [];
      if (sources.length === 0) return false;
      if (!needle) return true;
      return group.label.toLowerCase().includes(needle)
        || group.id.toLowerCase().includes(needle)
        || sources.some((source) => source.title.toLowerCase().includes(needle))
        || rowsOf(sources).some((row) => row.id.toLowerCase().includes(needle));
    });
  }, [groups, query, sourcesByVendor]);

  useEffect(() => {
    if (visibleGroups.length === 0) {
      if (selectedVendorId !== null) setSelectedVendorId(null);
      return;
    }
    if (!selectedVendorId || !visibleGroups.some((group) => group.id === selectedVendorId)) {
      setSelectedVendorId(visibleGroups[0].id);
      setSelectedSourceId("all");
    }
  }, [visibleGroups, selectedVendorId]);

  const selectedGroup = visibleGroups.find((group) => group.id === selectedVendorId) ?? null;
  const vendorSources = selectedGroup ? (sourcesByVendor.get(selectedGroup.id) ?? []) : [];
  const activeSource = selectedSourceId === "all"
    ? null
    : vendorSources.find((source) => source.id === selectedSourceId) ?? null;
  const visibleSources = activeSource ? [activeSource] : vendorSources;
  const allRows = useMemo(() => rowsOf(vendorSources), [vendorSources]);
  const sourceRows = useMemo(
    () => (activeSource ? allRows.filter((row) => row.sourceId === activeSource.id) : allRows),
    [allRows, activeSource],
  );

  useEffect(() => {
    setCategoryFilter("all");
    setKindFilter("all");
    setModelQuery("");
  }, [selectedVendorId, selectedSourceId]);

  const llmCount = sourceRows.filter((row) => row.category === "llm").length;
  const mediaCount = sourceRows.length - llmCount;

  const kindCounts = useMemo(() => {
    const counts = new Map<MediaKind | "language", number>();
    for (const row of sourceRows) {
      if (categoryFilter === "llm" && row.category !== "llm") continue;
      if (categoryFilter === "media" && row.category !== "media") continue;
      counts.set(row.kind, (counts.get(row.kind) ?? 0) + 1);
    }
    return counts;
  }, [sourceRows, categoryFilter]);

  const visibleRows = useMemo(() => {
    const needle = modelQuery.trim().toLowerCase();
    return sourceRows.filter((row) => {
      if (categoryFilter === "llm" && row.category !== "llm") return false;
      if (categoryFilter === "media" && row.category !== "media") return false;
      if (kindFilter !== "all" && row.kind !== kindFilter) return false;
      if (!needle) return true;
      return row.id.toLowerCase().includes(needle)
        || row.sourceLabel.toLowerCase().includes(needle);
    });
  }, [sourceRows, categoryFilter, kindFilter, modelQuery]);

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
    run(`media:save:${target.id}`, async () => {
      const draft = drafts[target.id] ?? EMPTY_DRAFT;
      if (!draft.key.trim()) {
        setNote(`media:${target.id}`, { tone: "error", text: "先填 API Key" });
        return;
      }
      await panelApi.addMediaKey(target.id, {
        key: draft.key.trim(),
        baseUrl: draft.baseUrl.trim() || null,
      });
      setDraft(target.id, EMPTY_DRAFT);
      await load();
      setNote(`media:${target.id}`, { tone: "ok", text: "已保存独立密钥到面板（只回显尾号）" });
    });

  const deleteKey = (target: MediaServiceProvider, key: MediaServiceKey) =>
    run(`media:delete:${key.id}`, async () => {
      await panelApi.deleteMediaKey(target.id, key.id);
      await load();
      setNote(`media:${target.id}`, { tone: "info", text: "已删除该密钥" });
    });

  const saveBinding = (target: MediaServiceProvider) =>
    run(`media:bind:${target.id}`, async () => {
      const accountKey = bindDrafts[target.id] ?? target.boundAccountId ?? "";
      await panelApi.setMediaProviderBinding(target.id, accountKey || null);
      await load();
      setNote(`media:${target.id}`, {
        tone: "ok",
        text: accountKey ? "已绑定来源账户（优先于自动匹配）" : "已恢复自动匹配来源账户",
      });
    });

  const testProvider = (target: MediaServiceProvider) =>
    run(`media:test:${target.id}`, async () => {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; hint?: string; error?: string }>(
        "providers/test",
        { provider: target.id },
      );
      const ok = result.ok !== false;
      setNote(`media:${target.id}`, {
        tone: ok ? "ok" : "error",
        text: ok
          ? `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${result.hint ? ` · ${result.hint}` : ""}`
          : result.hint || result.error || "连接失败",
      });
    });

  const pullModels = (target: MediaServiceProvider) =>
    run(`media:pull:${target.id}`, async () => {
      const result = await api.get<{ source?: string; models?: { id: string; kind?: string }[] }>(
        `providers/${target.id}/models`,
      );
      const list = result.models ?? [];
      setPulled((current) => ({
        ...current,
        [target.id]: { source: result.source ?? "static", count: list.length },
      }));
      setNote(`media:${target.id}`, {
        tone: "info",
        text: `拉到 ${list.length} 个模型，来源：${result.source ?? "static"}`,
      });
    });

  const testAccount = (account: MediaServiceAccount) =>
    run(`llm:test:${account.id}`, async () => {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; reply?: string }>(
        "llm/services/test",
        { id: `panel:${account.id}` },
      );
      setNote(`llm:${account.id}`, {
        tone: "ok",
        text: `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${
          result.reply ? ` · 回复「${result.reply.slice(0, 8)}」` : ""}`,
      });
    });

  const pickVendor = (id: string) => {
    setSelectedVendorId(id);
    setSelectedSourceId("all");
  };

  const renderLlmCard = (account: MediaServiceAccount) => (
    <div className="studio-service-connection" key={account.id}>
      <span className="studio-service-connection-main">
        <span className="chat-provider-name">{account.label}</span>
        <span className="chat-provider-sub">
          {account.baseUrl || "默认端点"} · 默认模型 {account.model || "未指定"}
        </span>
      </span>
      <span className="studio-key-tail">{account.maskedKey || "—"}</span>
      <span className="studio-chip">面板账户</span>
      <span className="spacer" />
      <button
        className="btn btn-text"
        disabled={busy[`llm:test:${account.id}`]}
        onClick={() => void testAccount(account)}
      >
        测试
      </button>
    </div>
  );

  const renderMediaCard = (provider: MediaServiceProvider) => {
    const candidates = provider.bindableAccounts ?? [];
    const selectedBinding = bindDrafts[provider.id] ?? provider.boundAccountId ?? "";
    return (
      <div className="studio-service-source-card" key={provider.id}>
        <div className="studio-service-connection">
          <span className="studio-service-connection-main">
            <span className="chat-provider-name">{provider.label}</span>
            <span className={`chat-provider-sub${provider.configured ? "" : " is-warn"}`}>
              {provider.configured
                ? provider.keys.some((k) => k.source === "panel")
                  ? "已配置独立密钥"
                  : `继承自 ${provider.boundAccountLabel ?? "面板账户"}`
                : "未配置"}
            </span>
          </span>
          <span className={`chat-provider-dot${provider.configured ? " ok" : " warn"}`} />
          <span className="spacer" />
          <button
            className="btn btn-text"
            disabled={busy[`media:test:${provider.id}`]}
            onClick={() => void testProvider(provider)}
          >
            测试
          </button>
          <button
            className="btn btn-text"
            disabled={busy[`media:pull:${provider.id}`]}
            onClick={() => void pullModels(provider)}
            title="向供应商要实时模型目录；失败时回退静态清单"
          >
            拉取模型
          </button>
        </div>

        {provider.keys.length > 0 && (
          <div className="studio-service-keys" style={{ margin: "4px 0 8px" }}>
            {provider.keys.map((key, index) => (
              <span className="chat-quick-chip studio-service-key" key={key.id}>
                {index === 0 && (
                  <span className="studio-service-key-used">使用中</span>
                )}
                <span>{key.keyTail ? `…${key.keyTail}` : "…"}</span>
                <span className="studio-service-key-source">
                  {key.source === "account" ? `继承 · ${key.label}` : key.label || "独立密钥"}
                </span>
                {key.baseUrl && (
                  <span className="studio-service-key-host">{hostOf(key.baseUrl)}</span>
                )}
                {key.removable !== false && (
                  <button
                    type="button"
                    className="studio-service-key-del"
                    title="删除该独立密钥"
                    disabled={busy[`media:delete:${key.id}`]}
                    onClick={() => void deleteKey(provider, key)}
                  >
                    <DeleteIcon size={11} />
                  </button>
                )}
              </span>
            ))}
          </div>
        )}

        {provider.id !== "comfyui" && provider.id !== "placeholder" && (
          <div className="studio-service-bind">
            <label className="form-row" style={{ flex: 1, minWidth: 220 }}>
              <span className="form-label">来源账户（从面板账户继承 key，不填独立密钥时使用）</span>
              <select
                className="input"
                value={selectedBinding}
                disabled={candidates.length === 0 || busy[`media:bind:${provider.id}`]}
                onChange={(event) =>
                  setBindDrafts((current) => ({ ...current, [provider.id]: event.target.value }))}
              >
                <option value="">自动匹配{candidates[0] ? `（${candidates[0].label}）` : "（无可用账户）"}</option>
                {candidates.map((account) => (
                  <option key={account.id} value={account.id}>
                    {account.label} · {account.vendor} ({account.maskedKey || "…"})
                  </option>
                ))}
              </select>
            </label>
            <button
              className="btn btn-outline"
              style={{ alignSelf: "flex-end" }}
              disabled={busy[`media:bind:${provider.id}`]}
              onClick={() => void saveBinding(provider)}
            >
              保存绑定
            </button>
          </div>
        )}

        {!selectedGroup?.demo && provider.id !== "comfyui" && (
          <div className="studio-service-addkey">
            <div className="chat-settings-form-grid">
              <label className="form-row">
                <span className="form-label">
                  独立 API 密钥（{provider.label}）
                </span>
                <input
                  id={provider.id === "wan" ? "studio-service-key-input" : undefined}
                  className="input"
                  type="password"
                  autoComplete="new-password"
                  placeholder={provider.id === "wan"
                    ? "wan-sk-…（万相独立 AccessKey）"
                    : provider.keys[0] ? `已保存 …${provider.keys[0].keyTail}` : "sk-…"}
                  value={drafts[provider.id]?.key ?? ""}
                  onChange={(event) => setDraft(provider.id, { key: event.target.value })}
                />
              </label>
              <label className="form-row">
                <span className="form-label">Base URL（留空用该源默认端点）</span>
                <input
                  className="input"
                  placeholder={provider.keys[0]?.baseUrl ?? "https://…"}
                  value={drafts[provider.id]?.baseUrl ?? ""}
                  onChange={(event) => setDraft(provider.id, { baseUrl: event.target.value })}
                />
              </label>
            </div>
            <div className="chat-provider-actions">
              <button
                className="btn btn-raised"
                disabled={busy[`media:save:${provider.id}`]}
                onClick={() => void saveKey(provider)}
              >
                保存独立密钥
              </button>
            </div>
          </div>
        )}
      </div>
    );
  };

  if (loading) {
    return (
      <div className="chat-settings-loading">
        <span className="spinner" />
        加载模型服务…
      </div>
    );
  }

  const llmSources = visibleSources.filter((source) => source.kind === "llm");
  const mediaSources = visibleSources.filter((source) => source.kind === "media");

  return (
    <div className="studio-model-services">
      <div className="studio-service-toolbar">
        <span className="chat-settings-hint">
          按「厂商 → 独立来源」管理：语言账户（订阅 / 按量）与每个媒体供应商各自绑定 key，
          万相（wan-sk）独立不互通；模型按「大语言模型」与「生图 / 视频」分流。
        </span>
        <span className="spacer" />
        <a className="btn btn-text" href="/accounts" target="_blank" rel="noreferrer">
          管理面板账户
        </a>
        <button className="btn btn-text" disabled={busy.reload} onClick={() => void run("reload", load)}>
          <RefreshIcon size={14} /> 刷新
        </button>
      </div>

      {loadError && <div className="chat-probe bad"><div><ErrorIcon size={14} /><span>{loadError}</span></div></div>}

      <div className="chat-providers">
        <aside className="chat-provider-list">
          <button
            className="chat-provider-add ripple-host"
            type="button"
            onClick={() => document.getElementById("studio-service-key-input")?.focus()}
          >
            <AddIcon size={16} />
            添加独立密钥
          </button>
          <label className="chat-search">
            <SearchIcon size={14} />
            <input
              value={query}
              placeholder="搜索厂商、来源或模型"
              onChange={(event) => setQuery(event.target.value)}
            />
          </label>
          <div className="chat-provider-items">
            {visibleGroups.map((group) => {
              const sources = sourcesByVendor.get(group.id) ?? [];
              const expanded = group.id === selectedVendorId;
              return (
                <div key={group.id} className="studio-vendor-block">
                  <button
                    type="button"
                    className={`chat-provider-item${expanded && selectedSourceId === "all" ? " selected" : ""}`}
                    onClick={() => pickVendor(group.id)}
                  >
                    <span className="chat-provider-avatar">{providerLetter(group.label)}</span>
                    <span className="chat-provider-text">
                      <span className="chat-provider-name">
                        {group.label}
                        {group.demo && <span className="studio-media-demo">演示</span>}
                      </span>
                      <span className="chat-provider-sub">
                        {sources.length} 个来源 · {rowsOf(sources).length} 个模型
                      </span>
                    </span>
                    <span
                      className={`chat-provider-dot${sources.some((s) => s.configured) ? " ok" : " warn"}`}
                      title={sources.some((s) => s.configured) ? "已配置来源" : "还没有可用来源"}
                    />
                  </button>
                  {expanded && (
                    <div className="studio-source-tree">
                      {sources.map((source) => (
                        <button
                          key={source.id}
                          type="button"
                          className={`studio-source-item${source.id === selectedSourceId ? " selected" : ""}`}
                          onClick={() => {
                            setSelectedVendorId(group.id);
                            setSelectedSourceId(source.id);
                          }}
                          title={source.title}
                        >
                          <span className={`studio-source-kind-dot ${source.kind}`} />
                          <span className="studio-source-item-text">
                            <span className="studio-source-item-name">{source.title}</span>
                            <span className="studio-source-item-sub">
                              {source.tag} · {source.modelCount} 模型
                            </span>
                          </span>
                          <span className={`chat-provider-dot${source.configured ? " ok" : " warn"}`} />
                        </button>
                      ))}
                    </div>
                  )}
                </div>
              );
            })}
            {visibleGroups.length === 0 && (
              <div className="chat-provider-empty">还没有模型服务。</div>
            )}
          </div>
        </aside>

        <section className="chat-provider-detail">
          {!selectedGroup ? (
            <div className="chat-provider-detail-empty">
              <span className="chat-provider-empty-icon"><PowerIcon size={30} /></span>
              <h2>还没有模型服务</h2>
              <p>到面板「账户」里添加语言模型，或在媒体来源里填独立 key。</p>
            </div>
          ) : (
            <>
              <header className="chat-provider-head">
                <span className="chat-provider-avatar large">{providerLetter(selectedGroup.label)}</span>
                <div className="chat-provider-head-text">
                  <h2>{selectedGroup.label}</h2>
                  <p>
                    {activeSource
                      ? `当前来源：${activeSource.title}（${activeSource.tag}）`
                      : `${vendorSources.length} 个独立来源 · ${allRows.length} 个模型`}
                  </p>
                </div>
                <span className="spacer" />
                {activeSource && (
                  <button className="btn btn-text" onClick={() => setSelectedSourceId("all")}>
                    查看全部来源
                  </button>
                )}
              </header>

              <div className="studio-source-switcher">
                <button
                  type="button"
                  className={`chat-quick-chip${selectedSourceId === "all" ? " active" : ""}`}
                  onClick={() => setSelectedSourceId("all")}
                >
                  全部来源 ({vendorSources.length})
                </button>
                {vendorSources.map((source) => (
                  <button
                    key={source.id}
                    type="button"
                    className={`chat-quick-chip${source.id === selectedSourceId ? " active" : ""}`}
                    onClick={() => setSelectedSourceId(source.id)}
                    title={source.title}
                  >
                    {source.kind === "llm" ? "语言" : "媒体"} · {source.title}
                  </button>
                ))}
              </div>

              {llmSources.length > 0 && (
                <div className="chat-settings-card">
                  <div className="chat-settings-card-title">
                    大语言模型来源 <span className="chat-count">{llmSources.length}</span>
                  </div>
                  {llmSources.map((source) => source.account && renderLlmCard(source.account))}
                </div>
              )}

              {mediaSources.length > 0 && (
                <div className="chat-settings-card">
                  <div className="chat-settings-card-title">
                    生图 / 视频 / 语音媒体来源 <span className="chat-count">{mediaSources.length}</span>
                  </div>
                  <div className="chat-settings-hint" style={{ marginBottom: 6 }}>
                    每个媒体源独立保存密钥或绑定一个面板账户；同一厂商的按量、订阅与万相（wan-sk）互不覆盖。
                  </div>
                  {mediaSources.map((source) => source.provider && renderMediaCard(source.provider))}
                </div>
              )}

              {Object.entries(notes).length > 0 && (
                <div className="chat-settings-card">
                  {Object.entries(notes)
                    .filter(([id]) => {
                      if (id.startsWith("llm:")) {
                        return visibleSources.some((s) => `llm:${s.account?.id}` === id);
                      }
                      if (id.startsWith("media:")) {
                        const rest = id.slice("media:".length);
                        const providerId = rest.includes(":") ? rest.slice(rest.indexOf(":") + 1) : rest;
                        return visibleSources.some((s) => s.provider?.id === providerId);
                      }
                      return false;
                    })
                    .map(([id, note]) => (
                      <div className={`chat-probe ${note.tone === "error" ? "bad" : "good"}`} key={id}>
                        <div>
                          {note.tone === "error" ? <ErrorIcon size={14} /> : <CheckCircleIcon size={14} />}
                          <span>{note.text}</span>
                        </div>
                      </div>
                    ))}
                </div>
              )}

              <div className="chat-settings-card chat-model-card">
                <div className="chat-model-head">
                  <div className="chat-settings-card-title">
                    模型 <span className="chat-count">{visibleRows.length}</span>
                  </div>
                  <span className="spacer" />
                  <label className="chat-search compact">
                    <SearchIcon size={13} />
                    <input
                      value={modelQuery}
                      placeholder="搜索模型或来源"
                      onChange={(event) => setModelQuery(event.target.value)}
                    />
                  </label>
                </div>

                <div className="studio-model-filterbar">
                  <div className="studio-service-kinds">
                    <button
                      type="button"
                      className={`chat-quick-chip studio-service-kind${categoryFilter === "all" ? " active" : ""}`}
                      onClick={() => { setCategoryFilter("all"); setKindFilter("all"); }}
                    >
                      全部 ({sourceRows.length})
                    </button>
                    <button
                      type="button"
                      className={`chat-quick-chip studio-service-kind${categoryFilter === "llm" ? " active" : ""}`}
                      onClick={() => { setCategoryFilter("llm"); setKindFilter("all"); }}
                    >
                      大语言模型 ({llmCount})
                    </button>
                    <button
                      type="button"
                      className={`chat-quick-chip studio-service-kind${categoryFilter === "media" ? " active" : ""}`}
                      onClick={() => { setCategoryFilter("media"); setKindFilter("all"); }}
                    >
                      生图 / 视频 ({mediaCount})
                    </button>
                  </div>
                  <div className="studio-service-kinds studio-service-subkinds">
                    {(["language", "image", "video", "audio", "text", "unknown"] as const)
                      .filter((kind) => (kindCounts.get(kind) ?? 0) > 0)
                      .map((kind) => (
                        <button
                          key={kind}
                          type="button"
                          className={`chat-quick-chip studio-service-kind${kindFilter === kind ? " active" : ""}`}
                          onClick={() => setKindFilter(kindFilter === kind ? "all" : kind)}
                        >
                          {kindLabel(kind)} ({kindCounts.get(kind)})
                        </button>
                      ))}
                  </div>
                </div>

                <div className="chat-model-list">
                  {visibleRows.length === 0 ? (
                    <div className="chat-provider-empty">当前筛选下没有模型。</div>
                  ) : visibleRows.map((row) => {
                    const meta = row.category === "llm" && row.caps
                      ? `${Math.round(row.caps.maxContext / 1000)}K / ${Math.round(row.caps.maxOutput / 1000)}K`
                      : row.model ? priceLabel(row.model) : "—";
                    return (
                      <div className="chat-model-row" key={row.key}>
                        <span className="chat-model-id" title={row.id}>{row.id}</span>
                        <span className="chat-model-caps">
                          <span className={`chat-cap-badge ${row.kind}`}>{kindLabel(row.kind)}</span>
                          {row.category === "llm" && row.caps && <ModelCaps caps={row.caps} />}
                        </span>
                        <span className="chat-cap-source" title={row.sourceLabel}>{row.sourceLabel}</span>
                        <span className="chat-model-context">{meta}</span>
                        <span className="chat-model-context">
                          {row.category === "llm" && row.caps
                            ? capabilitySourceLabel(row.caps.source)
                            : row.model?.version ? `v${row.model.version}` : ""}
                        </span>
                      </div>
                    );
                  })}
                </div>

                <div className="chat-settings-hint">
                  {pulled && Object.keys(pulled).length > 0
                    ? Object.entries(pulled)
                      .map(([id, info]) => `${vendorSources.find((s) => s.provider?.id === id)?.title ?? id}：${info.source} · ${info.count}`)
                      .join("；")
                    : "媒体模型目录来自面板内置清单；「拉取模型」会问供应商实时目录，失败时回退静态清单。"}
                </div>
              </div>
            </>
          )}
        </section>
      </div>
    </div>
  );
}
