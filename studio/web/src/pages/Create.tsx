import { useEffect, useMemo, useRef, useState } from "react";
import { useNavigate } from "react-router-dom";
import {
  api,
  Asset,
  ChatMessage,
  ChatSession,
  ChatSessionDetail,
  LlmProfileInfo,
  llmModelCaps,
  llmModels,
  newClientRequestId,
  ProviderInfo,
  streamChat,
} from "../api";
import ChatSidebar from "../chat/ChatSidebar";
import Composer from "../chat/Composer";
import { MediaOption } from "../chat/MediaPicker";
import Message, { DisplayMessage, NewSessionHero } from "../chat/Message";
import { ModelGroup } from "../chat/ModelPicker";
import { Button, Dialog, Input, useToast } from "../components/ui";
import { modelSupports, providerLabel } from "./settings/Models";

/** 会话里的工具调用（tool_calls_json）→ 展示用结构。 */
function parseTools(raw: string | null | undefined): { name: string; result: Record<string, unknown> }[] {
  if (!raw) return [];
  try {
    const arr = JSON.parse(raw) as { name: string; result: Record<string, unknown> }[];
    return Array.isArray(arr) ? arr : [];
  } catch {
    return [];
  }
}

function parseMessage(message: ChatMessage): DisplayMessage | null {
  if (message.role === "user") return { id: message.id, role: "user", content: message.content };
  if (message.role !== "assistant") return null;
  return {
    id: message.id,
    role: "assistant",
    content: message.content ?? "",
    reasoning: message.reasoning ?? undefined,
    tools: parseTools(message.toolCalls),
  };
}

function splitMedia(value: string): [string | null, string | null] {
  if (!value) return [null, null];
  const [provider, model] = value.split("|");
  return [provider || null, model || null];
}

/**
 * 创作页 = 面板聊天布局：左侧会话栏，右侧对话流，输入条固定在底部。
 * agent 请求带着用户在下拉里选的「语言模型 + 模型 id + 媒体模型」，
 * 不再由后端猜默认值（docs/studio.md §6）。
 */
export default function Create() {
  const toast = useToast();
  const navigate = useNavigate();

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [title, setTitle] = useState("");
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [busy, setBusy] = useState(false);
  const [sending, setSending] = useState(false);
  const [llmReady, setLlmReady] = useState<boolean | null>(null);
  const modeInitialized = useRef(false);

  // 会话级模型选择：打开历史会话时恢复，切会话不丢。
  const [llmService, setLlmService] = useState("");
  const [llmModel, setLlmModel] = useState("");
  const [effort, setEffort] = useState("");
  const [mediaPick, setMediaPick] = useState("");
  const [mode, setMode] = useState<"agent" | "direct">("agent");
  const [size, setSize] = useState("1024x1024");
  const [n, setN] = useState(4);
  const [draft, setDraft] = useState(false);
  const [seconds, setSeconds] = useState(5);
  const [estimate, setEstimate] = useState<number | null>(null);
  const [enhancing, setEnhancing] = useState(false);

  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [llmModelMap, setLlmModelMap] = useState<Record<string, string[]>>({});
  const [llmCaps, setLlmCaps] = useState<
    Record<string, Record<string, { vision?: boolean; reasoning?: boolean; tools?: boolean }>>
  >({});
  const [llmRefreshing, setLlmRefreshing] = useState(false);
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [defaults, setDefaults] = useState<Record<string, { provider: string; model: string }>>({});
  const [refs, setRefs] = useState<{ id: string; url: string }[]>([]);
  const [uploading, setUploading] = useState(false);
  const [recent, setRecent] = useState<Asset[]>([]);

  const [renameTarget, setRenameTarget] = useState<ChatSession | null>(null);
  const [renameText, setRenameText] = useState("");
  const [deleteTarget, setDeleteTarget] = useState<ChatSession | null>(null);
  const [approvals, setApprovals] = useState<
    { id: string; tool: string; summary: string; context?: { command?: string; cwd?: string; purpose?: string } }[]
  >([]);

  const abortRef = useRef<AbortController | null>(null);
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const clientRequestId = useRef(newClientRequestId());
  const stickToBottom = useRef(true);

  // -------------------------------------------------------------- 数据加载

  const loadSessions = () =>
    api
      .get<ChatSession[]>("chat/conversations")
      .then(setSessions)
      .catch(() => {});

  const loadCatalog = async () => {
    try {
      const [ss, ps, models] = await Promise.all([
        api.get<LlmProfileInfo[]>("llm/services"),
        api.get<ProviderInfo[]>("providers"),
        api.get<{ media?: { defaults?: Record<string, { provider: string; model: string }> } }>("models"),
      ]);
      setServices(ss.filter((item) => item.configured));
      setLlmReady(ss.some((item) => item.configured));
      setProviders(ps);
      setDefaults(models.media?.defaults ?? {});
    } catch {
      /* 设置页没配好时保持空列表 */
    }
  };

  /** 打开选择器时按服务读缓存；refresh=true 才重新走网络（失败的忽略）。 */
  const loadLlmModels = async (refresh = false) => {
    const configured = services.filter((item) => item.configured);
    if (configured.length === 0) return;
    setLlmRefreshing(true);
    try {
      const results = await Promise.allSettled(
        configured.map((item) => llmModels(item.id, refresh))
      );
      const next: Record<string, string[]> = {};
      results.forEach((result, index) => {
        const service = configured[index];
        const pulled = result.status === "fulfilled" ? result.value.models : [];
        const merged = new Set<string>(pulled);
        if (service.model) merged.add(service.model);
        next[service.id] = [...merged];
      });
      setLlmModelMap((prev) => ({ ...prev, ...next }));
      const capResults = await Promise.allSettled(
        configured.map((item) => llmModelCaps(item.id))
      );
      const caps: typeof llmCaps = {};
      capResults.forEach((result, index) => {
        if (result.status === "fulfilled") {
          caps[configured[index].id] = result.value;
        }
      });
      if (Object.keys(caps).length > 0) {
        setLlmCaps((prev) => ({ ...prev, ...caps }));
      }
    } finally {
      setLlmRefreshing(false);
    }
  };

  const llmGroups = useMemo<ModelGroup[]>(
    () =>
      services
        .filter((service) => service.configured)
        .map((service) => ({
          service: service.id,
          label: service.label,
          currentModel: service.model,
          models: llmModelMap[service.id] ?? (service.model ? [service.model] : []),
        })),
    [services, llmModelMap]
  );

  useEffect(() => {
    void loadSessions();
    void loadCatalog();
    api.get<Asset[]>("assets?limit=8").then(setRecent).catch(() => {});
    api
      .get<LlmProfileInfo[]>("llm")
      .then((ps) => {
        if (ps.some((item) => item.configured)) setLlmReady(true);
      })
      .catch(() => setLlmReady(false));
  }, []);

  // 第一次知道有没有语言模型后，再决定默认模式（有就 agent，没有就直出）。
  useEffect(() => {
    if (llmReady === null || modeInitialized.current) return;
    modeInitialized.current = true;
    setMode(llmReady ? "agent" : "direct");
  }, [llmReady]);

  const allMediaOptions = useMemo<MediaOption[]>(() => {
    const options: MediaOption[] = [];
    for (const provider of providers) {
      for (const model of provider.models) {
        const demo = provider.id === "placeholder";
        const configured = provider.configured && !demo;
        const base = demo
          ? "内置演示（本地占位图）"
          : `${providerLabel(provider.id)} / ${model.id}${configured ? "" : "（未配置）"}`;
        if (provider.capabilities.includes("T2I") && modelSupports("T2I", model.id)) {
          options.push({
            provider: provider.id, providerLabel: providerLabel(provider.id),
            model: model.id, kind: "T2I", demo, configured, label: base,
            chinese: model.supportsChinesePrompt, writing: model.chineseTextRender,
          });
        }
        if (provider.capabilities.includes("T2V") && modelSupports("T2V", model.id)) {
          options.push({
            provider: provider.id, providerLabel: providerLabel(provider.id),
            model: model.id, kind: "T2V", demo, configured,
            label: `${base} · 视频`,
            chinese: model.supportsChinesePrompt, writing: model.chineseTextRender,
          });
        }
      }
    }
    // 默认顺序：已配置的真模型 → 内置演示 → 未配置的模型。
    // 这样空库时默认落在能用的演示上，配了 key 就直接用真模型。
    const rank = (item: MediaOption) => (item.demo ? 1 : item.configured ? 0 : 2);
    return options.sort((a, b) => rank(a) - rank(b));
  }, [providers]);

  // agent 只会调图像工具，先只给 T2I；直出时图片/视频都能选。
  const mediaOptions = useMemo(
    () => (mode === "agent" ? allMediaOptions.filter((item) => item.kind === "T2I") : allMediaOptions),
    [allMediaOptions, mode]
  );

  const mediaValue = useMemo(() => {
    const has = (value: string) =>
      mediaOptions.some((item) => `${item.provider}|${item.model}` === value);
    if (mediaPick && has(mediaPick)) return mediaPick;
    const fallback = defaults.T2I
      ? `${defaults.T2I.provider}|${defaults.T2I.model}` : "";
    if (fallback && has(fallback)) return fallback;
    // 没有显式默认时优先图片模型：切到直出模式不应该自动跳到视频模型。
    const image = mediaOptions.find((item) => item.kind === "T2I") ?? mediaOptions[0];
    return image ? `${image.provider}|${image.model}` : "";
  }, [mediaOptions, mediaPick, defaults]);

  const mediaSelected = mediaOptions.find(
    (item) => `${item.provider}|${item.model}` === mediaValue
  );
  const mediaKind = mediaSelected?.kind ?? "T2I";

  // 直接生成的估价：模型/尺寸/张数/提示词变化时重算。
  useEffect(() => {
    if (mode !== "direct") {
      setEstimate(null);
      return;
    }
    const [provider, model] = splitMedia(mediaValue);
    if (!provider || !model) return;
    const timer = window.setTimeout(() => {
      api
        .post<{ cents: number }>("providers/estimate", {
          kind: mediaKind,
          provider,
          model,
          params: mediaKind === "T2V"
            ? { prompt: text, seconds }
            : { prompt: text, size, n, quality: draft ? "draft" : "final" },
        })
        .then((r) => setEstimate(r.cents))
        .catch(() => setEstimate(null));
    }, 350);
    return () => window.clearTimeout(timer);
  }, [mode, mediaValue, mediaKind, text, size, n, draft, seconds]);

  // 流式输出时贴底；用户向上翻就暂停跟随。
  useEffect(() => {
    const el = scrollRef.current;
    if (el && stickToBottom.current) el.scrollTop = el.scrollHeight;
  }, [messages]);

  // -------------------------------------------------------------- 会话操作

  const openSession = async (id: string) => {
    try {
      const detail = await api.get<ChatSessionDetail>(`chat/conversations/${id}`);
      setSessionId(detail.id);
      setTitle(detail.title);
      setLlmService(detail.llmService ?? "");
      setLlmModel(detail.llmModel ?? "");
      setEffort(detail.reasoningEffort ?? "");
      setMediaPick(
        detail.mediaProvider && detail.mediaModel
          ? `${detail.mediaProvider}|${detail.mediaModel}`
          : ""
      );
      setMessages(detail.messages.map(parseMessage).filter((m): m is DisplayMessage => m !== null));
      stickToBottom.current = true;
      setApprovals([]);
    } catch {
      toast("error", "读取会话失败");
    }
  };

  const newSession = () => {
    abortRef.current?.abort();
    setSessionId(null);
    setTitle("");
    setMessages([]);
    setText("");
    setRefs([]);
    setApprovals([]);
    setBusy(false);
  };

  const rename = async () => {
    if (!renameTarget || !renameText.trim()) return;
    try {
      const updated = await api.post<ChatSession>(
        `chat/conversations/${renameTarget.id}/rename`,
        { title: renameText.trim() }
      );
      if (updated.id === sessionId) setTitle(updated.title);
      setRenameTarget(null);
      void loadSessions();
    } catch {
      toast("error", "重命名失败");
    }
  };

  const remove = async () => {
    if (!deleteTarget) return;
    try {
      await fetch(`api/chat/conversations/${deleteTarget.id}`, {
        method: "DELETE",
        credentials: "same-origin",
      });
      if (deleteTarget.id === sessionId) newSession();
      setDeleteTarget(null);
      void loadSessions();
      toast("info", "会话已删除");
    } catch {
      toast("error", "删除失败");
    }
  };

  // -------------------------------------------------------------- 发送消息

  const patchLastAssistant = (fn: (message: DisplayMessage) => DisplayMessage) => {
    setMessages((prev) => {
      const copy = [...prev];
      const last = copy[copy.length - 1];
      if (!last || last.role !== "assistant") return prev;
      copy[copy.length - 1] = fn(last);
      return copy;
    });
  };

  const enhance = async (): Promise<string | null> => {
    if (!text.trim()) return null;
    setEnhancing(true);
    try {
      const result = await api.post<{ prompt: string }>("prompts/enhance", {
        text: text.trim(),
        kind: "T2I",
      });
      setText(result.prompt);
      return result.prompt;
    } catch (error) {
      toast("error", error instanceof Error ? error.message : "提示词优化失败");
      return null;
    } finally {
      setEnhancing(false);
    }
  };

  const uploadRefs = async (files: FileList) => {
    setUploading(true);
    const form = new FormData();
    for (const file of Array.from(files)) form.append("files", file);
    try {
      const res = await fetch("api/import", { method: "POST", body: form, credentials: "same-origin" });
      if (!res.ok) throw new Error("导入失败");
      const data = (await res.json()) as { imported?: { id: string }[] };
      const added = (data.imported ?? []).map((asset) => ({
        id: asset.id,
        url: `api/assets/${asset.id}/thumb`,
      }));
      setRefs((prev) => {
        const seen = new Set(prev.map((item) => item.id));
        return [...prev, ...added.filter((item) => !seen.has(item.id))];
      });
      toast("ok", `已附上 ${added.length} 张参考图`);
    } catch {
      toast("error", "导入参考图失败");
    } finally {
      setUploading(false);
    }
  };

  const sendAgent = async (prompt: string) => {
    const [mediaProvider, mediaModel] = splitMedia(mediaValue);
    const controller = new AbortController();
    abortRef.current = controller;
    setBusy(true);
    setMessages((prev) => [
      ...prev,
      { role: "user", content: prompt },
      { role: "assistant", content: "" },
    ]);
    try {
      await streamChat(
        {
          message: prompt,
          conversationId: sessionId,
          llm: llmService || null,
          model: llmModel || null,
          reasoningEffort: effort || null,
          mediaProvider,
          mediaModel,
        },
        {
          meta: (id, nextTitle) => {
            setSessionId(id);
            if (nextTitle) setTitle(nextTitle);
            void loadSessions();
          },
          delta: (delta) =>
            patchLastAssistant((message) => ({ ...message, content: message.content + delta })),
          reasoning: (delta) =>
            patchLastAssistant((message) => ({
              ...message,
              reasoning: (message.reasoning ?? "") + delta,
            })),
          toolStart: (name, args) =>
            patchLastAssistant((message) => ({
              ...message,
              tools: [...(message.tools ?? []), { name, result: { running: true, args } }],
            })),
          tool: (name, result) =>
            patchLastAssistant((message) => {
              const tools = [...(message.tools ?? [])];
              for (let i = tools.length - 1; i >= 0; i--) {
                if (tools[i].name === name && tools[i].result.running) {
                  tools[i] = { name, result };
                  return { ...message, tools };
                }
              }
              return { ...message, tools: [...tools, { name, result }] };
            }),
          approval: (info) => {
            setApprovals((prev) => (prev.some((item) => item.id === info.id) ? prev : [...prev, info]));
            // 审批挂起时后端在等同一个人：提示一下，别让输入条看起来卡死。
            toast("info", `需要授权：${info.tool}`);
          },
          error: (_code, message) =>
            patchLastAssistant((last) => ({
              ...last,
              content: last.content + (last.content ? "\n\n" : "") + `（${message}）`,
            })),
        },
        controller.signal
      );
    } catch (error) {
      if (!(error instanceof DOMException && error.name === "AbortError")) {
        toast("error", error instanceof Error ? error.message : "对话失败");
      }
      patchLastAssistant((last) =>
        last.content ? last : { ...last, content: "（已停止）" }
      );
    } finally {
      setBusy(false);
      setSending(false);
      abortRef.current = null;
      void loadSessions();
    }
  };

  const sendDirect = async (prompt: string) => {
    const [provider, model] = splitMedia(mediaValue);
    if (!provider || !model) {
      toast("error", "没有可用的媒体模型，先去「设置 → 模型管理」配置");
      return;
    }
    setSending(true);
    try {
      if (provider === "placeholder") {
        toast("info", "内置演示只会画本地噪点占位图，不会调用真实模型");
      }
      let finalPrompt = prompt;
      if (llmReady) {
        const enhanced = await enhance();
        if (enhanced) finalPrompt = enhanced;
      }
      const job = await api.post<{ id: string; state: string; costEstimate?: number }>("jobs", {
        kind: mediaKind,
        provider,
        model,
        params: mediaKind === "T2V"
          ? { prompt: finalPrompt, seconds }
          : { prompt: finalPrompt, size, n, quality: draft ? "draft" : "final" },
        references: refs.map((ref, index) => ({ assetId: ref.id, role: "subject", weight: 1, sort: index })),
        clientRequestId: clientRequestId.current,
        actor: "user",
      });
      clientRequestId.current = newClientRequestId();
      const summary = mediaKind === "T2V"
        ? `已提交 ${seconds} 秒视频 · ${provider}/${model}，生成后出现在这里，也会归档到素材。`
        : `已提交 ${n} 张 · ${provider}/${model} · ${draft ? "草稿" : "正式"}，出图后出现在这里，也会归档到素材。`;
      setMessages((prev) => [
        ...prev,
        { role: "user", content: prompt },
        {
          role: "assistant",
          content: summary,
          tools: [{
            name: mediaKind === "T2V" ? "video_generate" : "image_generate",
            result: {
              jobId: job.id,
              state: job.state,
              kind: mediaKind,
              n: mediaKind === "T2V" ? undefined : n,
              costCents: job.costEstimate ?? 0,
            },
          }],
        },
      ]);
      setRefs([]);
      toast("ok", "已入队，进度在「队列」页也能看");
    } catch (error) {
      toast("error", error instanceof Error ? error.message : "提交失败");
    } finally {
      setSending(false);
    }
  };

  const send = async () => {
    const trimmed = text.trim();
    if (!trimmed || busy || sending) return;
    stickToBottom.current = true;
    setText("");
    if (mode === "direct") {
      await sendDirect(trimmed);
      return;
    }
    // agent 模式：参考图以 assetId 的形式跟着消息走，模型可以用 references 传给出图工具。
    const withRefs = refs.length
      ? `${trimmed}\n\n参考素材（已归档，可用 assetId 作为 image_generate 的 references）：${refs
          .map((ref) => ref.id)
          .join(", ")}`
      : trimmed;
    setRefs([]);
    await sendAgent(withRefs);
  };

  const stop = () => {
    abortRef.current?.abort();
    setBusy(false);
  };

  const decide = async (id: string, approve: boolean) => {
    try {
      await api.post(`approvals/${id}/${approve ? "approve" : "reject"}`, {});
      setApprovals((prev) => prev.filter((item) => item.id !== id));
      toast("info", approve ? "已批准" : "已拒绝");
    } catch (error) {
      toast("error", error instanceof Error ? error.message : "提交失败");
    }
  };

  // ---------------------------------------------------------------- 渲染

  const llmLabel = useMemo(() => {
    if (!llmService) return "默认语言模型";
    const service = services.find((item) => item.id === llmService);
    return `${service?.label ?? llmService}${llmModel ? ` · ${llmModel}` : ""}`;
  }, [llmService, llmModel, services]);

  return (
    <div className="chat-page">
      <ChatSidebar
        sessions={sessions}
        sessionId={sessionId}
        onSelect={(id) => void openSession(id)}
        onNew={newSession}
        onRename={(session) => {
          setRenameTarget(session);
          setRenameText(session.title);
        }}
        onDelete={(session) => setDeleteTarget(session)}
      />

      <section className="chat-main">
        <header className="chat-topbar">
          <span className="chat-topbar-title">{title || "新会话"}</span>
          <span className="chat-topbar-model mono dim" title="agent 当前使用的语言模型">
            {llmLabel}
          </span>
          <span className="spacer" />
          {messages.length > 0 && (
            <Button size="sm" variant="ghost" onClick={newSession}>
              新会话
            </Button>
          )}
        </header>

        <div
          className="chat-scroll"
          ref={scrollRef}
          onScroll={(event) => {
            const el = event.currentTarget;
            stickToBottom.current = el.scrollHeight - el.scrollTop - el.clientHeight < 48;
          }}
        >
          {messages.length === 0 ? (
            recent.length > 0 ? (
              <div className="chat-hero">
                <div className="chat-hero-avatar">艺</div>
                <h1>继续上次的创作</h1>
                <p className="dim">或者直接说一句，我来拆解需求、调用模型、归档产物。</p>
                <div className="chat-recent">
                  {recent.map((asset) => (
                    <a key={asset.id} href={`api/assets/${asset.id}/file`} target="_blank" rel="noreferrer">
                      <img src={`api/assets/${asset.id}/thumb`} alt={asset.prompt ?? ""} loading="lazy" />
                    </a>
                  ))}
                </div>
              </div>
            ) : (
              <NewSessionHero onPick={(prompt) => setText(prompt)} />
            )
          ) : (
            <div className="chat-thread">
              {messages.map((message, index) => (
                <Message
                  key={message.id ?? index}
                  message={message}
                  streaming={busy && index === messages.length - 1 && message.role === "assistant"}
                />
              ))}
            </div>
          )}
        </div>

        <div className="chat-bottom">
          {approvals.length > 0 && (
            <div className="chat-approvals">
              {approvals.map((approval) => (
                <div className="approval-card" key={approval.id}>
                  <div className="stack" style={{ gap: 4, flex: 1, minWidth: 220 }}>
                    <span className="text-warn text-xs">需要授权 · {approval.tool}</span>
                    {approval.context?.cwd && (
                      <span className="dim text-xs mono" style={{ wordBreak: "break-all" }}>
                        cwd: {approval.context.cwd}
                      </span>
                    )}
                    {approval.context?.command && (
                      <pre className="approval-cmd mono">{`$ ${approval.context.command}`}</pre>
                    )}
                    {approval.context?.purpose && (
                      <span className="dim text-xs">{approval.context.purpose}</span>
                    )}
                  </div>
                  <span className="spacer" />
                  <Button size="sm" variant="primary" onClick={() => void decide(approval.id, true)}>
                    批准一次
                  </Button>
                  <Button size="sm" variant="danger" onClick={() => void decide(approval.id, false)}>
                    拒绝
                  </Button>
                </div>
              ))}
            </div>
          )}

          <Composer
            text={text}
            onText={setText}
            onSend={() => void send()}
            onStop={stop}
            streaming={busy}
            sending={sending}
            mode={mode}
            onMode={setMode}
            llmReady={!!llmReady}
            llmGroups={llmGroups}
            llmService={llmService}
            llmModel={llmModel}
            onLlmPick={(service, model) => {
              setLlmService(service);
              setLlmModel(model);
            }}
            onLlmOpen={() => void loadLlmModels(false)}
            onLlmRefresh={() => void loadLlmModels(true)}
            llmRefreshing={llmRefreshing}
            llmCaps={llmCaps}
            onManageModels={() => navigate("/settings/models")}
            onAddModels={() => navigate("/settings/models")}
            effort={effort}
            onEffort={setEffort}
            mediaOptions={mediaOptions}
            mediaValue={mediaValue}
            onMedia={setMediaPick}
            onManageMedia={() => navigate("/settings/models")}
            size={size}
            onSize={setSize}
            n={n}
            onN={setN}
            draft={draft}
            onDraft={setDraft}
            seconds={seconds}
            onSeconds={setSeconds}
            refs={refs}
            onAddRefs={(files) => void uploadRefs(files)}
            onRemoveRef={(id) => setRefs((prev) => prev.filter((ref) => ref.id !== id))}
            uploading={uploading}
            estimate={estimate}
            onEnhance={() => void enhance()}
            enhancing={enhancing}
            placeholder={
              mode === "agent"
                ? "发消息…（Enter 发送，Shift+Enter 换行）"
                : "描述画面…（Enter 生成，Shift+Enter 换行）"
            }
          />
        </div>
      </section>

      {renameTarget && (
        <Dialog
          title="重命名会话"
          onClose={() => setRenameTarget(null)}
          actions={
            <>
              <Button onClick={() => setRenameTarget(null)}>取消</Button>
              <Button variant="primary" disabled={!renameText.trim()} onClick={() => void rename()}>
                保存
              </Button>
            </>
          }
        >
          <Input
            value={renameText}
            autoFocus
            onChange={(event) => setRenameText(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter" && renameText.trim()) void rename();
            }}
          />
        </Dialog>
      )}

      {deleteTarget && (
        <Dialog
          title="删除会话"
          onClose={() => setDeleteTarget(null)}
          actions={
            <>
              <Button onClick={() => setDeleteTarget(null)}>取消</Button>
              <Button variant="danger" onClick={() => void remove()}>
                删除
              </Button>
            </>
          }
        >
          <p className="dim" style={{ margin: 0 }}>
            「{deleteTarget.title || "新会话"}」及其消息会被删除，素材库里的产物不受影响。
          </p>
        </Dialog>
      )}
    </div>
  );
}
