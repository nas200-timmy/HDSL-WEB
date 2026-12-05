// Studio 设置页——面板账户只读展示 + 媒体供应商管理（填 key、测连接、拉模型）。

import { useEffect, useState } from "react";
import { StudioSecondary, useStudio } from "../StudioContext";
import { ChatAvatar, useChatAvatars } from "../ChatAvatar";
import { AvatarCropDialog } from "../../pages/chat/AvatarCropDialog";
import {
  removeAvatar, uploadAvatar, type AvatarWho,
} from "../studioApi";
import { providerLabel, type ChatSettings, type LlmProfileInfo, type ProviderInfo } from "../studioApi";
import { AddIcon, DeleteIcon, RefreshIcon } from "../../components/icons";
import { api as panelApi } from "../../api";
import type { ChatSearchStatus } from "../../types";

interface Draft {
  key: string;
  baseUrl: string;
}

interface Feedback {
  tone: "ok" | "error" | "info";
  text: string;
}

/// 设置分区。左侧二级列表直接切分区，不再是「点了往下滚」的跳转。
type SectionId = "llm" | "providers" | "agent" | "chat" | "appearance";

const SECTIONS: { key: SectionId; label: string }[] = [
  { key: "llm", label: "语言模型" },
  { key: "providers", label: "媒体供应商" },
  { key: "agent", label: "Agent 权限" },
  { key: "chat", label: "对话与上下文" },
  { key: "appearance", label: "外观" },
];

/// agent 权限（shell 模式、白名单、审批、工具开关）。
interface AgentPolicy {
  shellMode: "off" | "allowlist" | "all";
  allowlist: string;
  timeoutSeconds: string;
  disabledTools: string;
  approvalMode: "sensitive" | "always" | "never";
  workspace: string;
  shellRuntime: string;
}

interface AgentToolInfo {
  name: string;
  description: string;
  costsMoney: boolean;
  enabled: boolean;
}

interface AuditEntry {
  action: string;
  subject: string;
  detail: string;
  createdAt: number;
}

const SHELL_MODES: { key: AgentPolicy["shellMode"]; label: string; hint: string }[] = [
  { key: "off", label: "关闭", hint: "agent 不能执行任何命令（默认）" },
  { key: "allowlist", label: "白名单", hint: "只放行白名单里的命令；管道、重定向、拼接一律拒绝" },
  { key: "all", label: "全部放行", hint: "任意命令都能跑；敏感命令仍按审批策略过人工" },
];

const APPROVAL_MODES: { key: AgentPolicy["approvalMode"]; label: string; hint: string }[] = [
  { key: "sensitive", label: "敏感命令才问", hint: "删除、权限、密钥、外传这类命令要人工批准" },
  { key: "always", label: "每次都问", hint: "每条命令都要人工批准" },
  { key: "never", label: "不问", hint: "不弹审批卡；只在完全放行模式下有意义" },
];

/// 服务商的中文名：providers 里有展示名，退化时用 id。
function searchProviderName(status: ChatSearchStatus): string {
  return status.providers?.find((item) => item.id === status.provider)?.name
    ?? status.provider;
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
  const [chatSettings, setChatSettings] = useState<ChatSettings | null>(null);
  const [savingChat, setSavingChat] = useState(false);
  const [loading, setLoading] = useState(true);
  const [drafts, setDrafts] = useState<Record<string, Draft>>({});
  const [busy, setBusy] = useState<Record<string, boolean>>({});
  const [feedback, setFeedback] = useState<Record<string, Feedback>>({});
  const [pulled, setPulled] = useState<Record<string, string>>({});
  const [section, setSection] = useState<SectionId>("llm");
  /// 聊天头像：裁剪对话框当前在给谁换；avatarBusy 防重复提交。
  const [cropping, setCropping] = useState<AvatarWho | null>(null);
  const [avatarBusy, setAvatarBusy] = useState(false);
  const { avatarState, refreshAvatars } = useChatAvatars(api);
  const [policy, setPolicy] = useState<AgentPolicy | null>(null);
  const [agentTools, setAgentTools] = useState<AgentToolInfo[]>([]);
  const [audit, setAudit] = useState<AuditEntry[]>([]);
  const [searchStatus, setSearchStatus] = useState<ChatSearchStatus | null>(null);
  const [allowDraft, setAllowDraft] = useState("");
  const [timeoutDraft, setTimeoutDraft] = useState("20");
  const [savingPolicy, setSavingPolicy] = useState(false);
  const [policyNote, setPolicyNote] = useState<Feedback | null>(null);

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

  const loadPolicy = () =>
    api
      .get<AgentPolicy>("agent/policy")
      .then((next) => {
        setPolicy(next);
        setAllowDraft(next.allowlist ?? "");
        setTimeoutDraft(next.timeoutSeconds ?? "20");
      })
      .catch(() => setPolicy(null));

  const loadAgentTools = () =>
    api
      .get<{ tools?: AgentToolInfo[] }>("agent/tools")
      .then((res) => setAgentTools(res.tools ?? []))
      .catch(() => setAgentTools([]));

  const loadAudit = () =>
    api
      .get<{ entries?: AuditEntry[] }>("agent/audit?limit=30")
      .then((res) => setAudit(res.entries ?? []))
      .catch(() => setAudit([]));

  useEffect(() => {
    Promise.all([
      loadProviders(),
      loadServices(),
      api.get<ChatSettings>("chat/settings").catch(() => null),
    ])
      .then(([, , settings]) => {
        setChatSettings(settings);
      })
      .finally(() => setLoading(false));
  }, [api]);

  // Agent 权限分区按需再拉：首屏不用等这一堆请求。
  useEffect(() => {
    if (section !== "agent") return;
    void loadPolicy();
    void loadAgentTools();
    void loadAudit();
    // 联网搜索是面板的设置，Studio 只读出来展示：用的是哪家、配没配 key。
    panelApi.chat
      .searchStatus()
      .then(setSearchStatus)
      .catch(() => setSearchStatus(null));
  }, [section]);

  /// 裁剪完上传：成功后刷新状态，创作页的气泡跟着换。
  const saveAvatar = async (who: AvatarWho, file: File): Promise<string> => {
    const version = await uploadAvatar(api, who, file);
    await refreshAvatars();
    setFeedback((prev) => ({ ...prev, appearance: { tone: "ok", text: "头像已更新" } }));
    return String(version);
  };

  const clearAvatar = async (who: AvatarWho) => {
    setAvatarBusy(true);
    try {
      await removeAvatar(api, who);
      await refreshAvatars();
      setFeedback((prev) => ({ ...prev, appearance: { tone: "ok", text: "已恢复默认头像" } }));
    } catch (error) {
      setFeedback((prev) => ({
        ...prev,
        appearance: { tone: "error", text: `恢复默认失败：${(error as Error).message}` },
      }));
    } finally {
      setAvatarBusy(false);
    }
  };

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

  const savePolicy = async (patch: Record<string, unknown>) => {
    setSavingPolicy(true);
    setPolicyNote(null);
    try {
      await api.post("agent/policy", patch);
      setPolicyNote({ tone: "ok", text: "已保存，立即生效" });
      await Promise.all([loadPolicy(), loadAgentTools()]);
    } catch (error) {
      setPolicyNote({ tone: "error", text: `保存失败：${(error as Error).message}` });
    } finally {
      setSavingPolicy(false);
    }
  };

  /// 工具开关：disabledTools 是一份逗号分隔的停用名单。
  const toggleTool = (name: string, enabled: boolean) => {
    const disabled = new Set(
      (policy?.disabledTools ?? "")
        .split(",")
        .map((item) => item.trim())
        .filter(Boolean)
    );
    if (enabled) disabled.delete(name);
    else disabled.add(name);
    void savePolicy({ disabledTools: [...disabled] });
  };

  const saveAllowlist = () => {
    void savePolicy({ allowlist: allowDraft });
  };

  const saveTimeout = () => {
    const seconds = Math.max(1, Math.min(120, Number(timeoutDraft) || 20));
    setTimeoutDraft(String(seconds));
    void savePolicy({ timeoutSeconds: seconds });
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
    <>
      <StudioSecondary>
        <div className="studio-secondary-panel">
          <div className="studio-secondary-section">
            <div className="studio-secondary-label">设置分区</div>
            {SECTIONS.map((entry) => (
              <button
                key={entry.key}
                type="button"
                className={`studio-side-item${section === entry.key ? " is-active" : ""}`}
                aria-pressed={section === entry.key}
                onClick={() => setSection(entry.key)}
              >
                <span>{entry.label}</span>
              </button>
            ))}
          </div>
          <div className="studio-secondary-hint">
            账户与 key 统一在面板里管理，Studio 启动时继承。
          </div>
        </div>
      </StudioSecondary>

      <div className="studio-settings">
      {/* 语言模型（继承自面板） */}
      {section === "llm" && (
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
      )}

      {/* 媒体供应商 */}
      {section === "providers" && (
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
      )}

      {/* 对话与上下文 */}
      {section === "appearance" && (
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>外观</h3>
            <p className="studio-muted">
              聊天里的头像。图片存在这个 Studio 实例里，裁剪成 256×256；不换就是默认的
              图标与「你」。
            </p>
          </div>
        </header>

        {([
          { who: "assistant" as AvatarWho, title: "美术 agent 头像", fallback: "AI" },
          { who: "user" as AvatarWho, title: "我的头像", fallback: "你" },
        ]).map((entry) => (
          <div className="studio-chat-settings-row" key={entry.who}>
            <span className="studio-row-main">
              <span className="studio-row-title">{entry.title}</span>
              <span className="studio-row-sub">
                {avatarState?.avatars?.[entry.who]?.set ? "已自定义" : "未设置（用默认）"}
              </span>
            </span>
            <span className="studio-row-side">
              <span className="studio-avatar studio-avatar-preview">
                <ChatAvatar
                  api={api}
                  who={entry.who}
                  state={avatarState}
                  fallback={entry.fallback}
                />
              </span>
              <button
                className="btn btn-outline"
                disabled={avatarBusy}
                onClick={() => setCropping(entry.who)}
              >
                更换
              </button>
              <button
                className="btn btn-text"
                disabled={avatarBusy || !avatarState?.avatars?.[entry.who]?.set}
                onClick={() => void clearAvatar(entry.who)}
              >
                恢复默认
              </button>
            </span>
          </div>
        ))}
        {feedback.appearance && (
          <div className={`studio-note is-${feedback.appearance.tone}`}>
            {feedback.appearance.text}
          </div>
        )}
      </section>
      )}

      <AvatarCropDialog
        open={cropping !== null}
        onClose={() => setCropping(null)}
        upload={(file) => (cropping ? saveAvatar(cropping, file) : Promise.resolve(""))}
        onUploaded={() => {
          setCropping(null);
          void refreshAvatars();
        }}
      />

      {section === "chat" && (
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
      )}

      {/* Agent 权限 */}
      {section === "agent" && (
      <section className="card studio-section">
        <header className="studio-section-head">
          <div>
            <h3>Agent 权限</h3>
            <p className="studio-muted">
              agent 的「手」：能不能执行命令、哪些命令要人工批准、哪些工具可用。
              改动立即生效。
            </p>
          </div>
          {policy && <span className="studio-chip">工作目录 {policy.workspace}</span>}
          {policy && <span className="studio-chip">解释器 {policy.shellRuntime}</span>}
        </header>

        {!policy ? (
          <div className="studio-empty">读不到 agent 权限设置，实例可能还没起来。</div>
        ) : (
          <>
            <div className="studio-chat-settings-row">
              <span className="studio-row-main">
                <span className="studio-row-title">命令执行</span>
                <span className="studio-row-sub">
                  关闭时 agent 只能用创作工具；白名单按命令首词精确匹配（可写
                  <code>git status</code> 这样的子命令）。管道、重定向、命令拼接在白名单模式下
                  一律拒绝。
                </span>
              </span>
              <span className="studio-row-side">
                <div className="studio-mode-picker">
                  {SHELL_MODES.map((entry) => (
                    <button
                      key={entry.key}
                      type="button"
                      className={`studio-mode-chip${policy.shellMode === entry.key ? " is-active" : ""}`}
                      aria-pressed={policy.shellMode === entry.key}
                      title={entry.hint}
                      disabled={savingPolicy}
                      onClick={() => void savePolicy({ shellMode: entry.key })}
                    >
                      {entry.label}
                    </button>
                  ))}
                </div>
              </span>
            </div>
            <div className="studio-note is-info">
              {SHELL_MODES.find((entry) => entry.key === policy.shellMode)?.hint}
            </div>

            {policy.shellMode === "allowlist" && (
              <div className="studio-allowlist">
                <div className="studio-row-title">命令白名单</div>
                <p className="studio-muted">
                  一行一条，<code>#</code> 开头是注释。匹配规则：命令完全等于该行，或以该行加空格开头。
                </p>
                <textarea
                  className="studio-input studio-allowlist-input"
                  rows={6}
                  placeholder={"# 允许的只读命令\ngit status\nls\ncat"}
                  value={allowDraft}
                  onChange={(event) => setAllowDraft(event.target.value)}
                />
                <button
                  className="btn btn-primary"
                  disabled={savingPolicy}
                  onClick={() => void saveAllowlist()}
                >
                  保存白名单
                </button>
              </div>
            )}

            <div className="studio-chat-settings-row">
              <span className="studio-row-main">
                <span className="studio-row-title">命令审批</span>
                <span className="studio-row-sub">
                  敏感命令（删除、权限、密钥、外传、提权等）在执行前挂起等人工批准。
                </span>
              </span>
              <span className="studio-row-side">
                <div className="studio-mode-picker">
                  {APPROVAL_MODES.map((entry) => (
                    <button
                      key={entry.key}
                      type="button"
                      className={`studio-mode-chip${policy.approvalMode === entry.key ? " is-active" : ""}`}
                      aria-pressed={policy.approvalMode === entry.key}
                      title={entry.hint}
                      disabled={savingPolicy}
                      onClick={() => void savePolicy({ approvalMode: entry.key })}
                    >
                      {entry.label}
                    </button>
                  ))}
                </div>
              </span>
            </div>

            <div className="studio-chat-settings-row">
              <span className="studio-row-main">
                <span className="studio-row-title">命令超时</span>
                <span className="studio-row-sub">
                  超时后强制终止进程，输出照常返回。范围 1–120 秒。
                </span>
              </span>
              <span className="studio-row-side">
                <input
                  className="studio-input studio-narrow-input"
                  type="number"
                  min={1}
                  max={120}
                  value={timeoutDraft}
                  onChange={(event) => setTimeoutDraft(event.target.value)}
                />
                <span className="studio-muted" style={{ fontSize: 12 }}>秒</span>
                <button
                  className="btn btn-text"
                  disabled={savingPolicy}
                  onClick={() => void saveTimeout()}
                >
                  保存
                </button>
              </span>
            </div>

            <div className="studio-chat-settings-row">
              <span className="studio-row-main">
                <span className="studio-row-title">联网搜索</span>
                <span className="studio-row-sub">
                  Studio 不自己存搜索 key：agent 的 web_search 走面板同一个搜索服务。
                  这里是面板默认的服务商；输入条上的「联网搜索」按钮可以按会话换一家。
                </span>
              </span>
              <span className="studio-row-side">
                <span className="studio-muted" style={{ fontSize: 12 }}>
                  {searchStatus == null
                    ? "读不到状态"
                    : `${searchProviderName(searchStatus)} · ${
                        searchStatus.configured ? "已配置" : "未配置 key"
                      } · 最多 ${searchStatus.maxResults} 条`}
                </span>
                <a className="btn btn-text" href="/chat/settings" target="_blank" rel="noreferrer">
                  面板搜索设置
                </a>
              </span>
            </div>

            <div className="studio-list studio-tool-list">
              <div className="studio-row studio-row-block">
                <div className="studio-row-main">
                  <span className="studio-row-title">可用工具</span>
                  <span className="studio-row-sub">
                    关掉的工具不会出现在 agent 的工具列表里，模型也看不到它的说明。
                  </span>
                </div>
              </div>
              {agentTools.length === 0 && (
                <div className="studio-empty">没有读到工具清单。</div>
              )}
              {agentTools.map((tool) => (
                <div className="studio-row" key={tool.name}>
                  <span className="studio-row-main">
                    <span className="studio-row-title">
                      {tool.name}
                      {tool.costsMoney && <span className="studio-chip">花钱</span>}
                    </span>
                    <span className="studio-row-sub">{tool.description}</span>
                  </span>
                  <span className="studio-row-side">
                    <span className="studio-muted" style={{ fontSize: 12 }}>
                      {tool.enabled ? "已启用" : "已停用"}
                    </span>
                    <button
                      type="button"
                      className={`switch${tool.enabled ? " on" : ""}`}
                      role="switch"
                      aria-checked={tool.enabled}
                      aria-label={`${tool.name} ${tool.enabled ? "已启用" : "已停用"}`}
                      title={tool.enabled ? "点击停用" : "点击启用"}
                      style={{ border: 0, padding: 0 }}
                      disabled={savingPolicy}
                      onClick={() => toggleTool(tool.name, !tool.enabled)}
                    />
                  </span>
                </div>
              ))}
            </div>

            <div className="studio-list studio-audit-list">
              <div className="studio-row studio-row-block">
                <div className="studio-row-main">
                  <span className="studio-row-title">最近执行记录</span>
                  <span className="studio-row-sub">命令执行与审批都会落审计。</span>
                </div>
                <span className="studio-row-side">
                  <button className="btn btn-text" onClick={() => void loadAudit()}>
                    刷新
                  </button>
                </span>
              </div>
              {audit.length === 0 && <div className="studio-empty">还没有执行记录。</div>}
              {audit.map((entry, index) => (
                <div className="studio-row" key={`${entry.createdAt}-${index}`}>
                  <span className="studio-row-main">
                    <span className="studio-row-title">{entry.subject || entry.action}</span>
                    <span className="studio-row-sub">
                      {entry.action} · {new Date(entry.createdAt).toLocaleString("zh-CN")}
                    </span>
                  </span>
                </div>
              ))}
            </div>

            {policyNote && <div className={`studio-note is-${policyNote.tone}`}>{policyNote.text}</div>}
          </>
        )}
      </section>
      )}
      </div>
    </>
  );
}
