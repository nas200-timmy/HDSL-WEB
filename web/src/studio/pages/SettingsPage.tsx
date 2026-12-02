// Studio 设置页——面板账户只读展示 + 媒体供应商管理（填 key、测连接、拉模型）+ 同伴实例。

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { api as panelApi } from "../../api";
import { providerLabel, type ChatSettings, type LlmProfileInfo, type ProviderInfo } from "../studioApi";
import { AddIcon, DeleteIcon, RefreshIcon } from "../../components/icons";

interface PeerInfo {
  kind: string;
  brand: string | null;
  instanceId: string;
  name: string;
  endpoint: string;
  capabilities: string | null;
}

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

/// 拉取过的按 kind 统计；没拉过就用静态模型的 kind。
function kindCounts(provider: ProviderInfo): Record<string, number> {
  const list = provider.pulled && provider.pulled.length > 0
    ? provider.pulled
    : (provider.models ?? []).map((model) => ({ id: model.id, kind: model.kind }));
  const counts: Record<string, number> = {};
  for (const model of list) {
    const kind = model.kind ?? "unknown";
    counts[kind] = (counts[kind] ?? 0) + 1;
  }
  return counts;
}

export default function StudioSettingsPage() {
  const { api } = useStudio();
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [serviceNote, setServiceNote] = useState<Record<string, Feedback>>({});
  const [editId, setEditId] = useState<string | null>(null);
  const [editKey, setEditKey] = useState("");
  const [editModel, setEditModel] = useState("");
  const [editBase, setEditBase] = useState("");
  const [peers, setPeers] = useState<PeerInfo[]>([]);
  const [chatSettings, setChatSettings] = useState<ChatSettings | null>(null);
  const [savingChat, setSavingChat] = useState(false);
  const [loading, setLoading] = useState(true);
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [busy, setBusy] = useState<Record<string, boolean>>({});
  const [feedback, setFeedback] = useState<Record<string, Feedback>>({});
  const [pulled, setPulled] = useState<Record<string, string>>({});

  const loadProviders = () =>
    api
      .get<ProviderInfo[]>("providers")
      .then((list) => setProviders(Array.isArray(list) ? list : []))
      .catch(() => setProviders([]));

  const loadServices = () =>
    api
      .get<LlmProfileInfo[]>("llm/services")
      .then((list) => setServices(Array.isArray(list) ? list : []))
      .catch(() => setServices([]));

  useEffect(() => {
    Promise.all([
      loadProviders(),
      loadServices(),
      api.get<ChatSettings>("chat/settings").catch(() => null),
      panelApi.studioPeers().then((r) => r.peers).catch(() => [] as PeerInfo[]),
    ])
      .then(([, , settings, prs]) => {
        setChatSettings(settings);
        setPeers(prs);
      })
      .finally(() => setLoading(false));
  }, [api]);

  const toggleDirectInContext = async (next: boolean) => {
    const previous = chatSettings;
    setChatSettings({ directInContext: next });
    setSavingChat(true);
    setFeedbackFor("chat", null);
    try {
      const saved = await api.post<ChatSettings>("chat/settings", { directInContext: next });
      setChatSettings(saved);
      setFeedbackFor("chat", { tone: "ok", text: "已保存" });
    } catch (error) {
      setChatSettings(previous);
      setFeedbackFor("chat", { tone: "error", text: `保存失败：${(error as Error).message}` });
    } finally {
      setSavingChat(false);
    }
  };

  const testService = async (service: LlmProfileInfo) => {
    setBusy((current) => ({ ...current, [`llm:${service.id}`]: true }));
    try {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; reply?: string }>(
        "llm/services/test",
        { id: service.id }
      );
      setServiceNote((current) => ({
        ...current,
        [service.id]: {
          tone: "ok",
          text: `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${
            result.reply ? ` · 回复「${result.reply.slice(0, 8)}」` : ""
          }`,
        },
      }));
    } catch (error) {
      setServiceNote((current) => ({
        ...current,
        [service.id]: { tone: "error", text: `测试失败：${(error as Error).message}` },
      }));
    } finally {
      setBusy((current) => ({ ...current, [`llm:${service.id}`]: false }));
    }
  };

  const openService = (service: LlmProfileInfo) => {
    setEditId(service.id);
    setEditKey("");
    setEditModel(service.model ?? "");
    setEditBase(service.baseUrl ?? "");
  };

  const saveService = async (service: LlmProfileInfo) => {
    setBusy((current) => ({ ...current, [`svc:${service.id}`]: true }));
    try {
      if (editKey.trim()) {
        await api.post("llm/keys", {
          profile: service.id,
          key: editKey.trim(),
          baseUrl: editBase.trim() || null,
          model: editModel.trim() || null,
        });
      } else {
        await api.post("llm/model", {
          profile: service.id,
          model: editModel.trim(),
          baseUrl: editBase.trim() || null,
        });
      }
      setServiceNote((current) => ({ ...current, [service.id]: { tone: "ok", text: "已保存" } }));
      setEditId(null);
      await loadServices();
    } catch (error) {
      setServiceNote((current) => ({
        ...current,
        [service.id]: { tone: "error", text: `保存失败：${(error as Error).message}` },
      }));
    } finally {
      setBusy((current) => ({ ...current, [`svc:${service.id}`]: false }));
    }
  };

  const deleteService = async (service: LlmProfileInfo) => {
    if (!window.confirm(`删除 ${service.label || service.id} 的本地 key？`)) return;
    try {
      await api.post("llm/keys/delete", { profile: service.id });
      await loadServices();
    } catch (error) {
      setServiceNote((current) => ({
        ...current,
        [service.id]: { tone: "error", text: `删除失败：${(error as Error).message}` },
      }));
    }
  };

  const draftFor = (id: string): Draft => drafts[id] ?? EMPTY_DRAFT;

  const setDraft = (id: string, patch: Partial<Draft>) =>
    setDrafts((current) => ({ ...current, [id]: { ...(current[id] ?? EMPTY_DRAFT), ...patch } }));

  const setFeedbackFor = (id: string, value: Feedback | null) =>
    setFeedback((current) => {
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
      setFeedbackFor(id, { tone: "error", text: `操作失败：${(error as Error).message}` });
    } finally {
      setBusy((current) => ({ ...current, [id]: false }));
    }
  };

  const saveKey = (provider: ProviderInfo) =>
    run(provider.id, async () => {
      const draft = draftFor(provider.id);
      if (!draft.key.trim()) {
        setFeedbackFor(provider.id, { tone: "error", text: "先填 API Key" });
        return;
      }
      await api.post("providers/keys", {
        provider: provider.id,
        key: draft.key.trim(),
        baseUrl: draft.baseUrl.trim() || null,
      });
      setDraft(provider.id, EMPTY_DRAFT);
      await loadProviders();
      setFeedbackFor(provider.id, { tone: "ok", text: "已保存（只回显尾号）" });
    });

  const deleteKey = (provider: ProviderInfo, keyId: string) =>
    run(provider.id, async () => {
      await api.post("providers/keys/delete", { id: keyId });
      await loadProviders();
      setFeedbackFor(provider.id, { tone: "info", text: "已删除该密钥" });
    });

  const testProvider = (provider: ProviderInfo) =>
    run(provider.id, async () => {
      const result = await api.post<{ ok?: boolean; latencyMs?: number; hint?: string; error?: string }>(
        "providers/test",
        { provider: provider.id }
      );
      const ok = result.ok !== false;
      setFeedbackFor(provider.id, {
        tone: ok ? "ok" : "error",
        text: ok
          ? `连接正常${result.latencyMs ? ` · ${result.latencyMs}ms` : ""}${result.hint ? ` · ${result.hint}` : ""}`
          : result.hint || result.error || "连接失败",
      });
    });

  const pullModels = (provider: ProviderInfo) =>
    run(provider.id, async () => {
      const result = await api.get<{ source?: string; models?: { id: string; kind?: string }[] }>(
        `providers/${provider.id}/models`
      );
      const models = result.models ?? [];
      const counts: Record<string, number> = {};
      for (const model of models) {
        const kind = model.kind ?? "unknown";
        counts[kind] = (counts[kind] ?? 0) + 1;
      }
      const breakdown = Object.entries(counts)
        .filter(([kind]) => kind !== "unknown")
        .map(([kind, count]) => `${KIND_LABEL[kind] ?? kind} ${count}`)
        .join(" / ");
      setPulled((current) => ({ ...current, [provider.id]: result.source ?? "static" }));
      await loadProviders();
      setFeedbackFor(provider.id, {
        tone: "info",
        text: `拉到 ${models.length} 个模型${breakdown ? `（${breakdown}）` : ""}，来源：${result.source ?? "static"}`,
      });
    });

  if (loading) {
    return (
      <div className="studio-loading" style={{ height: "100%" }}>
        <span className="spinner" />
        加载中…
      </div>
    );
  }

  return (
    <div className="studio-settings">
      {/* 语言模型（继承自面板） */}
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>语言模型（继承自面板）</h3>
            <p className="studio-muted">
              账户与 key 统一在面板里管理，Studio 启动时继承；这里可以测试连通性。
            </p>
          </div>
          <a className="btn btn-text" href="/accounts" target="_blank" rel="noreferrer">
            管理面板账户
          </a>
        </header>

        {services.length === 0 ? (
          <div className="studio-empty">
            面板还没有可用账户。到面板「账户」里添加后，重启 Studio 实例即可继承。
          </div>
        ) : (
          <div className="studio-list">
            {services.map((service) => {
              const fromPanel = service.panel ?? service.id.startsWith("panel:");
              return (
                <div className="studio-row studio-row-block" key={service.id}>
                  <div className="studio-row-main">
                    <span className="studio-row-title">
                      {service.label || service.id}
                      {fromPanel && <span className="studio-chip">面板</span>}
                      {!service.configured && <span className="studio-chip">未配置</span>}
                    </span>
                    <span className="studio-row-sub">
                      {service.baseUrl || "默认端点"} · {service.model || "默认模型"}
                    </span>
                    {serviceNote[service.id] && (
                      <span className={`studio-note is-${serviceNote[service.id].tone}`}>
                        {serviceNote[service.id].text}
                      </span>
                    )}
                    {editId === service.id && (
                      <div className="studio-svc-editor">
                        <input
                          className="studio-input"
                          placeholder="API Key（留空则只改模型）"
                          value={editKey}
                          onChange={(event) => setEditKey(event.target.value)}
                        />
                        <input
                          className="studio-input"
                          placeholder="模型 id"
                          value={editModel}
                          onChange={(event) => setEditModel(event.target.value)}
                        />
                        <input
                          className="studio-input"
                          placeholder="Base URL（可空）"
                          value={editBase}
                          onChange={(event) => setEditBase(event.target.value)}
                        />
                        <button
                          className="btn btn-primary"
                          disabled={busy[`svc:${service.id}`]}
                          onClick={() => void saveService(service)}
                        >
                          保存
                        </button>
                        <button className="btn btn-text" onClick={() => setEditId(null)}>
                          取消
                        </button>
                      </div>
                    )}
                  </div>
                  <span className="studio-row-side">
                    <span className="studio-key-tail">{service.keyTail || "—"}</span>
                    {!fromPanel && (
                      <button className="btn btn-text" onClick={() => openService(service)}>
                        {service.configured ? "编辑" : "配置"}
                      </button>
                    )}
                    {!fromPanel && service.configured && (
                      <button className="btn btn-text" onClick={() => void deleteService(service)}>
                        删除
                      </button>
                    )}
                    <button
                      className="btn btn-text"
                      disabled={busy[`llm:${service.id}`] || !service.configured}
                      onClick={() => void testService(service)}
                    >
                      测试连接
                    </button>
                  </span>
                </div>
              );
            })}
          </div>
        )}
      </section>

      {/* 媒体供应商 */}
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>媒体供应商</h3>
            <p className="studio-muted">
              图片 / 视频生成的 API Key 在这里配。密钥加密落盘，接口只回显尾号。
            </p>
          </div>
        </header>

        {providers.map((provider) => {
          const draft = draftFor(provider.id);
          const note = feedback[provider.id];
          const keys = provider.keys ?? [];
          const suffix = pulled[provider.id];
          return (
            <div className="studio-provider" key={provider.id}>
              <div className="studio-provider-head">
                <span className="studio-provider-name">{providerLabel(provider.id)}</span>
                <span className={`studio-chip${provider.configured ? " is-on" : ""}`}>
                  {provider.configured ? "已配置" : "未配置"}
                </span>
                <span className="studio-chip">{(provider.capabilities ?? []).join(" / ") || "无声明能力"}</span>
                <span className="studio-chip">
                  {(provider.pulled && provider.pulled.length > 0
                    ? provider.pulled.length
                    : (provider.models ?? []).length)} 个模型
                </span>
                {Object.entries(kindCounts(provider))
                  .filter(([kind]) => kind !== "unknown")
                  .map(([kind, count]) => (
                    <span className="studio-chip" key={kind}>
                      {KIND_LABEL[kind] ?? kind} {count}
                    </span>
                  ))}
                {suffix && <span className="studio-chip">目录：{suffix}</span>}
                <span className="spacer" />
                <button className="btn btn-text" disabled={busy[provider.id]} onClick={() => void testProvider(provider)}>
                  <RefreshIcon size={15} /> 测试连接
                </button>
                <button className="btn btn-text" disabled={busy[provider.id]} onClick={() => void pullModels(provider)}>
                  拉取模型
                </button>
              </div>

              {keys.length > 0 && (
                <div className="studio-key-list">
                  {keys.map((key) => (
                    <span className="studio-key" key={key.id}>
                      <span className="studio-key-tail">{key.keyTail || "…"}</span>
                      {key.baseUrl && <span className="studio-key-url">{key.baseUrl}</span>}
                      <button
                        className="studio-key-delete"
                        title="删除该密钥"
                        onClick={() => void deleteKey(provider, key.id)}
                      >
                        <DeleteIcon size={13} />
                      </button>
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
                  onChange={(event) => setDraft(provider.id, { key: event.target.value })}
                />
                <input
                  className="studio-input"
                  placeholder="Base URL（可空，走供应商默认）"
                  value={draft.baseUrl}
                  onChange={(event) => setDraft(provider.id, { baseUrl: event.target.value })}
                />
                <button className="btn btn-raised" disabled={busy[provider.id]} onClick={() => void saveKey(provider)}>
                  <AddIcon size={15} /> 保存密钥
                </button>
              </div>

              {note && <div className={`studio-note is-${note.tone}`}>{note.text}</div>}
            </div>
          );
        })}
      </section>

      {/* 对话与上下文 */}
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>对话与上下文</h3>
            <p className="studio-muted">
              「直接生成」产生的提示词和结果会留档在会话里，但默认不回灌给语言模型。
            </p>
          </div>
        </header>

        <div className="studio-chat-settings-row">
          <span className="studio-row-main">
            <span className="studio-row-title">直出结果进入模型上下文</span>
            <span className="studio-row-sub">
              打开后，同一会话里直出产生的消息会作为历史发给语言模型；默认关闭，
              避免「直接生成」的内容被模型当成对话上下文。
            </span>
          </span>
          <span className="studio-row-side">
            <span className="studio-muted" style={{ fontSize: 12 }}>
              {(chatSettings?.directInContext ?? false) ? "已开启" : "已关闭"}
            </span>
            <button
              type="button"
              className={`switch${chatSettings?.directInContext ? " on" : ""}`}
              role="switch"
              aria-checked={chatSettings?.directInContext ?? false}
              aria-label="直出结果进入模型上下文"
              title={(chatSettings?.directInContext ?? false) ? "当前：开" : "当前：关"}
              style={{ border: 0, padding: 0 }}
              disabled={savingChat || !chatSettings}
              onClick={() => void toggleDirectInContext(!(chatSettings?.directInContext ?? false))}
            />
          </span>
        </div>
        {feedback.chat && <div className={`studio-note is-${feedback.chat.tone}`}>{feedback.chat.text}</div>}
      </section>

      {/* 同伴实例 */}
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>同伴实例（代打）</h3>
            <p className="studio-muted">
              Studio 可以调用面板上的其他实例：ComfyUI 当生成后端，其他 agent 接管复杂任务。
            </p>
          </div>
        </header>

        {peers.length === 0 ? (
          <div className="studio-empty">暂无运行的同伴实例</div>
        ) : (
          <div className="studio-list">
            {peers.map((peer) => (
              <div className="studio-row" key={peer.instanceId}>
                <div className="studio-row-main">
                  <span className="studio-row-title">
                    {peer.kind === "comfyui" ? "ComfyUI" : peer.brand} · {peer.name}
                  </span>
                  <span className="studio-row-sub">
                    {peer.endpoint}
                    {peer.capabilities ? ` · ${peer.capabilities}` : ""}
                  </span>
                </div>
                <span className="studio-chip is-on">运行中</span>
              </div>
            ))}
          </div>
        )}
      </section>
    </div>
  );
}
