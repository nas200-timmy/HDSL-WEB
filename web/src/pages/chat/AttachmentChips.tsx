import type { ChatAttachment } from "../../types";
import { CloseIcon } from "../../components/icons";

const KIND_LABEL: Record<string, string> = {
  image: "IMG",
  video: "VID",
  audio: "AUD",
  document: "DOC",
  text: "TXT",
};

/**
 * 待发送附件 chip 排（面板聊天与 Studio 创作页共用）。
 * 缩略图 URL 由调用方给：面板走 /api/chat/attachments，Studio 走实例代理。
 */
export function AttachmentChips({
  attachments,
  resolveUrl,
  onRemove,
  onPreview,
}: {
  attachments: ChatAttachment[];
  resolveUrl: (id: string) => string;
  onRemove: (id: string) => void;
  onPreview?: (attachment: ChatAttachment) => void;
}) {
  if (attachments.length === 0) return null;
  return (
    <div className="chat-pending">
      {attachments.map((attachment) => (
        <span
          className={`chat-pending-chip${onPreview ? " is-clickable" : ""}`}
          key={attachment.id}
          onClick={onPreview ? () => onPreview(attachment) : undefined}
          role={onPreview ? "button" : undefined}
          tabIndex={onPreview ? 0 : undefined}
          onKeyDown={onPreview
            ? (event) => {
                if (event.key === "Enter" || event.key === " ") {
                  event.preventDefault();
                  onPreview(attachment);
                }
              }
            : undefined}
        >
          {attachment.kind === "image" ? (
            <img className="chat-pending-thumb" src={resolveUrl(attachment.id)} alt={attachment.name} />
          ) : (
            <span className="chat-pending-kind">
              {KIND_LABEL[attachment.kind] ?? attachment.kind.slice(0, 3).toUpperCase()}
            </span>
          )}
          <span className="chat-pending-name">{attachment.name}</span>
          {attachment.extractStatus === "failed" && (
            <span className="chat-pending-warn" title={attachment.extractError ?? "文本抽取失败"}>!</span>
          )}
          <button
            type="button"
            className="chat-pending-remove"
            onClick={(event) => {
              event.stopPropagation();
              onRemove(attachment.id);
            }}
            title="移除"
          >
            <CloseIcon size={12} />
          </button>
        </span>
      ))}
    </div>
  );
}
