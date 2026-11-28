// The panel chat: sessions on the left, the transcript in the middle.
// REST carries the session data (ChatApiServlet); the token stream rides the
// /ws gateway's encrypted `chat:<id>` topic — this page binds a key channel
// on mount (enableChatPlane) and renders deltas as they arrive.

import React, { useCallback, useEffect, useRef, useState } from "react";
import { chatApi } from "../api";
import type { ChatSessionSummary } from "../api/types";
import { ErrorNote, Modal, Spinner } from "../components/ui";
import { Markdown } from "../components/Markdown";
import { useGateway, enableChatPlane, useBusEvents } from "../state/gateway";
import { useToast } from "../state/toast";
import { formatTime } from "../lib/format";

interface MessageVariant {
  id: string;
  content: string;
  reasoning?: string;
  status?: string;
  model?: string | null;
}

interface SessionNode {
  id: string;
  ordinal: number;
  role: string;
  activeVariantId?: string | null;
  variants: MessageVariant[];
}

interface SessionDetail {
  id: string;
  title?: string | null;
  model?: string | null;
  account?: string | null;
  streaming?: boolean;
  nodes: SessionNode[];
  [key: string]: unknown;
}

export function ChatPage() {
  const gateway = useGateway();
  const toast = useToast();
  const [sessions, setSessions] = useState<ChatSessionSummary[] | null>(null);
  const [activeId, setActiveId] = useState<string | null>(null);
  const [detail, setDetail] = useState<SessionDetail | null>(null);
  const [error, setError] = useState<unknown>(null);
  const [input, setInput] = useState("");
  const [busy, setBusy] = useState(false);
  const [streamText, setStreamText] = useState<string | null>(null);
  const [turnId, setTurnId] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const scrollRef = useRef<HTMLDivElement | null>(null);

  // Bind the encrypted chat plane once the gateway is up.
  useEffect(() => {
    if (gateway) {
      void enableChatPlane(gateway).catch(() => undefined);
    }
  }, [gateway]);

  const reloadSessions = useCallback(async () => {
    try {
      const answer = await chatApi.sessions();
      setSessions(answer.sessions ?? []);
      setError(null);
    } catch (e) {
      setError(e);
    }
  }, []);

  useEffect(() => { void reloadSessions(); }, [reloadSessions]);

  const openSession = useCallback(async (id: string) => {
    setActiveId(id);
    setStreamText(null);
    setTurnId(null);
    try {
      setDetail(await chatApi.session(id) as SessionDetail);
    } catch (e) {
      setError(e);
    }
  }, []);

  // Chat-plane events: the gateway decrypts `enc` frames and hands the bus
  // payload over here.
  useBusEvents((event) => {
    const type = String(event.type ?? "");
    if (type === "chat-sessions-changed") {
      void reloadSessions();
      return;
    }
    if (event.sessionId !== activeId) return;
    switch (type) {
      case "chat-turn-started":
        setTurnId(typeof event.turnId === "string" ? event.turnId : null);
        setStreamText("");
        break;
      case "chat-delta":
        setStreamText((current) => (current ?? "") + String(event.text ?? ""));
        break;
      case "chat-turn-finished":
      case "chat-error":
        setStreamText(null);
        setTurnId(null);
        setBusy(false);
        if (type === "chat-error") {
          toast.error(new Error(String(event.message ?? event.error ?? "生成失败")));
        }
        if (activeId) void openSession(activeId);
        void reloadSessions();
        break;
      case "chat-title":
        void reloadSessions();
        break;
      default:
        break;
    }
  });

  useEffect(() => {
    if (scrollRef.current) {
      scrollRef.current.scrollTop = scrollRef.current.scrollHeight;
    }
  }, [detail, streamText]);

  const send = async () => {
    if (!activeId || !input.trim() || busy) return;
    const text = input.trim();
    setInput("");
    setBusy(true);
    setStreamText("");
    // The user's own bubble appears immediately; the REST answer carries the
    // turn identity used by cancel.
    setDetail((current) => current && {
      ...current,
      nodes: [...current.nodes, {
        id: `pending-${Date.now()}`, ordinal: current.nodes.length, role: "user",
        variants: [{ id: "pending", content: text }],
      }],
    });
    try {
      const outcome = await chatApi.send(activeId, { text }) as Record<string, unknown>;
      const id = outcome.turnId ?? outcome.id;
      if (typeof id === "string") setTurnId(id);
    } catch (e) {
      toast.error(e);
      setBusy(false);
      setStreamText(null);
      if (activeId) void openSession(activeId);
    }
  };

  return (
    <div className="page" style={{ maxWidth: 1200 }}>
      <div className="chat-layout">
        <div className="chat-side">
          <button className="btn btn-primary btn-sm" onClick={() => setCreating(true)}>
            新会话
          </button>
          {!sessions && <Spinner />}
          {sessions?.map((session) => (
            <div
              key={session.id}
              className={`chat-session${session.id === activeId ? " chat-session-active" : ""}`}
              onClick={() => void openSession(session.id)}
            >
              <div className="chat-session-title">{session.title || "（无标题）"}</div>
              <div className="chat-session-meta">{formatTime(session.updatedAt)}</div>
            </div>
          ))}
          {sessions && sessions.length === 0 && (
            <p className="hint">还没有会话。</p>
          )}
        </div>

        <div className="chat-main">
          {error != null && <ErrorNote error={error} />}
          {!activeId && (
            <div className="empty" style={{ margin: "auto" }}>
              选择左侧的一个会话，或新建一个。<br />
              <span className="hint">模型与账户复用面板「账户」页里已有的配置。</span>
            </div>
          )}

          {activeId && (
            <>
              <div className="chat-scroll" ref={scrollRef}>
                {!detail && <Spinner label="加载会话…" />}
                {detail?.nodes.map((node) => {
                  const active = node.variants.find((variant) => variant.id === node.activeVariantId)
                    ?? node.variants[node.variants.length - 1];
                  if (!active) return null;
                  const isUser = node.role === "user";
                  return (
                    <div
                      key={node.id}
                      className={`chat-msg ${isUser ? "chat-msg-user" : "chat-msg-assistant"}`}
                    >
                      <span className="chat-role">
                        {isUser ? "我" : String(detail.model ?? "助手")}
                      </span>
                      <div className="chat-bubble">
                        {isUser
                          ? <div style={{ whiteSpace: "pre-wrap" }}>{active.content}</div>
                          : <Markdown>{active.content || ""}</Markdown>}
                        {active.reasoning && (
                          <details className="hint">
                            <summary>思考过程</summary>
                            <div style={{ whiteSpace: "pre-wrap" }}>{active.reasoning}</div>
                          </details>
                        )}
                      </div>
                    </div>
                  );
                })}
                {streamText !== null && (
                  <div className="chat-msg chat-msg-assistant">
                    <span className="chat-role">助手（流式）</span>
                    <div className="chat-bubble">
                      <Markdown>{streamText || "…"}</Markdown>
                    </div>
                  </div>
                )}
              </div>

              <div className="chat-input-row">
                <textarea
                  className="input"
                  placeholder={busy ? "生成中…（Enter 发送，Shift+Enter 换行）" : "输入消息…"}
                  value={input}
                  rows={2}
                  onChange={(e) => setInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === "Enter" && !e.shiftKey) {
                      e.preventDefault();
                      void send();
                    }
                  }}
                />
                {busy && turnId ? (
                  <button
                    className="btn btn-danger"
                    onClick={async () => {
                      try {
                        await chatApi.cancelTurn(turnId);
                        setBusy(false);
                      } catch (e) { toast.error(e); }
                    }}
                  >
                    停止
                  </button>
                ) : (
                  <button
                    className="btn btn-primary"
                    disabled={!activeId || busy || !input.trim()}
                    onClick={() => void send()}
                  >
                    发送
                  </button>
                )}
              </div>
            </>
          )}
        </div>
      </div>

      {creating && (
        <NewSessionModal
          onClose={() => setCreating(false)}
          onCreated={async (id) => {
            setCreating(false);
            await reloadSessions();
            await openSession(id);
          }}
        />
      )}
    </div>
  );
}

function NewSessionModal({ onClose, onCreated }: {
  onClose: () => void;
  onCreated: (id: string) => Promise<void>;
}) {
  const toast = useToast();
  const [title, setTitle] = useState("新会话");
  const [busy, setBusy] = useState(false);
  return (
    <Modal title="新建聊天会话" onClose={onClose}>
      <form onSubmit={async (event) => {
        event.preventDefault();
        setBusy(true);
        try {
          const created = await chatApi.createSession({
            assistantId: "default",
            title: title.trim() || "新会话",
          }) as Record<string, unknown>;
          await onCreated(String(created.id));
        } catch (e) {
          toast.error(e);
          setBusy(false);
        }
      }}>
        <label className="field">
          <span className="field-label">标题</span>
          <input className="input" value={title} autoFocus
            onChange={(e) => setTitle(e.target.value)} />
        </label>
        <div className="modal-actions">
          <button type="button" className="btn" onClick={onClose}>取消</button>
          <button className="btn btn-primary" disabled={busy}>{busy ? "创建中…" : "创建"}</button>
        </div>
      </form>
    </Modal>
  );
}
