// 新建文件卡片展示的纯逻辑（无 React/DOM 依赖，供 node --test 直接单测）。

export interface WritePreviewModel {
  lines: string[];
  totalLines: number;
  bytesLabel: string;
  truncatedByView: boolean;
}

/** 字节数格式化为紧凑中文单位（如 12.4 KB / 3.1 MB）。 */
export function formatBytesShort(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return "0 B";
  if (bytes < 1024) return `${Math.round(bytes)} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

/** UTF-8 字节长度（浏览器和 Node 都有 TextEncoder）。 */
export function utf8Length(text: string): number {
  return new TextEncoder().encode(text).length;
}

/**
 * 生成文件预览模型：保留原始空行、去掉末尾单个换行产生的无意义尾行，
 * 超过 maxLines 时只返回前 maxLines 行并标记 truncatedByView。
 */
export function buildWritePreview(content: string, maxLines = 400): WritePreviewModel {
  const normalized = content.replace(/\r\n/g, "\n");
  const rawLines = normalized.endsWith("\n")
    ? normalized.slice(0, -1).split("\n")
    : normalized.split("\n");
  const totalLines = rawLines.length;
  const truncatedByView = totalLines > maxLines;
  const lines = truncatedByView ? rawLines.slice(0, maxLines) : rawLines;
  return { lines, totalLines, bytesLabel: formatBytesShort(utf8Length(content)), truncatedByView };
}
