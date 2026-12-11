// 统一的模型厂商 / 模型管理：一个厂商一个条目，连接和全部模型都在同一个详情里。
//
// 复用聊天「模型服务」的类名（chat-providers / chat-provider-list /
// chat-settings-card / chat-model-row）。语言模型来自面板账户，媒体模型来自
// 各媒体供应商；类型标签（语言 / 图片 / 视频 / 语音）只挂在模型行上，不再挂
// 在厂商名上。

import { useCallback, useEffect, useMemo, useState } from "react";
import { api as panelApi } from "../../api";
import type {
  ChatModelCapabilities, MediaServiceAccount, MediaServiceGroup,
  MediaServiceKey, MediaServiceModel, MediaServiceProvider,
} from "../../types";
import {
  AddIcon, CheckCircleIcon, DeleteIcon, ErrorIcon, RefreshIcon, SearchIcon,
} from "../../components/icons";
import { ModelCaps, capabilitySourceLabel } from "../../pages/chat/ModelCaps";
import type { StudioApi } from "../studioApi";

type MediaKind = "image" | "video" | "audio" | "text" | "unknown";
type KindFilter = "all" | "language" | MediaKind;

interface Draft {
  key: string;
  baseUrl: string;
}

interface Feedback {
  tone: "ok" | "error" | "info";
  text: string;
}

interface LanguageRow {
  type: "language";
  key: string;
  id: string;
  account: MediaServiceAccount;
  caps: ChatModelCapabilities;
}

interface MediaRow {
  type: MediaKind;
  key: string;
  id: string;
  provider: MediaServiceProvider;
  model: MediaServiceModel;
}

type ModelRow = LanguageRow | MediaRow;

const EMPTY_DRAFT: Draft = { key: "", baseUrl: "" };

const KIND_LABEL: Record<string, string> = {
  language: "语言", image: "图片", video: "视频", audio: "语音", text: "文本", unknown: "未知",
};

const KIND_ORDER: ("language" | MediaKind)[] = ["language", "image", "video", "audio", "text", "unknown"];

const UNIT_LABEL: Record<string, string> = {
  image: "张", second: "秒",
};

function modelCount(group: MediaServiceGroup): number {
  return group.llm.reduce((sum, account) => sum + (account.models?.length ?? 0), 0)
    + group.media.reduce((sum, provider) => sum + provider.models.length, 0);
}

function groupConfigured(group: MediaServiceGroup): boolean {
  return group.demo || group.media.some((provider) => provider.configured)
    || group.llm.some((account) => Boolean(account.maskedKey));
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

function mediaKind(kind: string): MediaKind {
  return kind === "image" || kind === "video" || kind === "audio" || kind === "text"
    ? kind : "unknown";
}

function rowsOf(group: MediaServiceGroup): ModelRow[] {
  const rows: ModelRow[] = [];
  for (const account of group.llm) {
    for (const model of account.models ?? []) {
      rows.push({
        type: "language",
        key: `l:${account.id}:${model.id}`,
        id: model.id,
        account,
        caps: model.capabilities,
      });
    }
  }
  for (const provider of group.media) {
    for (const model of provider.models) {
      rows.push({
        type: mediaKind(model.kind),
        key: `m:${provider.id}:${model.id}`,
        id: model.id,
        provider,
        model,
      });
    }
  }
  return rows.sort((a, b) => {
    const ka = KIND_ORDER.indexOf(a.type);
    const kb = KIND_ORDER.indexOf(b.type);
    if (ka !== kb) return ka - kb;
    return a.id.localeCompare(b.id);
  });
}

export default function ModelServicesPanel({ api }: { api: StudioApi }) {
  const [groups, setGroups] = useState<MediaServiceGroup[]>([]);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [query, setQuery] = useState("");
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [modelQuery, setModelQuery] = useState("");
  const [kindFilter, setKindFilter] = useState<KindFilter>("all");
  const [keyTargetId, setKeyTargetId] = useState<string | null>(null);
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
    const needle = query.trim().toLowerCase();
    if (!needle) return groups.filter((group) => group.llm.length > 0 || group.media.length > 0);
    return groups.filter((group) =>
      group.label.toLowerCase().includes(needle)
      || group.id.toLowerCase().includes(needle)
      || group.llm.some((account) => account.label.toLowerCase().includes(needle))
      || group.media.some((provider) => provider.label.toLowerCase().includes(needle))
      || rowsOf(group).some((row) => row.id.toLowerCase().includes(needle)));
  }, [groups, query]);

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
  const rows = selected ? rowsOf(selected) : [];
  const mediaProviders = selected?.media ?? [];
  const keyTarget = mediaProviders.find((item) => item.id === keyTargetId)
    ?? mediaProviders[0]
    ?? null;

  useEffect(() => {
    if (keyTarget && keyTarget.id !== keyTargetId) setKeyTargetId(keyTarget.id);
  }, [keyTarget, keyTargetId]);

  const pickGroup = (id: string) => {
    setSelectedId(id);
    setKeyTargetId(null);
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
      setNote(`media:${target.id}`, { tone: "ok", text: "已保存到面板（只回显尾号）" });
    });

  const deleteKey = (target: MediaServiceProvider, key: MediaServiceKey) =>
    run(`media:delete:${key.id}`, async () => {
      await panelApi.deleteMediaKey(target.id, key.id);
      await load();
      setNote(`media:${target.id}`, { tone: "info", text: "已删除该密钥" });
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

  const kinds = useMemo(() => {
    const present = new Set(rows.map((row) => row.type));
    return ["all", ...KIND_ORDER.filter((kind) => present.has(kind))] as KindFilter[];
  }, [rows]);

  const visibleRows = useMemo(() => {
    const needle = modelQuery.trim().toLowerCase();
    return rows.filter((row) => {
      if (kindFilter !== "all" && row.type !== kindFilter) return false;
      if (!needle) return true;
      const source = row.type === "language" ? row.account.label : row.provider.label;
      return row.id.toLowerCase().includes(needle)
        || source.toLowerCase().includes(needle);
    });
  }, [rows, kindFilter, modelQuery]);

  const seenKeys = new Set<string>();

  if (loading) {
    return (
      <div className="chat-settings-loading">
        <span className="spinner" />
        加载模型服务…
      </div>
    );
  }

  return (
    <div className="studio-model-services">
      <div className="studio-service-toolbar">
        <span className="chat-settings-hint">
          一个厂商一个条目：语言账户、图片 / 视频供应商的 key 和全部模型都在同一页；
          类型标签只标在模型行上。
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
            disabled={!keyTarget}
            onClick={() => document.getElementById("studio-service-key-input")?.focus()}
          >
            <AddIcon size={16} />
            添加密钥
          </button>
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
              const ok = groupConfigured(group);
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
                    <span className="chat-provider-sub">{modelCount(group)} 个模型</span>
                  </span>
                  <span
                    className={`chat-provider-dot${ok ? " ok" : " warn"}`}
                    title={ok ? "已配置" : "还没有 key"}
                  />
                </button>
              );
            })}
            {visibleGroups.length === 0 && (
              <div className="chat-provider-empty">还没有模型服务。</div>
            )}
          </div>
        </aside>

        <section className="chat-provider-detail">
          {!selected ? (
            <div className="chat-provider-detail-empty">
              <span className="chat-provider-empty-icon">🔌</span>
              <h2>还没有模型服务</h2>
              <p>到面板「账户」里添加语言模型，或在下面选择媒体供应商填 key。</p>
            </div>
          ) : (
            <>
              <header className="chat-provider-head">
                <span className="chat-provider-avatar large">{providerLetter(selected.label)}</span>
                <div className="chat-provider-head-text">
                  <h2>{selected.label}</h2>
                  <p>{rows.length} 个模型</p>
                </div>
                <span className="spacer" />
                <span className={`studio-chip${groupConfigured(selected) ? " is-on" : ""}`}>
                  {groupConfigured(selected) ? "已配置" : "未配置"}
                </span>
              </header>

              <div className="chat-settings-card">
                <div className="chat-settings-card-title">连接</div>

                {selected.llm.map((account) => (
                  <div className="studio-service-connection" key={account.id}>
                    <span className="studio-service-connection-main">
                      <span className="chat-provider-name">{account.label}</span>
                      <span className="chat-provider-sub">
                        {account.baseUrl || "默认端点"} · {account.model || "默认模型"}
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
                ))}

                {selected.media.map((provider) => (
                  <div className="studio-service-connection" key={provider.id}>
                    <span className="studio-service-connection-main">
                      <span className="chat-provider-name">{provider.label}</span>
                      <span className={`chat-provider-sub${provider.configured ? "" : " is-warn"}`}>
                        {provider.configured ? "已配置" : "未配置"}
                      </span>
                    </span>
                    <span className={`chat-provider-dot${provider.configured ? " ok" : " warn"}`} />
                    <span className="studio-service-keys">
                      {provider.keys.map((key, index) => {
                        const signature = `${key.source}:${key.keyTail}:${key.baseUrl ?? ""}`;
                        const duplicate = seenKeys.has(signature);
                        seenKeys.add(signature);
                        return (
                          <span className="chat-quick-chip studio-service-key" key={key.id}>
                            {index === 0 && !duplicate && (
                              <span className="studio-service-key-used">使用中</span>
                            )}
                            <span>{key.keyTail ? `…${key.keyTail}` : "…"}</span>
                            {duplicate ? (
                              <span className="studio-service-key-source">同一密钥</span>
                            ) : (
                              <>
                                <span className="studio-service-key-source">
                                  {key.source === "account" ? "面板账户" : key.label || "用户密钥"}
                                </span>
                                {key.baseUrl && (
                                  <span className="studio-service-key-host">{hostOf(key.baseUrl)}</span>
                                )}
                              </>
                            )}
                            {key.removable !== false && (
                              <button
                                type="button"
                                className="studio-service-key-del"
                                title="删除该密钥"
                                disabled={busy[`media:delete:${key.id}`]}
                                onClick={() => void deleteKey(provider, key)}
                              >
                                <DeleteIcon size={11} />
                              </button>
                            )}
                          </span>
                        );
                      })}
                    </span>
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
                ))}

                {mediaProviders.length > 0 && !selected.demo && (
                  <div className="studio-service-addkey">
                    {mediaProviders.length > 1 && (
                      <label className="form-row">
                        <span className="form-label">供应商</span>
                        <select
                          className="input"
                          value={keyTarget?.id ?? ""}
                          onChange={(event) => setKeyTargetId(event.target.value)}
                        >
                          {mediaProviders.map((provider) => (
                            <option key={provider.id} value={provider.id}>{provider.label}</option>
                          ))}
                        </select>
                      </label>
                    )}
                    <div className="chat-settings-form-grid">
                      <label className="form-row">
                        <span className="form-label">
                          API 密钥{keyTarget ? `（${keyTarget.label}）` : ""}
                        </span>
                        <input
                          id="studio-service-key-input"
                          className="input"
                          type="password"
                          autoComplete="new-password"
                          placeholder={keyTarget?.keys[0] ? `已保存 …${keyTarget.keys[0].keyTail}` : "sk-…"}
                          value={(keyTarget && drafts[keyTarget.id]?.key) ?? ""}
                          onChange={(event) => {
                            if (keyTarget) setDraft(keyTarget.id, { key: event.target.value });
                          }}
                        />
                      </label>
                      <label className="form-row">
                        <span className="form-label">Base URL（留空用供应商默认）</span>
                        <input
                          className="input"
                          placeholder={keyTarget?.keys[0]?.baseUrl ?? "https://…"}
                          value={(keyTarget && drafts[keyTarget.id]?.baseUrl) ?? ""}
                          onChange={(event) => {
                            if (keyTarget) setDraft(keyTarget.id, { baseUrl: event.target.value });
                          }}
                        />
                      </label>
                    </div>
                    <div className="chat-provider-actions">
                      <button
                        className="btn btn-raised"
                        disabled={!keyTarget || busy[`media:save:${keyTarget.id}`]}
                        onClick={() => keyTarget && void saveKey(keyTarget)}
                      >
                        保存
                      </button>
                    </div>
                  </div>
                )}

                {selected.demo && (
                  <div className="chat-settings-hint">
                    内置演示不需要 key；配置真实媒体服务后它会自动隐藏。
                  </div>
                )}

                {Object.entries(notes)
                  .filter(([id]) => {
                    if (id.startsWith("llm:")) {
                      const accountId = id.slice("llm:".length);
                      return selected.llm.some((account) => account.id === accountId);
                    }
                    if (id.startsWith("media:")) {
                      const providerId = id.slice("media:".length);
                      return selected.media.some((provider) => provider.id === providerId);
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

              <div className="chat-settings-card chat-model-card">
                <div className="chat-model-head">
                  <div className="chat-settings-card-title">
                    模型 <span className="chat-count">{rows.length}</span>
                  </div>
                  <span className="spacer" />
                  <label className="chat-search compact">
                    <SearchIcon size={13} />
                    <input
                      value={modelQuery}
                      placeholder="搜索模型"
                      onChange={(event) => setModelQuery(event.target.value)}
                    />
                  </label>
                  <div className="studio-service-kinds">
                    {kinds.map((kind) => (
                      <button
                        key={kind}
                        type="button"
                        className={`chat-quick-chip studio-service-kind${kindFilter === kind ? " active" : ""}`}
                        onClick={() => setKindFilter(kind)}
                      >
                        {kind === "all" ? "全部" : kindLabel(kind)}
                      </button>
                    ))}
                  </div>
                </div>

                <div className="chat-model-list">
                  {visibleRows.length === 0 ? (
                    <div className="chat-provider-empty">没有匹配的模型。</div>
                  ) : visibleRows.map((row) => {
                    const source = row.type === "language" ? row.account.label : row.provider.label;
                    const meta = row.type === "language"
                      ? `${Math.round(row.caps.maxContext / 1000)}K / ${Math.round(row.caps.maxOutput / 1000)}K`
                      : priceLabel(row.model);
                    return (
                      <div className="chat-model-row" key={row.key}>
                        <span className="chat-model-id" title={row.id}>{row.id}</span>
                        <span className="chat-model-caps">
                          <span className={`chat-cap-badge ${row.type}`}>{kindLabel(row.type)}</span>
                          {row.type === "language" && <ModelCaps caps={row.caps} />}
                        </span>
                        <span className={`chat-cap-source ${row.type === "language" ? row.caps.source : ""}`}>
                          {row.type === "language" ? capabilitySourceLabel(row.caps.source) : source}
                        </span>
                        <span className="chat-model-context">{meta}</span>
                        <span className="chat-model-context">
                          {row.type === "language" ? "" : (row.model.version ? `v${row.model.version}` : "")}
                        </span>
                      </div>
                    );
                  })}
                </div>

                <div className="chat-settings-hint">
                  {pulled && Object.keys(pulled).length > 0
                    ? Object.entries(pulled)
                      .map(([id, info]) => `${selected.media.find((p) => p.id === id)?.label ?? id}：${info.source} · ${info.count}`)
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
