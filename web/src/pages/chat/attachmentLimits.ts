/** 长文本粘贴超过这个字数就转成 .txt 附件（面板聊天与 Studio 共用同一阈值）。 */
export const LONG_TEXT_ATTACH_CHARS = 1800;

/** 单条消息最多附件数（面板 Composer 与 Studio 共用）。 */
export const MAX_ATTACHMENTS = 8;

/** 图片附件上限（与后端 shared/ChatAttachmentLimits 对齐）。 */
export const MAX_IMAGE_ATTACHMENT_BYTES = 20 * 1024 * 1024;

/** 文档 / 音视频等非图片附件上限（与后端 shared/ChatAttachmentLimits 对齐）。 */
export const MAX_DOCUMENT_ATTACHMENT_BYTES = 50 * 1024 * 1024;

/** 文本附件分页读取的块大小（面板 AttachmentPreview 与 Studio 共用）。 */
export const TEXT_PAGE_CHARS = 65_536;

/** 文本附件分页读取的最大块大小（后端 TEXT_PAGE_MAX）。 */
export const TEXT_PAGE_MAX_CHARS = 200_000;

/** 按 MIME 给出上传前的大小上限：图片 20MB，其余 50MB。 */
export function maxAttachmentBytes(mime: string): number {
  return mime.startsWith("image/")
    ? MAX_IMAGE_ATTACHMENT_BYTES
    : MAX_DOCUMENT_ATTACHMENT_BYTES;
}

/** 与面板 Composer 相同的可选文件类型（Studio 输入条也直接用这份）。 */
export const CHAT_ATTACHMENT_ACCEPT =
  ".png,.jpg,.jpeg,.webp,.gif,.pdf,.doc,.docx,.ppt,.pptx,.xls,.xlsx,.txt,.md,.csv,.json,.log,.yml,.yaml,.xml,.mp3,.wav,.mp4,.webm";
