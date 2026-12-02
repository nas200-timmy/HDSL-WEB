// Studio 创作页——面板聊天同款布局：左侧会话栏、右侧消息流、底部固定输入条。
// 直接复用面板 chat.css 的类，不自己发明样式。

import { useEffect, useRef, useState } from "react";
import { useStudio } from "../StudioContext";
import {
  streamChat,
  type ChatMessage,
  type ChatSession,
  type LlmProfileInfo,
  type ProviderInfo,
} from "../studioApi";
import { AddIcon, ArrowForwardIcon, DeleteIcon } from "../../components/icons";
import { Markdown } from "../../pages/chat/Markdown";
import { AvatarView } from "../../pages/chat/AvatarView";

interface DisplayMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
  reasoning?: string;
  tools?: { name: string; result: Record<string, unknown> }[];
  images?: string[];
  videos?: string[];
}

const TOOL_LABEL: Record<string, string> = {
  image_generate: "生成图片",
  video_generate: "生成视频",
  prompt_enhance: "优化提示词",
  asset_search: "检索素材",
  asset_view: "查看素材",
  style_apply: "套用风格",
  character_apply: "套用角色",
  storyboard_plan: "拆解分镜",
  shell_exec: "执行命令",
};

function parseTools(raw: string | null): { name: string; result: Record<string, unknown> }[] {
  if (!raw) return [];
  try {
    const arr = JSON.parse(raw) as { name: string; result: Record<string, unknown> }[];
    return Array.isArray(arr) ? arr : [];
  } catch {
    return [];
  }
}

export default function StudioCreatePage() {
  const { api } = useStudio();

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);
  const [mode, setMode] = useState<"image" | "video">("image");

  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [llmService, setLlmService] = useState("");
  const [llmModel, setLlmModel] = useState("");
  const [mediaPick, setMediaPick] = useState("");

  const abortRef = useRef<AbortController | null>(null);
  const scrollRef = useRef<HTMLDivElement | null>(null);

  // ------------------------------------------------------------ 数据加载

  const loadSessions = () =>
    api
      .get<ChatSession[]>("chat/conversations")
      .then((list) => {
        setSessions(list);
        setSessionId((current) => current ?? list[0]?.id ?? null);
      })
      .catch(() => {});

  const loadConfig = () =>
    Promise.all([
      api.get<LlmProfileInfo[]>("llm/services").catch(() => [] as LlmProfileInfo[]),
      api.get<ProviderInfo[]>("providers").catch(() => [] as ProviderInfo[]),
    ]).then(([ss, ps]) => {
      const configured = ss.filter((s) => s.configured);
      setServices(configured);
      setProviders(ps);
      setLlmService((current) => current || configured[0]?.id || "");
      setLlmModel((current) => current || configured[0]?.model || "");
    });

  useEffect(() => {
    void loadSessions();
    void loadConfig();
  }, [api]);

  // 打开会话时读历史消息
  useEffect(() => {
    if (!sessionId) {
      setMessages([]);
      return;
    }
    api
      .get<{ messages: ChatMessage[] }>(`chat/conversations/${sessionId}`)
      .then((detail) => {
        setMessages(
          detail.messages
            .filter((m) => m.role === "user" || m.role === "assistant")
            .map((m) => {
              const tools = parseTools(m.toolCalls);
              const media = extractMedia(tools);
              return {
                id: m.id,
                role: m.role as "user" | "assistant",
                content: m.content ?? "",
                reasoning: m.reasoning ?? undefined,
                tools: tools.length > 0 ? tools : undefined,
                images: media.images.length > 0 ? media.images : undefined,
                videos: media.videos.length > 0 ? media.videos : undefined,
              };
            })
        );
      })
      .catch(() => setMessages([]));
  }, [sessionId, api]);

  // 新消息自动滚到底
  useEffect(() => {
    const el = scrollRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [messages]);

  const extractMedia = (tools: { name: string; result: Record<string, unknown> }[]) => {
    const images: string[] = [];
    const videos: string[] = [];
    for (const t of tools) {
      const assetId = typeof t.result.assetId === "string" ? t.result.assetId : null;
      if (!assetId) continue;
      if (t.name === "image_generate") images.push(api.assetUrl(`api/assets/${assetId}/file`));
      if (t.name === "video_generate") videos.push(api.assetUrl(`api/assets/${assetId}/file`));
    }
    return { images, videos };
  };

  // ------------------------------------------------------------ 交互

  const newSession = async () => {
    try {
      const res = await api.post<{ id: string }>("chat/conversations", { title: "新创作" });
      setSessionId(res.id);
      setMessages([]);
      await loadSessions();
    } catch {
      /* 实例没起时忽略，页面会给出错误 */
    }
  };

  const deleteSession = async (id: string) => {
    try {
      await api.delete(`chat/conversations/${id}`);
      if (sessionId === id) {
        setSessionId(null);
        setMessages([]);
      }
      await loadSessions();
    } catch {
      /* 同上 */
    }
  };

  const send = async () => {
    const prompt = text.trim();
    if (!prompt || sending) return;
    setSending(true);
    setText("");

    setMessages((prev) => [...prev, { id: `user-${Date.now()}`, role: "user", content: prompt }]);
    setMessages((prev) => [...prev, { id: `assistant-${Date.now()}`, role: "assistant", content: "" }]);

    const abort = new AbortController();
    abortRef.current = abort;

    try {
      const [mediaProvider, mediaModel] = mediaPick ? mediaPick.split("|") : [undefined, undefined];
      await streamChat(
        api.apiUrl,
        {
          conversationId: sessionId,
          content: prompt,
          llm: llmService || undefined,
          model: llmModel || undefined,
          mediaProvider,
          mediaModel,
        },
        (event, data) => {
          if (event !== "data") return;
          const d = data as Record<string, unknown>;
          if (typeof d.delta === "string" && d.delta) {
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              return [...prev.slice(0, -1), { ...last, content: last.content + d.delta }];
            });
          }
          if (d.tool) {
            const tool = d.tool as { name: string; result: Record<string, unknown> };
            setMessages((prev) => {
              const last = prev[prev.length - 1];
              if (last?.role !== "assistant") return prev;
              const tools = [...(last.tools ?? []), tool];
              const media = extractMedia(tools);
              return [
                ...prev.slice(0, -1),
                {
                  ...last,
                  tools,
                  images: media.images.length > 0 ? media.images : last.images,
                  videos: media.videos.length > 0 ? media.videos : last.videos,
                },
              ];
            });
          }
        },
        abort.signal
      );
    } catch (err) {
      if ((err as Error).name !== "AbortError") {
        setMessages((prev) => {
          const last = prev[prev.length - 1];
          if (last?.role === "assistant" && !last.content) {
            return [...prev.slice(0, -1), { ...last, content: `生成失败：${(err as Error).message}` }];
          }
          return prev;
        });
      }
    } finally {
      setSending(false);
      abortRef.current = null;
      void loadSessions();
    }
  };

  // ------------------------------------------------------------ 渲染

  return (
    <div style={{ display: "flex", height: "100%", minHeight: 0 }}>
      {/* 左：会话栏（面板聊天同款） */}
      <div className="chat-sidebar-wrap" style={{ width: 252, flexShrink: 0 }}>
        <aside className="chat-sidebar">
          <div className="chat-sidebar-head">
            <button className="chat-assistant-switch" onClick={() => setMode(mode === "image" ? "video" : "image")}>
              <span className="chat-avatar-ring">
                <span className="chat-avatar">
                  <AvatarView value={mode === "image" ? "🖼️" : "🎬"} />
                </span>
              </span>
              <span className="chat-assistant-text">
                <span className="chat-assistant-name">{mode === "image" ? "图片创作" : "视频创作"}</span>
                <span className="chat-assistant-sub">点击切换图片 / 视频</span>
              </span>
              <span className="chat-caret">▾</span>
            </button>
          </div>

          <div className="chat-sidebar-actions">
            <button className="chat-new-btn ripple-host" onClick={newSession}>
              <AddIcon size={16} />
              新建创作
            </button>
          </div>

          <div className="chat-session-list scroll">
            {sessions.length === 0 ? (
              <div className="chat-session-empty">
                <span className="chat-session-empty-icon">🎨</span>
                <span>还没有创作会话</span>
                <span className="chat-session-empty-hint">描述一句想法，或点上面的「新建创作」。</span>
              </div>
            ) : (
              sessions.map((s) => (
                <div
                  key={s.id}
                  className={`chat-session-item${s.id === sessionId ? " selected" : ""}`}
                  onClick={() => setSessionId(s.id)}
                  role="button"
                  tabIndex={0}
                  onKeyDown={(e) => {
                    if (e.key === "Enter" || e.key === " ") {
                      e.preventDefault();
                      setSessionId(s.id);
                    }
                  }}
                >
                  <div className="chat-session-main">
                    <div className="chat-session-title">{s.title || "新创作"}</div>
                    <div className="chat-session-preview">
                      {s.updatedAt ? new Date(s.updatedAt).toLocaleString() : ""}
                    </div>
                  </div>
                  <button
                    className="chat-session-more"
                    title="删除会话"
                    onClick={(e) => {
                      e.stopPropagation();
                      void deleteSession(s.id);
                    }}
                  >
                    <DeleteIcon size={16} />
                  </button>
                </div>
              ))
            )}
          </div>

          <div className="chat-sidebar-foot">
            <button
              className="chat-foot-btn ripple-host"
              onClick={() => setMode(mode === "image" ? "video" : "image")}
            >
              {mode === "image" ? "🖼️ 切到视频" : "🎬 切到图片"}
            </button>
          </div>
        </aside>
      </div>

      {/* 右：消息流 + 输入条 */}
      <div className="studio-main" style={{ flex: 1 }}>
        <div className="chat-scroll" ref={scrollRef} style={{ flex: 1, overflow: "auto", padding: "16px 0" }}>
          {messages.length === 0 ? (
            <div className="chat-session-empty" style={{ paddingTop: 64 }}>
              <span className="chat-session-empty-icon">{mode === "image" ? "🖼️" : "🎬"}</span>
              <span>{mode === "image" ? "开始一张图" : "开始一段视频"}</span>
              <span className="chat-session-empty-hint">
                描述画面、风格或镜头；agent 会先拆需求、选模型，产物自动进素材库。
              </span>
            </div>
          ) : (
            messages.map((msg) => (
              <div key={msg.id} className={`chat-msg ${msg.role}`}>
                <div className="chat-msg-avatar">
                  <AvatarView value={msg.role === "user" ? "👤" : "🎨"} />
                </div>
                <div className="chat-msg-body">
                  <div className="chat-msg-name">{msg.role === "user" ? "你" : "美术 agent"}</div>
                  {msg.content ? (
                    <div className="chat-bubble">
                      <Markdown content={msg.content} />
                    </div>
                  ) : (
                    <div className="chat-bubble chat-thinking">
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                    </div>
                  )}

                  {msg.tools && msg.tools.length > 0 && (
                    <div className="chat-tools">
                      {msg.tools.map((t, i) => (
                        <span key={i} className="chat-tool-chip">
                          {TOOL_LABEL[t.name] ?? t.name}
                        </span>
                      ))}
                    </div>
                  )}

                  {msg.images && msg.images.length > 0 && (
                    <div className="studio-media-grid">
                      {msg.images.map((url, i) => (
                        <img key={i} className="studio-media-image" src={url} alt={`生成图 ${i + 1}`} loading="lazy" />
                      ))}
                    </div>
                  )}
                  {msg.videos && msg.videos.length > 0 && (
                    <div className="studio-media-grid">
                      {msg.videos.map((url, i) => (
                        <video key={i} className="studio-media-video" src={url} controls />
                      ))}
                    </div>
                  )}
                </div>
              </div>
            ))
          )}
        </div>

        <div className="chat-composer" style={{ flex: "0 0 auto" }}>
          <textarea
            className="chat-input"
            value={text}
            rows={2}
            placeholder={mode === "image" ? "描述画面…（Enter 生成，Shift+Enter 换行）" : "描述镜头与动作…（Enter 生成，Shift+Enter 换行）"}
            disabled={sending}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey) {
                e.preventDefault();
                void send();
              }
            }}
          />
          <div className="chat-composer-bar">
            <div className="chat-bar-main">
              <div className="chat-bar-picks">
                <select
                  className="chat-select"
                  value={llmService}
                  onChange={(e) => {
                    const id = e.target.value;
                    setLlmService(id);
                    setLlmModel(services.find((s) => s.id === id)?.model ?? "");
                  }}
                  title="语言模型服务"
                >
                  {services.length === 0 && <option value="">面板未配置账户</option>}
                  {services.map((s) => (
                    <option key={s.id} value={s.id}>{s.label}</option>
                  ))}
                </select>
                <select
                  className="chat-select"
                  value={mediaPick}
                  onChange={(e) => setMediaPick(e.target.value)}
                  title="媒体模型"
                >
                  <option value="">默认{mode === "image" ? "图片" : "视频"}模型</option>
                  {providers.flatMap((p) =>
                    p.models
                      .filter((m) =>
                        mode === "image"
                          ? m.capabilities.some((c) => c.includes("T2I"))
                          : m.capabilities.some((c) => c.includes("T2V"))
                      )
                      .map((m) => (
                        <option key={`${p.id}|${m.id}`} value={`${p.id}|${m.id}`}>
                          {p.label} / {m.label}
                        </option>
                      ))
                  )}
                </select>
              </div>
            </div>
            <button className="chat-send" onClick={() => void send()} disabled={sending || !text.trim()}>
              {sending ? <span className="chat-stop-square" /> : <ArrowForwardIcon size={20} />}
            </button>
          </div>
        </div>
      </div>
    </div>
  );
}
