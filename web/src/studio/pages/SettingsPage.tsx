// Studio 设置页——面板账户只读展示 + 媒体供应商管理（填 key、测连接、拉模型）+ 同伴实例。

import { useEffect, useState } from "react";
import { useStudio } from "../StudioContext";
import { api as panelApi } from "../../api";
import { providerLabel, type LlmProfileInfo, type ProviderInfo } from "../studioApi";
import { AddIcon, DeleteIcon, RefreshIcon } from "../../components/icons";

interface AccountInfo {
  id: string;
  vendor: string;
  label: string | null;
  endpoint: string | null;
  model: string | null;
  keyTail: string | null;
  kind: string;
}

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

export default function StudioSettingsPage() {
  const { api } = useStudio();
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [serviceNote, setServiceNote] = useState<Record<string, Feedback>>({});
  const [accounts, setAccounts] = useState<AccountInfo[]>([]);
  const [peers, setPeers] = useState<PeerInfo[]>([]);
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
      panelApi.studioAccounts().then((r) => r.accounts).catch(() => [] as AccountInfo[]),
      panelApi.studioPeers().then((r) => r.peers).catch(() => [] as PeerInfo[]),
    ])
      .then(([, , accs, prs]) => {
        setAccounts(accs);
        setPeers(prs);
      })
      .finally(() => setLoading(false));
  }, [api]);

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
      const result = await api.get<{ source?: string; models?: { id: string }[] }>(
        `providers/${provider.id}/models`
      );
      const models = result.models ?? [];
      setPulled((current) => ({ ...current, [provider.id]: result.source ?? "static" }));
      setFeedbackFor(provider.id, {
        tone: "info",
        text: `拉到 ${models.length} 个模型（来源：${result.source ?? "static"}）`,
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

        {services.filter((service) => service.configured).length === 0 ? (
          <div className="studio-empty">
            面板还没有可用账户。到面板「账户」里添加后，重启 Studio 实例即可继承。
          </div>
        ) : (
          <div className="studio-list">
            {services.filter((service) => service.configured).map((service) => (
              <div className="studio-row" key={service.id}>
                <div className="studio-row-main">
                  <span className="studio-row-title">{service.label || service.id}</span>
                  <span className="studio-row-sub">
                    {service.baseUrl || "默认端点"} · {service.model || "默认模型"}
                  </span>
                  {serviceNote[service.id] && (
                    <span className={`studio-note is-${serviceNote[service.id].tone}`}>
                      {serviceNote[service.id].text}
                    </span>
                  )}
                </div>
                <span className="studio-row-side">
                  <span className="studio-key-tail">{service.keyTail || "—"}</span>
                  <button
                    className="btn btn-text"
                    disabled={busy[`llm:${service.id}`]}
                    onClick={() => void testService(service)}
                  >
                    测试连接
                  </button>
                </span>
              </div>
            ))}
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
                <span className="studio-chip">{(provider.models ?? []).length} 个模型</span>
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

      {/* 面板账户 */}
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>面板账户（语言模型）</h3>
            <p className="studio-muted">
              语言模型直接复用面板账户，Studio 不再单独存 key。在面板「设置 → 账户」里增删。
            </p>
          </div>
        </header>

        {accounts.length === 0 ? (
          <div className="studio-empty">面板暂无账户</div>
        ) : (
          <div className="studio-list">
            {accounts.map((account) => (
              <div className="studio-row" key={account.id}>
                <div className="studio-row-main">
                  <span className="studio-row-title">
                    {account.vendor}
                    {account.label ? ` · ${account.label}` : ""}
                  </span>
                  <span className="studio-row-sub">
                    {account.endpoint || "默认端点"} · {account.model || "默认模型"}
                  </span>
                </div>
                <span className="studio-row-side">
                  <span className="studio-key-tail">{account.keyTail || "未配置"}</span>
                  <span className="studio-chip">{account.kind}</span>
                </span>
              </div>
            ))}
          </div>
        )}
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
