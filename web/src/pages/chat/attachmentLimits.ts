/** 长文本粘贴超过这个字数就转成 .txt 附件（面板聊天与 Studio 共用同一阈值）。 */
export const LONG_TEXT_ATTACH_CHARS = 1800;

/** 单条消息最多附件数（面板 Composer 与 Studio 共用）。 */
export const MAX_ATTACHMENTS = 8;

/** 与面板 Composer 相同的可选文件类型（Studio 输入条也直接用这份）。 */
export const CHAT_ATTACHMENT_ACCEPT =
  ".png,.jpg,.jpeg,.webp,.gif,.pdf,.doc,.docx,.ppt,.pptx,.xls,.xlsx,.txt,.md,.csv,.json,.log,.yml,.yaml,.xml,.mp3,.wav,.mp4,.webm";
