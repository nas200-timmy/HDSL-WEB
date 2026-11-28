// ---------------------------------------------------------------------------
// Panel chat (docs/chat.md). REST carries commands and history; token deltas
// arrive on /ws topic chat:<sessionId>. One active turn per session; both
// regenerate modes and in-composer editing are implemented.
// ---------------------------------------------------------------------------

import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { api } from "../api";
import { Icon } from "../icons";
import type {
  ChatAssistant,
  ChatNode,
  ChatOutcome,
  ChatSession,
  ChatSessionSummary,
} from "../types";
import { ConfirmDialog, Dialog, Hint, MoreButton, Tag, useToast } from "../ui";
import { Markdown, CopyButton } from "../components/Markdown";
import { wsClient, type WsEvent } from "../ws";

export default function ChatPage() {
  const toast = useToast();
  const [assistants, setAssistants] = useState<ChatAssistant[]>([]);
  const [assistantId, setAssistantId] = useState("default");
  const [sessions, setSessions] = useState<ChatSessionSummary[]>([]);
  const [sessionId, setSessionId] = useState<string | null>(null);
  const [managing, setManaging] = useState(false);
  const [drawer, setDrawer] = useState(false);

  const loadAssistants = useCallback(() => {
    api<{ assistants: ChatAssistant[] }>("/api/chat/assistants")
      .then((body) => setAssistants(body.assistants ?? []))
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [toast]);

  const loadSessions = useCallback(
    (assistant: string) => {
      api<{ sessions: ChatSessionSummary[] }>(`/api/chat/sessions?assistant=${encodeURIComponent(assistant)}`)
        .then((body) => setSessions(body.sessions ?? []))
        .catch(() => setSessions([]));
    },
    [],
  );

  useEffect(loadAssistants, [loadAssistants]);
  useEffect(() => loadSessions(assistantId), [assistantId, loadSessions]);

  const createSession = async () => {
    try {
      const created = await api<ChatSession>("/api/chat/sessions", { body: { assistantId } });
      loadSessions(assistantId);
      setSessionId(created.id);
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  return (
    <div className="chat-layout">
      <aside className={`chat-sidebar${drawer ? " open" : ""}`}>
        <div className="chat-sidebar-head">
          <select
            className="input"
            value={assistantId}
            onChange={(event) => {
              setAssistantId(event.target.value);
              setSessionId(null);
            }}
            style={{ flex: 1 }}
          >
            {assistants.map((assistant) => (
              <option key={assistant.id} value={assistant.id}>{assistant.name}</option>
            ))}
          </select>
          <button className="icon-btn" title="管理助手" onClick={() => setManaging(true)}>
            <Icon name="PERSON" size={20} />
          </button>
        </div>
        <div className="chat-sidebar-head">
          <button className="btn-raised" style={{ flex: 1 }} onClick={() => void createSession()}>
            <span style={{ marginRight: 4 }}><Icon name="ADD" size={16} /></span>新会话
          </button>
        </div>
        <div className="chat-sessions">
          {sessions.map((session) => (
            <button
              key={session.id}
              className={`chat-session-item${session.id === sessionId ? " active" : ""}`}
              onClick={() => {
                setSessionId(session.id);
                setDrawer(false);
              }}
            >
              <div className="row-text">
                <div className="side-title">{session.title}</div>
                <div className="side-subtitle">
                  {session.model ?? ""} · {session.messageCount} 条 · {new Date(session.updatedAt).toLocaleDateString()}
                </div>
              </div>
            </button>
          ))}
          {sessions.length === 0 && <div className="empty-state" style={{ fontSize: 13 }}>没有会话</div>}
        </div>
      </aside>
      <div className="chat-main">
        {sessionId == null ? (
          <div className="chat-empty">
            <Icon name="CHAT" size={48} />
            <div>选择一个会话，或新建一个</div>
            <button className="btn-border" onClick={() => setDrawer(true)}>会话列表</button>
          </div>
        ) : (
          <SessionView
            key={sessionId}
            sessionId={sessionId}
            assistant={assistants.find((item) => item.id === assistantId)}
            onDeleted={() => {
              setSessionId(null);
              loadSessions(assistantId);
            }}
            onChanged={() => loadSessions(assistantId)}
            onOpenDrawer={() => setDrawer(true)}
          />
        )}
      </div>
      {managing && (
        <AssistantManager
          assistants={assistants}
          onClose={() => setManaging(false)}
          onChanged={loadAssistants}
        />
      )}
    </div>
  );
}

// ------------------------------------------------------------------ session --

interface StreamState {
  turnId: string;
  messageId: string;
  text: string;
  reasoning: string;
}

function SessionView({
  sessionId,
  assistant,
  onDeleted,
  onChanged,
  onOpenDrawer,
}: {
  sessionId: string;
  assistant?: ChatAssistant;
  onDeleted: () => void;
  onChanged: () => void;
  onOpenDrawer: () => void;
}) {
  const toast = useToast();
  const [session, setSession] = useState<ChatSession | null>(null);
  const [stream, setStream] = useState<StreamState | null>(null);
  const [input, setInput] = useState("");
  const [attachments, setAttachments] = useState<{ id: string; name: string }[]>([]);
  const [editing, setEditing] = useState<{ nodeId: string } | null>(null);
  const [renaming, setRenaming] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const bottomRef = useRef<HTMLDivElement>(null);
  const streamRef = useRef<StreamState | null>(null);
  const followRef = useRef(true);

  const load = useCallback(() => {
    api<ChatSession>(`/api/chat/sessions/${encodeURIComponent(sessionId)}`)
      .then(setSession)
      .catch((error) => toast(error instanceof Error ? error.message : String(error), true));
  }, [sessionId, toast]);

  useEffect(load, [load]);

  // Stream events: only the current turn counts (late deltas are dropped).
  // Chat events travel on the encrypted channel; the decrypted payload carries
  // sessionId but not necessarily a topic field, so filter by sessionId.
  useEffect(() => {
    wsClient.enableChatChannel();
    const offAny = wsClient.onAny((event: WsEvent) => {
      if (typeof event.sessionId !== "string" || event.sessionId !== sessionId) return;
      const type = typeof event.type === "string" ? event.type : "";
      const turnId = typeof event.turnId === "string" ? event.turnId : "";
      if (type === "chat-turn-started") {
        const next: StreamState = {
          turnId,
          messageId: typeof event.messageId === "string" ? event.messageId : "",
          text: "",
          reasoning: "",
        };
        streamRef.current = next;
        setStream(next);
      } else if (type === "chat-delta" && streamRef.current?.turnId === turnId) {
        const next = { ...streamRef.current, text: streamRef.current.text + String(event.text ?? "") };
        streamRef.current = next;
        setStream(next);
      } else if (type === "chat-reasoning" && streamRef.current?.turnId === turnId) {
        const next = { ...streamRef.current, reasoning: streamRef.current.reasoning + String(event.text ?? "") };
        streamRef.current = next;
        setStream(next);
      } else if (type === "chat-turn-finished" || type === "chat-error") {
        streamRef.current = null;
        setStream(null);
        load();
        onChanged();
        if (type === "chat-error") {
          toast(String(event.message ?? "生成失败"), true);
        }
      }
    });
    return offAny;
  }, [sessionId, load, onChanged, toast]);

  useEffect(() => {
    if (followRef.current) bottomRef.current?.scrollIntoView({ behavior: "auto" });
  }, [session, stream]);

  const send = async (text: string) => {
    if (!text.trim() && attachments.length === 0) return;
    setInput("");
    setEditing(null);
    try {
      await api<ChatOutcome>(`/api/chat/sessions/${encodeURIComponent(sessionId)}/messages`, {
        body: {
          text,
          attachments: attachments.map((item) => item.id),
          requestId: crypto.randomUUID(),
        },
      });
      setAttachments([]);
      load();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const stop = async () => {
    if (!stream) return;
    try {
      await api(`/api/chat/turns/${encodeURIComponent(stream.turnId)}/cancel`, { body: {} });
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const regenerate = async (nodeId: string, mode: "in_place" | "truncate_after") => {
    try {
      await api(`/api/chat/sessions/${encodeURIComponent(sessionId)}/regenerate`, {
        body: { nodeId, mode, requestId: crypto.randomUUID() },
      });
      load();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const saveEdit = async (nodeId: string, text: string) => {
    try {
      await api(`/api/chat/sessions/${encodeURIComponent(sessionId)}/edit`, {
        body: { nodeId, text, requestId: crypto.randomUUID() },
      });
      setEditing(null);
      load();
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const upload = async (file: File) => {
    const form = new FormData();
    form.set("file", file);
    try {
      const result = await api<{ id: string; name: string }>(
        `/api/chat/attachments?sessionId=${encodeURIComponent(sessionId)}`,
        { form },
      );
      setAttachments((list) => [...list, { id: result.id, name: result.name }]);
    } catch (error) {
      toast(error instanceof Error ? error.message : String(error), true);
    }
  };

  const nodes = session?.nodes ?? [];

  return (
    <>
      <div className="chat-head">
        <button className="icon-btn mobile-drawer" onClick={onOpenDrawer}>
          <Icon name="MENU" size={20} />
        </button>
        <div className="chat-title">{session?.title ?? "…"}</div>
        {assistant && <Tag>{assistant.name}</Tag>}
        <MoreButton
          items={[
            { label: "重命名", icon: "EDIT", onClick: () => setRenaming(true) },
            {
              label: "导出", icon: "DOWNLOAD",
              onClick: () => window.open(`/api/chat/sessions/${encodeURIComponent(sessionId)}/export`, "_blank"),
            },
            { label: "删除会话", icon: "DELETE_FOREVER", danger: true, onClick: () => setDeleting(true) },
          ]}
        />
      </div>
      <div
        className="chat-messages"
        onScroll={(event) => {
          const el = event.currentTarget;
          followRef.current = el.scrollHeight - el.scrollTop - el.clientHeight < 60;
        }}
      >
        {nodes.map((node) => (
          <NodeView
            key={node.id}
            node={node}
            streaming={stream != null && node.role === "assistant" && isStreamingNode(node, stream)}
            onRegenerate={regenerate}
            onEdit={(nodeId, text) => {
              setEditing({ nodeId });
              setInput(text);
            }}
            onDelete={async () => {
              try {
                await api(
                  `/api/chat/sessions/${encodeURIComponent(sessionId)}/nodes/${encodeURIComponent(node.id)}`,
                  { method: "DELETE" },
                );
                load();
              } catch (error) {
                toast(error instanceof Error ? error.message : String(error), true);
              }
            }}
            onVariant={async (messageId) => {
              try {
                await api(
                  `/api/chat/sessions/${encodeURIComponent(sessionId)}/nodes/${encodeURIComponent(node.id)}/variant`,
                  { body: { messageId } },
                );
                load();
              } catch (error) {
                toast(error instanceof Error ? error.message : String(error), true);
              }
            }}
          />
        ))}
        {stream && (
          <div className="msg-row assistant">
            <div className="msg-avatar"><Icon name="PERSON" size={16} /></div>
            <div className="msg-body">
              <div className="msg-bubble">
                {stream.reasoning && <ReasoningBlock text={stream.reasoning} streaming />}
                {stream.text ? (
                  <>
                    <Markdown content={stream.text} />
                    <span className="cursor-blink">&nbsp;</span>
                  </>
                ) : (
                  <div className="stream-dots"><span /><span /><span /></div>
                )}
              </div>
            </div>
          </div>
        )}
        <div ref={bottomRef} />
      </div>
      {editing && <Hint kind="info">编辑中——Enter 保存并重新生成后续回复，Esc 取消。</Hint>}
      <div className="chat-composer">
        {attachments.length > 0 && (
          <div style={{ display: "flex", gap: 6, flexWrap: "wrap" }}>
            {attachments.map((item) => (
              <span key={item.id} className="tag">
                {item.name}
                <button className="icon-btn" style={{ width: 16, height: 16 }} onClick={() => setAttachments((list) => list.filter((a) => a.id !== item.id))}>
                  <Icon name="CLOSE" size={12} />
                </button>
              </span>
            ))}
          </div>
        )}
        <div className="composer-row">
          <label className="icon-btn" title="附件">
            <Icon name="CONTENT_PASTE" size={20} />
            <input
              type="file"
              hidden
              onChange={(event) => {
                const file = event.target.files?.[0];
                if (file) void upload(file);
                event.target.value = "";
              }}
            />
          </label>
          <textarea
            className="input"
            rows={2}
            placeholder="输入消息，Enter 发送，Shift+Enter 换行"
            value={input}
            onChange={(event) => setInput(event.target.value)}
            onKeyDown={(event) => {
              if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
                event.preventDefault();
                if (editing) {
                  void saveEdit(editing.nodeId, input);
                } else if (!stream) {
                  void send(input);
                }
              } else if (event.key === "Escape" && editing) {
                setEditing(null);
                setInput("");
              }
            }}
          />
          {stream ? (
            <button className="icon-btn danger big" title="停止" onClick={() => void stop()}>
              <Icon name="CANCEL" size={22} />
            </button>
          ) : (
            <button className="icon-btn primary big" title="发送" onClick={() => void send(input)} disabled={!input.trim() && attachments.length === 0}>
              <Icon name="ARROW_FORWARD" size={22} />
            </button>
          )}
        </div>
      </div>
      {renaming && (
        <Dialog
          title="重命名会话"
          onClose={() => setRenaming(false)}
          actions={[
            { label: "取消", onClick: () => setRenaming(false) },
            {
              label: "保存",
              primary: true,
              onClick: async () => {
                const input = document.getElementById("rename-input") as HTMLInputElement;
                await api(`/api/chat/sessions/${encodeURIComponent(sessionId)}`, {
                  method: "PATCH",
                  body: { title: input.value },
                });
                load();
                onChanged();
                setRenaming(false);
              },
            },
          ]}
        >
          <input id="rename-input" className="input" defaultValue={session?.title ?? ""} autoFocus />
        </Dialog>
      )}
      {deleting && (
        <ConfirmDialog
          title="删除会话"
          message="删除这个会话及其全部消息与附件？"
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(false)}
          onConfirm={async () => {
            await api(`/api/chat/sessions/${encodeURIComponent(sessionId)}`, { method: "DELETE" });
            onDeleted();
          }}
        />
      )}
    </>
  );
}

function isStreamingNode(node: ChatNode, stream: StreamState | null): boolean {
  if (!stream) return false;
  return node.variants.some((variant) => variant.id === stream.messageId);
}

// --------------------------------------------------------------------- node --

function NodeView({
  node,
  streaming,
  onRegenerate,
  onEdit,
  onDelete,
  onVariant,
}: {
  node: ChatNode;
  streaming: boolean;
  onRegenerate: (nodeId: string, mode: "in_place" | "truncate_after") => void;
  onEdit: (nodeId: string, text: string) => void;
  onDelete: () => void;
  onVariant: (messageId: string) => void;
}) {
  const active = useMemo(() => {
    return (
      node.variants.find((variant) => variant.id === node.activeVariantId) ??
      node.variants[node.variants.length - 1]
    );
  }, [node]);
  const index = active ? node.variants.indexOf(active) : 0;
  const user = node.role === "user";
  // While this node's message is the streaming target, hide the stale content.
  const content = streaming ? "" : (active?.content ?? "");
  const reasoning = active?.reasoning ?? "";

  if (!active && !streaming) return null;

  return (
    <div className={`msg-row ${user ? "user" : "assistant"}`}>
      <div className="msg-avatar"><Icon name="PERSON" size={16} /></div>
      <div className="msg-body">
        <div className="msg-bubble">
          {reasoning && <ReasoningBlock text={reasoning} />}
          {streaming ? null : user ? (
            <div style={{ whiteSpace: "pre-wrap" }}>{content}</div>
          ) : (
            <Markdown content={content} />
          )}
          {(active?.attachments ?? []).map((attachment) => (
            <div key={attachment.id} style={{ marginTop: 6 }}>
              {attachment.mime.startsWith("image/") ? (
                <a href={`/api/chat/attachments/${attachment.id}`} target="_blank" rel="noopener noreferrer">
                  <img src={`/api/chat/attachments/${attachment.id}`} alt={attachment.name} style={{ maxWidth: 240, borderRadius: 4 }} />
                </a>
              ) : (
                <a className="tag" href={`/api/chat/attachments/${attachment.id}?download=1`}>
                  {attachment.name}（{attachment.mime}）
                </a>
              )}
            </div>
          ))}
        </div>
        {(active?.sources?.length ?? 0) > 0 && (
          <div style={{ display: "flex", gap: 4, flexWrap: "wrap", marginTop: 4 }}>
            {(active?.sources ?? []).map((source, i) => (
              <a key={i} className="tag" href={source.url} target="_blank" rel="noopener noreferrer">
                {source.site ?? source.title ?? "来源"}
              </a>
            ))}
          </div>
        )}
        {!streaming && (
          <div className="msg-actions">
            <CopyButton text={content} />
            {node.variants.length > 1 && (
              <>
                <button
                  className="icon-btn"
                  title="上一版本"
                  disabled={index <= 0}
                  onClick={() => onVariant(node.variants[index - 1].id!)}
                >
                  <Icon name="KEYBOARD_ARROW_DOWN" size={16} />
                </button>
                <span className="msg-meta">{index + 1}/{node.variants.length}</span>
                <button
                  className="icon-btn"
                  title="下一版本"
                  disabled={index >= node.variants.length - 1}
                  onClick={() => onVariant(node.variants[index + 1].id!)}
                >
                  <Icon name="KEYBOARD_ARROW_UP" size={16} />
                </button>
              </>
            )}
            {!user && (
              <button className="icon-btn" title="重新生成当前回复（后续仍基于旧回复）" onClick={() => onRegenerate(node.id, "in_place")}>
                <Icon name="REDO" size={16} />
              </button>
            )}
            <button className="icon-btn" title="从这里重新生成（丢弃后续）" onClick={() => onRegenerate(node.id, "truncate_after")}>
              <Icon name="RESTORE" size={16} />
            </button>
            {user && (
              <button className="icon-btn" title="编辑" onClick={() => onEdit(node.id, content)}>
                <Icon name="EDIT" size={16} />
              </button>
            )}
            <button className="icon-btn danger" title="删除" onClick={onDelete}>
              <Icon name="DELETE" size={16} />
            </button>
            {active?.usage?.input != null && (
              <span className="msg-meta">in {active.usage.input} · out {active.usage.output ?? "—"}</span>
            )}
            {active?.editedAt && <span className="msg-meta">已编辑</span>}
            {active?.status === "stopped" && <span className="msg-meta">已停止</span>}
            {active?.status === "error" && <span className="msg-meta">生成失败</span>}
          </div>
        )}
      </div>
    </div>
  );
}

function ReasoningBlock({ text, streaming }: { text: string; streaming?: boolean }) {
  const [open, setOpen] = useState(Boolean(streaming));
  return (
    <div className="msg-reasoning">
      <button className="btn-text" style={{ padding: "0 6px", fontSize: 12 }} onClick={() => setOpen((value) => !value)}>
        思考（{text.length} 字）{open ? "· 收起" : "· 展开"}
      </button>
      {open && <div>{text}</div>}
    </div>
  );
}

// ---------------------------------------------------------------- assistants --

function AssistantManager({
  assistants,
  onClose,
  onChanged,
}: {
  assistants: ChatAssistant[];
  onClose: () => void;
  onChanged: () => void;
}) {
  const [editing, setEditing] = useState<ChatAssistant | "new" | null>(null);
  const [deleting, setDeleting] = useState<ChatAssistant | null>(null);
  return (
    <Dialog title="管理助手" onClose={onClose} width={520} actions={[{ label: "关闭", onClick: onClose }]}>
      <div className="list-body" style={{ maxHeight: 320 }}>
        {assistants.map((assistant) => (
          <div className="list-row" key={assistant.id}>
            <div className="msg-avatar">{assistant.avatar && !assistant.avatar.startsWith("img:") ? assistant.avatar : <Icon name="PERSON" size={16} />}</div>
            <div className="row-text">
              <div className="row-title">
                {assistant.name} {assistant.builtin && <Tag>内置</Tag>}
              </div>
              <div className="row-sub">{assistant.description ?? assistant.model ?? ""}</div>
            </div>
            <button className="btn-border" onClick={() => setEditing(assistant)}>编辑</button>
            {!assistant.builtin && (
              <button className="btn-border" style={{ color: "var(--monet-error)" }} onClick={() => setDeleting(assistant)}>
                删除
              </button>
            )}
          </div>
        ))}
      </div>
      <div style={{ paddingTop: 8 }}>
        <button className="btn-raised" onClick={() => setEditing("new")}>新建助手</button>
      </div>
      {editing && (
        <AssistantDialog
          assistant={editing === "new" ? null : editing}
          onClose={() => setEditing(null)}
          onSaved={() => {
            setEditing(null);
            onChanged();
          }}
        />
      )}
      {deleting && (
        <ConfirmDialog
          title="删除助手"
          message={`删除「${deleting.name}」？它的会话会迁移到默认助手。`}
          confirmLabel="删除"
          danger
          onClose={() => setDeleting(null)}
          onConfirm={async () => {
            await api(`/api/chat/assistants/${encodeURIComponent(deleting.id)}`, { method: "DELETE" });
            onChanged();
            setDeleting(null);
          }}
        />
      )}
    </Dialog>
  );
}

function AssistantDialog({ assistant, onClose, onSaved }: { assistant: ChatAssistant | null; onClose: () => void; onSaved: () => void }) {
  const toast = useToast();
  const [name, setName] = useState(assistant?.name ?? "");
  const [avatar, setAvatar] = useState(assistant?.avatar ?? "");
  const [description, setDescription] = useState(assistant?.description ?? "");
  const [systemPrompt, setSystemPrompt] = useState(assistant?.systemPrompt ?? "");
  const [opening, setOpening] = useState(assistant?.openingMessage ?? "");
  const [busy, setBusy] = useState(false);
  return (
    <Dialog
      title={assistant ? `编辑 · ${assistant.name}` : "新建助手"}
      onClose={onClose}
      actions={[
        { label: "取消", onClick: onClose },
        {
          label: "保存",
          primary: true,
          disabled: busy || !name.trim(),
          onClick: async () => {
            setBusy(true);
            try {
              const body = {
                name: name.trim(),
                avatar: avatar.trim() || undefined,
                description: description.trim() || undefined,
                systemPrompt,
                openingMessage: opening.trim() || undefined,
              };
              if (assistant) {
                await api(`/api/chat/assistants/${encodeURIComponent(assistant.id)}`, { method: "PATCH", body });
              } else {
                await api("/api/chat/assistants", { body });
              }
              toast("已保存");
              onSaved();
            } catch (error) {
              toast(error instanceof Error ? error.message : String(error), true);
            } finally {
              setBusy(false);
            }
          },
        },
      ]}
    >
      <div className="comp-label" style={{ marginBottom: 4 }}>名称</div>
      <input className="input" value={name} onChange={(event) => setName(event.target.value)} style={{ marginBottom: 8 }} />
      <div className="comp-label" style={{ marginBottom: 4 }}>Emoji 头像</div>
      <input className="input" value={avatar} onChange={(event) => setAvatar(event.target.value)} placeholder="🤖" style={{ marginBottom: 8 }} />
      <div className="comp-label" style={{ marginBottom: 4 }}>描述</div>
      <input className="input" value={description} onChange={(event) => setDescription(event.target.value)} style={{ marginBottom: 8 }} />
      <div className="comp-label" style={{ marginBottom: 4 }}>系统提示词（约 {Math.ceil(systemPrompt.length / 3)} tokens）</div>
      <textarea className="input" rows={4} value={systemPrompt} onChange={(event) => setSystemPrompt(event.target.value)} style={{ marginBottom: 8 }} />
      <div className="comp-label" style={{ marginBottom: 4 }}>开场白</div>
      <textarea className="input" rows={2} value={opening} onChange={(event) => setOpening(event.target.value)} />
    </Dialog>
  );
}
