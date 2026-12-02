// Studio 创作页——简化版，去掉独立部署的登录/主题逻辑，
// 复用面板的认证和布局，只保留核心的对话+出图功能。

import { useEffect, useRef, useState } from "react";
import { useStudio } from "../StudioContext";
import { fmtCents, streamChat, type ChatMessage, type ChatSession, type LlmProfileInfo, type ProviderInfo } from "../studioApi";

interface DisplayMessage {
  id: string;
  role: "user" | "assistant";
  content: string;
  reasoning?: string;
  tools?: { name: string; result: Record<string, unknown> }[];
}

export default function StudioCreatePage() {
  const { api } = useStudio();

  const [sessions, setSessions] = useState<ChatSession[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [messages, setMessages] = useState<DisplayMessage[]>([]);
  const [text, setText] = useState("");
  const [sending, setSending] = useState(false);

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
      // 默认选第一个已配置的服务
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
      const arr = JSON.parse(raw);
      return Array.isArray(arr) ? arr : [];
    } catch {
      return [];
    }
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
              setMessages((prev) => {
                const last = prev[prev.length - 1];
                if (last?.role === "assistant") {
                  const tools = last.tools ?? [];
                  return [...prev.slice(0, -1), { ...last, tools: [...tools, d.tool as { name: string; result: Record<string, unknown> }] }];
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
            return [...prev.slice(0, -1), { ...last, content: `错误：${(err as Error).message}` }];
          }
          return prev;
        });
      }
    } finally {
      setSending(false);
      loadSessions(); // 刷新会话列表
    }
  };

  const newSession = async () => {
    try {
      const res = await api.post<{ id: string }>("chat/conversations", { title: "新对话" });
      setSessionId(res.id);
      setMessages([]);
      loadSessions();
    } catch { /* 忽略 */ }
  };

  return (
    <div style={{ display: "flex", height: "100%" }}>
      {/* 左侧会话列表 */}
      <div style={{
        width: 220,
        borderRight: "1px solid var(--monet-outline-variant, #ccc)",
        display: "flex",
        flexDirection: "column",
      }}>
        <button
          onClick={newSession}
          style={{
            margin: 8,
            padding: "8px 12px",
            background: "var(--monet-primary)",
            color: "#fff",
            border: "none",
            borderRadius: 4,
            cursor: "pointer",
          }}
        >
          + 新对话
        </button>
        <div style={{ flex: 1, overflow: "auto" }}>
          {sessions.map((s) => (
            <div
              key={s.id}
              onClick={() => setSessionId(s.id)}
              style={{
                padding: "8px 12px",
                cursor: "pointer",
                background: s.id === sessionId ? "var(--monet-primary-container, rgba(0,0,0,0.05))" : "transparent",
                borderLeft: s.id === sessionId ? "3px solid var(--monet-primary)" : "3px solid transparent",
                fontSize: 13,
              }}
            >
              {s.title || "未命名对话"}
            </div>
          ))}
        </div>
      </div>

      {/* 右侧对话区 */}
      <div style={{ flex: 1, display: "flex", flexDirection: "column", minHeight: 0 }}>
        {/* 模型选择栏 */}
        <div style={{
          padding: "8px 16px",
          borderBottom: "1px solid var(--monet-outline-variant, #ccc)",
          display: "flex",
          gap: 8,
          fontSize: 13,
        }}>
          <select
            value={llmService}
            onChange={(e) => setLlmService(e.target.value)}
            style={{ padding: "4px 8px" }}
          >
            {services.map((s) => (
              <option key={s.id} value={s.id}>{s.label}</option>
            ))}
          </select>
          <select
            value={mediaPick}
            onChange={(e) => setMediaPick(e.target.value)}
            style={{ padding: "4px 8px" }}
          >
            <option value="">默认媒体模型</option>
            {providers.flatMap((p) =>
              p.models.map((m) => (
                <option key={`${p.id}|${m.id}`} value={`${p.id}|${m.id}`}>
                  {p.label} / {m.label}
                </option>
              ))
            )}
          </select>
        </div>

        {/* 消息列表 */}
        <div ref={scrollRef} style={{ flex: 1, overflow: "auto", padding: 16 }}>
          {messages.map((msg) => (
            <div key={msg.id} style={{ marginBottom: 16 }}>
              <div style={{
                fontWeight: 600,
                fontSize: 12,
                color: msg.role === "user" ? "var(--monet-primary)" : "var(--monet-on-surface)",
                marginBottom: 4,
              }}>
                {msg.role === "user" ? "你" : "Studio"}
              </div>
              <div style={{
                padding: "8px 12px",
                background: msg.role === "user" ? "var(--monet-primary-container, #e3f2fd)" : "var(--monet-surface-container, #f5f5f5)",
                borderRadius: 8,
                whiteSpace: "pre-wrap",
              }}>
                {msg.content || "(思考中...)"}
              </div>
              {msg.tools && msg.tools.length > 0 && (
                <div style={{ marginTop: 4, fontSize: 12, color: "var(--monet-on-surface-variant)" }}>
                  {msg.tools.map((t, i) => (
                    <div key={i}>🔧 {t.name}</div>
                  ))}
                </div>
              )}
            </div>
          ))}
        </div>

        {/* 输入框 */}
        <div style={{
          padding: 16,
          borderTop: "1px solid var(--monet-outline-variant, #ccc)",
          display: "flex",
          gap: 8,
        }}>
          <input
            value={text}
            onChange={(e) => setText(e.target.value)}
            onKeyDown={(e) => { if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); send(); } }}
            placeholder="描述你想生成的内容..."
            disabled={sending}
            style={{
              flex: 1,
              padding: "8px 12px",
              border: "1px solid var(--monet-outline-variant, #ccc)",
              borderRadius: 4,
              fontSize: 14,
            }}
          />
          <button
            onClick={send}
            disabled={sending || !text.trim()}
            style={{
              padding: "8px 16px",
              background: "var(--monet-primary)",
              color: "#fff",
              border: "none",
              borderRadius: 4,
              cursor: sending ? "not-allowed" : "pointer",
              opacity: sending || !text.trim() ? 0.5 : 1,
            }}
          >
            {sending ? "发送中..." : "发送"}
          </button>
        </div>
      </div>
    </div>
  );
}
