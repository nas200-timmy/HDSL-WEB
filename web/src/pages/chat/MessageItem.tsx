import { memo, useMemo, useRef, useState } from "react";
import { PopupItem, PopupMenu, PopupSep } from "../../components/PopupMenu";
import { ContentCopyIcon, DeleteIcon, EditIcon, MoreVertIcon, PersonIcon, RefreshIcon } from "../../components/icons";
import type { ChatAttachment, ChatMessage, ChatNode, ChatPart } from "../../types";
import { api } from "../../api";
import { Markdown } from "./Markdown";
import { AvatarView } from "./AvatarView";
import { MessagePartsView } from "./PartsView";
import { displayPartsOf, plainTextFromParts } from "./partsModel";

function activeMessage(node: ChatNode): ChatMessage | null {
  if (node.variants.length === 0) return null;
  return node.variants.find((item) => item.id === node.activeVariantId) ?? node.variants[node.variants.length - 1];
}

function AttachmentChip({ attachment, onOpen }: { attachment: ChatAttachment; onOpen: (attachment: ChatAttachment) => void }) {
  const url = api.chat.attachmentUrl(attachment.id);
  if (attachment.kind === "image") {
    return (
      <button className="chat-attach-image" onClick={() => onOpen(attachment)} title={attachment.name}>
        <img src={url} alt={attachment.name} loading="lazy" />
      </button>
    );
  }
  return (
    <button className="chat-attach-chip" onClick={() => onOpen(attachment)} title={attachment.name}>
      <span className="chat-attach-kind">{attachment.kind === "document" ? "DOC" : attachment.kind.toUpperCase()}</span>
      <span className="chat-attach-name">{attachment.name}</span>
      <span className="chat-attach-size">{Math.max(1, Math.round(attachment.size / 1024))} KB</span>
      {attachment.extractStatus === "failed" && <span className="chat-attach-warn" title={attachment.extractError ?? ""}>!</span>}
    </button>
  );
}

function MessageItemImpl({
  node, assistant, user, editingNodeId, liveParts, streaming,
  onRegenerate, onEdit, onDelete, onSwitchVariant, onOpenAttachment,
}: {
  node: ChatNode;
  assistant: { name: string; avatar: string };
  user: { name: string; avatar: string | null };
  editingNodeId?: string | null;
  liveParts?: ChatPart[];
  streaming?: boolean;
  onRegenerate: (nodeId: string, mode: "in_place" | "truncate_after") => void;
  onEdit: (nodeId: string, text: string) => void;
  onDelete: (nodeId: string) => void;
  onSwitchVariant: (nodeId: string, messageId: string) => void;
  onOpenAttachment: (attachment: ChatAttachment) => void;
}) {
  const message = activeMessage(node);
  const [menu, setMenu] = useState<HTMLElement | null>(null);
  const [copied, setCopied] = useState(false);
  const moreRef = useRef<HTMLButtonElement | null>(null);

  const isUser = node.role === "user";
  const parts = useMemo(() => {
    if (isUser) return [];
    if (streaming && liveParts !== undefined) return displayPartsOf(liveParts);
    return displayPartsOf(message?.parts, message?.content, message?.reasoning);
  }, [isUser, streaming, liveParts, message?.parts, message?.content, message?.reasoning]);
  const content = isUser
    ? (message?.content ?? "")
    : (streaming ? plainTextFromParts(parts) : (message?.content || plainTextFromParts(parts)));
  const citations = useMemo(() => {
    const map: Record<string, string> = {};
    let sourcePosition = 0;
    for (const hit of message?.sources ?? []) {
      sourcePosition += 1;
      if (hit.id) map[hit.id] = hit.url;
      map[String(sourcePosition)] = hit.url;
    }
    return map;
  }, [message?.sources]);

  if (!message) return null;

  const canSwitch = node.variants.length > 1;
  const index = node.variants.findIndex((item) => item.id === message.id);
  const time = new Date(node.createdAt).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });

  const copy = async () => {
    try {
      await navigator.clipboard.writeText(content);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1200);
    } catch {
      // Clipboard unavailable; ignore.
    }
  };

  return (
    <div className={`chat-msg ${isUser ? "user" : "assistant"}${editingNodeId === node.id ? " editing" : ""}`} data-node={node.id}>
      {!isUser && (
        <div className="chat-msg-avatar"><AvatarView value={assistant.avatar} /></div>
      )}
      {isUser && (
        <div className="chat-msg-avatar user">
          {user?.avatar ? <AvatarView value={user.avatar} /> : <PersonIcon size={16} />}
        </div>
      )}
      <div className="chat-msg-body">
        <div className={`chat-msg-meta${isUser ? " user" : ""}`}>
          {isUser && user?.name && <span className="chat-msg-name">{user.name}</span>}
          {!isUser && <span className="chat-msg-name">{assistant.name}</span>}
          {!isUser && message.model && <span className="chat-msg-model">{message.model}</span>}
          {streaming && <span className="chat-streaming-pill"><span className="chat-streaming-dot" />生成中</span>}
          <span className="chat-msg-time">{time}</span>
        </div>
        {isUser ? (
          <div className="chat-bubble">
            <Markdown content={message.content} streaming={false} citations={citations} sources={message.sources} />
          </div>
        ) : (
          <MessagePartsView
            parts={parts}
            streaming={!!streaming}
            citations={citations}
            sources={message.sources ?? []}
          />
        )}
        {message.attachments.length > 0 && (
          <div className="chat-attachments">
            {message.attachments.map((attachment) => (
              <AttachmentChip key={attachment.id} attachment={attachment} onOpen={onOpenAttachment} />
            ))}
          </div>
        )}
        {!isUser && message.sources && message.sources.length > 0 && (
          <div className="chat-sources">
            {message.sources.map((source, sourceIndex) => (
              <a
                key={`${source.url}-${sourceIndex}`}
                className="chat-source"
                href={source.url}
                target="_blank"
                rel="noreferrer noopener"
                title={source.title}
              >
                <span className="chat-source-index">{sourceIndex + 1}</span>
                <span className="chat-source-title">{source.title}</span>
                {source.site && <span className="chat-source-site">{source.site}</span>}
              </a>
            ))}
          </div>
        )}
        {message.status !== "done" && message.status !== "streaming" && (
          <div className={`chat-status ${message.status}`}>
            {message.status === "stopped" ? "已停止" : message.status === "interrupted" ? "上次输出被中断" : "生成失败"}
          </div>
        )}
        {!streaming && (
          <div className="chat-actions">
            {canSwitch && (
              <span className="chat-branch">
                <button
                  disabled={index <= 0}
                  onClick={() => onSwitchVariant(node.id, node.variants[index - 1].id)}
                  title="上一个版本"
                >‹</button>
                <span>{index + 1}/{node.variants.length}</span>
                <button
                  disabled={index < 0 || index >= node.variants.length - 1}
                  onClick={() => onSwitchVariant(node.id, node.variants[index + 1].id)}
                  title="下一个版本"
                >›</button>
              </span>
            )}
            {!isUser && (
              <button
                className="chat-action"
                onClick={() => onRegenerate(node.id, "in_place")}
                title="重新生成当前回复"
              >
                <RefreshIcon size={14} />
              </button>
            )}
            <button className="chat-action" onClick={() => void copy()} title="复制">
              <ContentCopyIcon size={14} />
              {copied ? "已复制" : "复制"}
            </button>
            {isUser ? (
              <button className="chat-action" onClick={() => onEdit(node.id, message.content)}>
                <EditIcon size={14} />
                编辑
              </button>
            ) : null}
            <button
              ref={moreRef}
              className="chat-action"
              onClick={() => setMenu(moreRef.current)}
              title="更多操作"
            >
              <MoreVertIcon size={14} />
            </button>
            <button className="chat-action danger" onClick={() => onDelete(node.id)} title="从这里删除">
              <DeleteIcon size={14} />
            </button>
          </div>
        )}
      </div>

      <PopupMenu open={menu !== null} anchor={menu} onClose={() => setMenu(null)}>
        {isUser ? (
          <PopupItem
            icon={<RefreshIcon size={16} />}
            onClick={() => {
              setMenu(null);
              onRegenerate(node.id, "truncate_after");
            }}
          >
            从这里重新生成（丢弃后续）
          </PopupItem>
        ) : (
          <>
            <PopupItem
              icon={<RefreshIcon size={16} />}
              onClick={() => {
                setMenu(null);
                onRegenerate(node.id, "in_place");
              }}
            >
              重新生成当前回复
              <span className="chat-popup-hint">保留后续消息</span>
            </PopupItem>
            <PopupItem
              icon={<RefreshIcon size={16} />}
              onClick={() => {
                setMenu(null);
                onRegenerate(node.id, "truncate_after");
              }}
            >
              从这里重新生成（丢弃后续）
            </PopupItem>
          </>
        )}
        <PopupSep />
        <PopupItem
          icon={<DeleteIcon size={16} />}
          danger
          onClick={() => {
            setMenu(null);
            onDelete(node.id);
          }}
        >
          删除这条及之后的消息
        </PopupItem>
      </PopupMenu>
    </div>
  );
}
function sameMessageItem(previous: Parameters<typeof MessageItemImpl>[0],
                         next: Parameters<typeof MessageItemImpl>[0]): boolean {
  return previous.node === next.node
    && previous.assistant === next.assistant
    && previous.user === next.user
    && previous.editingNodeId === next.editingNodeId
    && previous.streaming === next.streaming
    && previous.liveParts === next.liveParts;
}

export const MessageItem = memo(MessageItemImpl, sameMessageItem);
