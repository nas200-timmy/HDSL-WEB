import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useNavigate, useParams } from "react-router-dom";
import { chatApi } from "../api";
import type { ChatMessage, ChatNode, ChatSession, ChatSessionSummary } from "../api/types";
import { useAsync } from "../lib/hooks";
import { useEvents } from "../state/events";
import { useToast } from "../state/toast";
import { errorMessage } from "../lib/http";
import { timeAgo } from "../lib/format";
import { Badge, Button, EmptyState, IconButton, Spinner } from "../components/ui";
import { Icon } from "../components/Icon";
import { Markdown } from "../components/Markdown";

interface PendingTurn {
  turnId: string;
  content: string;
  reasoning: string;
}

interface Attachment {
  id: string;
  name: string;
  size?: number;
  kind?: string;
}

export function ChatPage() {
  const { sessionId } = useParams();
  const navigate = useNavigate();
  const toast = useToast();
  const { onChat } = useEvents();
  const [pending, setPending] = useState<PendingTurn | null>(null);
  const [input, setInput] = useState("");
  const [attachments, setAttachments] = useState<Attachment[]>([]);
  const [sending, setSending] = useState(false);
  const [creating, setCreating] = useState(false);
  const [searchEnabled, setSearchEnabled] = useState(false);
  const [searchAvailable, setSearchAvailable] = useState(false);
  const scrollRef = useRef<HTMLDivElement | null>(null);
  const fileRef = useRef<HTMLInputElement | null>(null);

  const sessions = useAsync(() => chatApi.sessions().then((r) => r.sessions), []);
  const session = useAsync<ChatSession>(
    () => (sessionId ? chatApi.session(sessionId) : Promise.resolve(null as unknown as ChatSession)),
    [sessionId],
  );
  const status = useAsync(() => chatApi.searchStatus(), []);

  useEffect(() => {
    if (status.data) setSearchAvailable(Boolean(status.data.configured ?? status.data.available ?? false));
  }, [status.data]);

  useEffect(() => {
    if (!sessionId && (sessions.data ?? []).length > 0) {
      navigate(`/chat/${encodeURIComponent((sessions.data ?? [])[0].id)}`, { replace: true });
    }
  }, [sessionId, sessions.data, navigate]);

  const reloadAll = useCallback(async () => {
    await sessions.refresh();
    if (sessionId) await session.refresh();
  }, [sessions.refresh, session.refresh, sessionId]);

  useEffect(() => {
    if (!sessionId) return;
    setPending(null);
    setAttachments([]);
  }, [sessionId]);

  useEffect(
    () =>
      onChat((event) => {
        const type = String(event.type ?? "");
        const eventSession = String(event.sessionId ?? "");
        if (eventSession && eventSession !== sessionId) {
          if (type === "chat-sessions-changed") void sessions.refresh();
          return;
        }
        if (type === "chat-turn-started") {
          const turnId = String(event.turnId ?? "");
          setPending((current) => current ?? { turnId, content: "", reasoning: "" });
          return;
        }
        if (type === "chat-delta") {
          const text = String(event.text ?? "");
          setPending((current) => (current ? { ...current, content: current.content + text } : { turnId: "", content: text, reasoning: "" }));
          return;
        }
        if (type === "chat-reasoning") {
          const text = String(event.text ?? "");
          setPending((current) => (current ? { ...current, reasoning: current.reasoning + text } : { turnId: "", content: "", reasoning: text }));
          return;
        }
        if (type === "chat-error") {
          const message = String(event.message ?? event.error ?? "生成失败");
          setPending(null);
          setSending(false);
          toast.push(message, "error");
          void reloadAll();
          return;
        }
        if (type === "chat-turn-finished") {
          setPending(null);
          setSending(false);
          void reloadAll();
          return;
        }
        if (type === "chat-sessions-changed" || type === "chat-title") {
          void sessions.refresh();
        }
      }),
    [onChat, sessionId, reloadAll, sessions.refresh, toast],
  );

  const messages = useMemo(() => flatten(session.data), [session.data]);

  useEffect(() => {
    const box = scrollRef.current;
    if (box) box.scrollTop = box.scrollHeight;
  }, [messages, pending]);

  const createSession = async (): Promise<void> => {
    setCreating(true);
    try {
      const created = await chatApi.createSession({ assistantId: "default" });
      await sessions.refresh();
      navigate(`/chat/${encodeURIComponent(created.id)}`);
    } catch (error) {
      toast.push(errorMessage(error), "error");
    } finally {
      setCreating(false);
    }
  };

  const deleteSession = async (id: string): Promise<void> => {
    if (!window.confirm("删除这个会话？消息与附件会一起删除。")) return;
    try {
      await chatApi.deleteSession(id);
      await sessions.refresh();
      if (id === sessionId) navigate("/chat");
      toast.push("会话已删除", "success");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  };

  const upload = async (file: File): Promise<void> => {
    if (!sessionId) return;
    try {
      const answer = await chatApi.uploadAttachment(sessionId, file);
      const attachment: Attachment = {
        id: String(answer.id ?? ""),
        name: String(answer.name ?? file.name),
        size: typeof answer.size === "number" ? answer.size : file.size,
        kind: typeof answer.kind === "string" ? answer.kind : undefined,
      };
      if (attachment.id) setAttachments((current) => [...current, attachment]);
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  };

  const send = async (): Promise<void> => {
    if (!sessionId || sending) return;
    const text = input.trim();
    if (!text && attachments.length === 0) return;
    setSending(true);
    setInput("");
    const sentAttachments = attachments;
    setAttachments([]);
    try {
      const outcome = await chatApi.send(sessionId, {
        text,
        attachments: sentAttachments.map((item) => item.id),
        search: searchEnabled && searchAvailable,
      });
      setPending({ turnId: String(outcome.turnId ?? ""), content: "", reasoning: "" });
      await session.refresh();
    } catch (error) {
      toast.push(errorMessage(error), "error");
      setSending(false);
      setInput(text);
      setAttachments(sentAttachments);
    }
  };

  const stop = async (): Promise<void> => {
    if (!pending?.turnId) return;
    try {
      await chatApi.cancelTurn(pending.turnId);
      toast.push("已请求停止生成", "info");
    } catch (error) {
      toast.push(errorMessage(error), "error");
    }
  };

  const list = sessions.data ?? [];

  return (
    <div className="chat-layout">
      <aside className="chat-sessions">
        <div className="chat-sessions-head">
          <strong>会话</strong>
          <Button variant="tonal" size="sm" icon="plus" loading={creating} onClick={() => void createSession()}>新建</Button>
        </div>
        {sessions.loading && !sessions.data ? (
          <Spinner />
        ) : sessions.error ? (
          <EmptyState icon="error" title="会话读取失败" description={sessions.error} />
        ) : list.length === 0 ? (
          <EmptyState icon="chat" title="还没有会话" description="新建一个会话开始聊天。" />
        ) : (
          <ul className="chat-session-list">
            {list.map((item: ChatSessionSummary) => (
              <li key={item.id} className={item.id === sessionId ? "active" : ""}>
                <button type="button" className="chat-session-main" onClick={() => navigate(`/chat/${encodeURIComponent(item.id)}`)}>
                  <span className="chat-session-title">{item.title || "新会话"}</span>
                  <span className="chat-session-sub">
                    {item.messageCount != null ? `${item.messageCount} 条` : "—"} · {timeAgo(item.updatedAt)}
                  </span>
                </button>
                <IconButton icon="trash" label="删除会话" onClick={() => void deleteSession(item.id)} />
              </li>
            ))}
          </ul>
        )}
      </aside>

      <section className="chat-main">
        {!sessionId ? (
          <EmptyState
            icon="chat"
            title="面板聊天"
            description="会话、附件、联网搜索与流式输出都走面板自己的账户。"
            action={<Button variant="primary" icon="plus" onClick={() => void createSession()}>新建会话</Button>}
          />
        ) : session.loading && !session.data ? (
          <Spinner label="读取会话…" />
        ) : session.error ? (
          <EmptyState icon="error" title="会话读取失败" description={session.error} action={<Button onClick={() => void session.refresh()}>重试</Button>} />
        ) : (
          <>
            <header className="chat-head">
              <div>
                <h2>{session.data?.title || "新会话"}</h2>
                <p>
                  {session.data?.model ?? "默认模型"} · {session.data?.account ?? "默认账户"}
                  {session.data?.streaming && <Badge tone="accent" dot>生成中</Badge>}
                </p>
              </div>
              <div className="chat-head-actions">
                <Button variant="ghost" size="sm" icon="refresh" onClick={() => void reloadAll()}>刷新</Button>
              </div>
            </header>

            <div className="chat-scroll" ref={scrollRef}>
              {messages.length === 0 && !pending && (
                <EmptyState icon="spark" title="开始对话" description="输入消息，token 会通过面板的事件流逐段返回。" />
              )}
              {messages.map((entry, index) => (
                <MessageBubble
                  key={entry.message.id || `${entry.message.nodeId}-${index}`}
                  message={entry.message}
                  role={entry.role}
                />
              ))}
              {pending && (
                <div className="bubble assistant streaming">
                  <div className="bubble-role"><Icon name="spark" size={15} /> 助手</div>
                  {pending.reasoning && <div className="bubble-reasoning">{pending.reasoning}</div>}
                  {pending.content ? <Markdown>{pending.content}</Markdown> : <span className="typing"><span /><span /><span /></span>}
                </div>
              )}
            </div>

            <div className="composer">
              {attachments.length > 0 && (
                <div className="attachment-row">
                  {attachments.map((attachment) => (
                    <span key={attachment.id} className="attachment-chip">
                      <Icon name="link" size={14} />
                      {attachment.name}
                      <button type="button" onClick={() => setAttachments((current) => current.filter((item) => item.id !== attachment.id))}>
                        <Icon name="close" size={13} />
                      </button>
                    </span>
                  ))}
                </div>
              )}
              <div className="composer-box">
                <textarea
                  className="composer-input"
                  value={input}
                  placeholder="发送消息…（Enter 发送，Shift+Enter 换行）"
                  rows={2}
                  onChange={(event) => setInput(event.target.value)}
                  onKeyDown={(event) => {
                    if (event.key === "Enter" && !event.shiftKey) {
                      event.preventDefault();
                      void send();
                    }
                  }}
                />
                <div className="composer-tools">
                  <input
                    ref={fileRef}
                    type="file"
                    hidden
                    onChange={(event) => {
                      const file = event.target.files?.[0];
                      if (file) void upload(file);
                      event.target.value = "";
                    }}
                  />
                  <IconButton icon="link" label="添加附件" onClick={() => fileRef.current?.click()} />
                  <button
                    type="button"
                    className={`toggle-chip ${searchEnabled ? "on" : ""}`}
                    disabled={!searchAvailable}
                    title={searchAvailable ? "本轮开启联网搜索" : "搜索提供方未配置"}
                    onClick={() => setSearchEnabled((value) => !value)}
                  >
                    <Icon name="search" size={15} />
                    联网搜索
                  </button>
                  <span className="composer-hint">Enter 发送 · Shift+Enter 换行</span>
                  {pending ? (
                    <Button variant="danger" size="sm" icon="stop" onClick={() => void stop()}>停止</Button>
                  ) : (
                    <Button variant="primary" size="sm" icon="send" loading={sending} onClick={() => void send()}>发送</Button>
                  )}
                </div>
              </div>
            </div>
          </>
        )}
      </section>
    </div>
  );
}

interface ChatEntry {
  message: ChatMessage;
  role: string;
}

function flatten(session: ChatSession | null | undefined): ChatEntry[] {
  if (!session?.nodes) return [];
  const output: ChatEntry[] = [];
  for (const node of [...session.nodes].sort((a, b) => a.ordinal - b.ordinal)) {
    const message = activeVariant(node);
    if (message.content || message.reasoning) output.push({ message, role: node.role });
  }
  return output;
}

function activeVariant(node: ChatNode): ChatMessage {
  if (!node.variants || node.variants.length === 0) {
    return { id: node.id, nodeId: node.id, variantIndex: 0, content: "", reasoning: "" };
  }
  return node.variants.find((message) => message.id === node.activeVariantId) ?? node.variants[node.variants.length - 1];
}

function MessageBubble({ message, role }: { message: ChatMessage; role: string }) {
  const user = role === "user";
  return (
    <div className={`bubble ${user ? "user" : "assistant"}`}>
      <div className="bubble-role">
        <Icon name={user ? "user" : "spark"} size={15} />
        {user ? "你" : "助手"}
        {message.status === "streaming" && <span className="typing small"><span /><span /><span /></span>}
      </div>
      {message.reasoning && <div className="bubble-reasoning">{message.reasoning}</div>}
      <Markdown>{message.content}</Markdown>
      <div className="bubble-foot">
        {timeAgo(message.createdAt)}
        {message.variantIndex > 0 && <span>变体 {message.variantIndex + 1}</span>}
      </div>
    </div>
  );
}
