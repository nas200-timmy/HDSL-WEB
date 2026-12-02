// Studio 创作页——复用面板聊天样式，专注图片/视频生成
// 直接用面板的 chat-msg / chat-bubble / chat-sidebar 等 CSS 类

import { useEffect, useRef, useState } from "react";
import { useStudio } from "../StudioContext";
import { streamChat, type ChatMessage, type ChatSession, type LlmProfileInfo, type ProviderInfo } from "../studioApi";
import { AddIcon, ArchiveIcon, DeleteIcon, EditIcon, ArrowForwardIcon } from "../../components/icons";
import { Markdown } from "../../pages/chat/Markdown";
import { AvatarView } from "../../pages/chat/AvatarView";

interface DisplayMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
  reasoning?: string;
  tools?: { name: string; result: Record<string, unknown> }[];
  images?: string[]; // 生成的图片 URL
  videos?: string[]; // 生成的视频 URL
}

export default function StudioCreatePage() {
  const { api, instanceId } = useStudio();

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);
  const [mode, setMode] = useState<"image" | "video">("image");

  // 模型选择
  const [services, setServices] = useState<LlmProfileInfo[]>([]);
  const [providers, setProviders] = useState<ProviderInfo[]>([]);
  const [llmService, setLlmService] = useState("");
  const [llmModel, setLlmModel] = useState("");
  const [mediaPick, setMediaPick] = useState("");

  const abortRef = useRef<AbortController | null>(null);
  const scrollRef = useRef<HTMLDivElement | null>(null);

  // 加载会话列表和模型配置
  useEffect(() => {
    loadSessions();
    loadConfig();
  }, [api]);

  const loadSessions = async () => {
    try {
      const list = await api.get<ChatSession[]>("chat/conversations");
      setSessions(list);
      if (list.length > 0 && !sessionId) {
        setSessionId(list[0].id);
      }
    } catch { /* 忽略 */ }
  };

  const loadConfig = async () => {
    try {
      const [ss, ps] = await Promise.all([
        api.get<LlmProfileInfo[]>("llm/services"),
        api.get<ProviderInfo[]>("providers"),
      ]);
      setServices(ss.filter((s) => s.configured));
      setProviders(ps);
      const first = ss.find((s) => s.configured);
      if (first) {
        setLlmService(first.id);
        setLlmModel(first.model);
      }
    } catch { /* 忽略 */ }
  };

  // 加载会话消息
  useEffect(() => {
    if (!sessionId) {
      setMessages([]);
      return;
    }
    api.get<{ messages: ChatMessage[] }>(`chat/conversations/${sessionId}`)
      .then((detail) => {
        setMessages(
          detail.messages
            .filter((m) => m.role === "user" || m.role === "assistant")
            .map((m) => ({
              id: m.id,
              role: m.role as "user" | "assistant",
              content: m.content ?? "",
              reasoning: m.reasoning ?? undefined,
              tools: m.toolCalls ? parseTools(m.toolCalls) : undefined,
            }))
        );
      })
      .catch(() => setMessages([]));
  }, [sessionId, api]);

  const parseTools = (raw: string) => {
    try {
      const arr = JSON.parse(raw) as { name: string; result: Record<string, unknown> }[];
      return Array.isArray(arr) ? arr : [];
    } catch {
      return [];
    }
  };

  // 从工具结果中提取图片/视频
  const extractMedia = (tools: { name: string; result: Record<string, unknown> }[]) => {
    const images: string[] = [];
    const videos: string[] = [];
    for (const t of tools) {
      if (t.name === "image_generate" && t.result.assetId) {
        images.push(api.assetUrl(`api/assets/${t.result.assetId}/file`));
      }
      if (t.name === "video_generate" && t.result.assetId) {
        videos.push(api.assetUrl(`api/assets/${t.result.assetId}/file`));
      }
    }
    return { images, videos };
  };

  const send = async () => {
    if (!text.trim() || sending) return;
    setSending(true);

    const userMsg: DisplayMessage = {
      id: `user-${Date.now()}`,
      role: "user",
      content: text,
    };
    setMessages((prev) => [...prev, userMsg]);
    setText("");

    const abort = new AbortController();
    abortRef.current = abort;

    const assistantMsg: DisplayMessage = {
      id: `assistant-${Date.now()}`,
      role: "assistant",
      content: "",
    };
    setMessages((prev) => [...prev, assistantMsg]);

    try {
      const [mediaProvider, mediaModel] = mediaPick ? mediaPick.split("|") : [undefined, undefined];

      await streamChat(
        api.apiUrl,
        {
          conversationId: sessionId,
          content: text,
          llm: llmService,
          model: llmModel,
          mediaProvider,
          mediaModel,
        },
        (event, data) => {
          if (event === "data") {
            const d = data as Record<string, unknown>;
            if (d.delta) {
              setMessages((prev) => {
                const last = prev[prev.length - 1];
                if (last?.role === "assistant") {
                  return [...prev.slice(0, -1), { ...last, content: last.content + d.delta }];
                }
                return prev;
              });
            }
            if (d.tool) {
              const tool = d.tool as { name: string; result: Record<string, unknown> };
              setMessages((prev) => {
                const last = prev[prev.length - 1];
                if (last?.role === "assistant") {
                  const tools = [...(last.tools ?? []), tool];
                  const { images, videos } = extractMedia(tools);
                  return [...prev.slice(0, -1), { ...last, tools, images, videos }];
                }
                return prev;
              });
            }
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
      loadSessions();
    }
  };

  const newSession = async () => {
    try {
      const res = await api.post<{ id: string }>("chat/conversations", { title: "新创作" });
      setSessionId(res.id);
      setMessages([]);
      loadSessions();
    } catch { /* 忽略 */ }
  };

  const deleteSession = async (id: string) => {
    try {
      await api.delete(`chat/conversations/${id}`);
      if (sessionId === id) setSessionId(null);
      loadSessions();
    } catch { /* 忽略 */ }
  };

  // 自动滚动到底部
  useEffect(() => {
    if (scrollRef.current) {
      scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
    }
  }, [messages]);

  return (
    <div className="chat-root" style={{ display: "flex", height: "100%" }}>
      {/* 左侧会话列表 - 复用面板 chat-sidebar 样式 */}
      <div className="chat-sidebar-wrap" style={{ width: 260, flexShrink: 0 }}>
        <div className="chat-sidebar">
          <div className="chat-sidebar-head">
            <button className="btn btn-text" onClick={newSession} style={{ width: "100%" }}>
              <AddIcon size={16} /> 新创作
            </button>
          </div>
          <div className="chat-sidebar-list" style={{ flex: 1, overflow: "auto" }}>
            {sessions.map((s) => (
              <div
                key={s.id}
                className={`chat-sidebar-item${s.id === sessionId ? " is-active" : ""}`}
                onClick={() => setSessionId(s.id)}
              >
                <span className="chat-sidebar-title">{s.title || "未命名"}</span>
                <span className="chat-sidebar-time">
                  {new Date(s.updatedAt).toLocaleDateString()}
                </span>
                <button
                  className="chat-sidebar-delete"
                  onClick={(e) => { e.stopPropagation(); deleteSession(s.id); }}
                  title="删除"
                >
                  <DeleteIcon size={14} />
                </button>
              </div>
            ))}
          </div>
          <div className="chat-sidebar-foot">
            <div style={{ display: "flex", gap: 4 }}>
              <button
                className={`btn btn-text${mode === "image" ? " is-active" : ""}`}
                onClick={() => setMode("image")}
                style={{ flex: 1 }}
              >
                <ArchiveIcon size={16} /> 图片
              </button>
              <button
                className={`btn btn-text${mode === "video" ? " is-active" : ""}`}
                onClick={() => setMode("video")}
                style={{ flex: 1 }}
              >
                <EditIcon size={16} /> 视频
              </button>
            </div>
          </div>
        </div>
      </div>

      {/* 右侧对话区 */}
      <div style={{ flex: 1, display: "flex", flexDirection: "column", minHeight: 0 }}>
        {/* 模型选择栏 */}
        <div className="chat-toolbar" style={{
          padding: "8px 16px",
          borderBottom: "1px solid var(--monet-outline-variant)",
          display: "flex",
          gap: 8,
          alignItems: "center",
          fontSize: 13,
        }}>
          <select
            value={llmService}
            onChange={(e) => setLlmService(e.target.value)}
            className="chat-select"
            style={{ padding: "4px 8px" }}
          >
            {services.map((s) => (
              <option key={s.id} value={s.id}>{s.label}</option>
            ))}
          </select>
          <select
            value={mediaPick}
            onChange={(e) => setMediaPick(e.target.value)}
            className="chat-select"
            style={{ padding: "4px 8px" }}
          >
            <option value="">默认{mode === "image" ? "图片" : "视频"}模型</option>
            {providers.flatMap((p) =>
              p.models
                .filter((m) => mode === "image" 
                  ? m.capabilities.includes("T2I")
                  : m.capabilities.includes("T2V"))
                .map((m) => (
                  <option key={`${p.id}|${m.id}`} value={`${p.id}|${m.id}`}>
                    {p.label} / {m.label}
                  </option>
                ))
            )}
          </select>
        </div>

        {/* 消息列表 - 复用面板 chat-msg 样式 */}
        <div ref={scrollRef} className="chat-scroll" style={{ flex: 1, overflow: "auto", padding: "16px 0" }}>
          {messages.length === 0 && (
            <div className="chat-empty">
              <ArchiveIcon size={48} style={{ opacity: 0.3 }} />
              <p>开始你的创作之旅</p>
              <p style={{ fontSize: 13, opacity: 0.6 }}>描述你想生成的图片或视频</p>
            </div>
          )}
          {messages.map((msg) => (
            <div key={msg.id} className={`chat-msg ${msg.role}`}>
              <div className="chat-msg-avatar">
                <AvatarView value={msg.role === "user" ? "👤" : "🎨"} />
              </div>
              <div className="chat-msg-body">
                <div className="chat-msg-name">
                  {msg.role === "user" ? "你" : "Studio"}
                </div>
                <div className="chat-bubble">
                  {msg.content ? (
                    <Markdown content={msg.content} />
                  ) : (
                    <div className="chat-bubble chat-thinking">
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                      <span className="chat-dot" />
                    </div>
                  )}
                </div>
                {/* 生成的图片 */}
                {msg.images && msg.images.length > 0 && (
                  <div className="chat-media-grid">
                    {msg.images.map((url, i) => (
                      <img key={i} src={url} alt={`生成图 ${i + 1}`} className="chat-media-image" />
                    ))}
                  </div>
                )}
                {/* 生成的视频 */}
                {msg.videos && msg.videos.length > 0 && (
                  <div className="chat-media-grid">
                    {msg.videos.map((url, i) => (
                      <video key={i} src={url} controls className="chat-media-video" />
                    ))}
                  </div>
                )}
                {/* 工具调用 */}
                {msg.tools && msg.tools.length > 0 && (
                  <div className="chat-tools">
                    {msg.tools.map((t, i) => (
                      <div key={i} className="chat-tool-chip">
                        🔧 {t.name === "image_generate" ? "生成图片" : 
                            t.name === "video_generate" ? "生成视频" : 
                            t.name === "prompt_enhance" ? "优化提示词" : t.name}
                      </div>
                    ))}
                  </div>
                )}
              </div>
            </div>
          ))}
        </div>

        {/* 输入区 - 复用面板 composer 样式 */}
        <div className="chat-composer">
          <textarea
            value={text}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter" && !e.shiftKey) {
                e.preventDefault();
                send();
              }
            }}
            placeholder={mode === "image" ? "描述你想生成的图片..." : "描述你想生成的视频..."}
            disabled={sending}
            className="chat-composer-input"
            rows={2}
          />
          <button
            onClick={send}
            disabled={sending || !text.trim()}
            className="chat-composer-send"
          >
            {sending ? "生成中..." : <ArrowForwardIcon size={20} />}
          </button>
        </div>
      </div>
    </div>
  );
}
