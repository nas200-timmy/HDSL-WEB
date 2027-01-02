import { parseOffice } from "./parse";
import type { OfficeFormat } from "../../server/preview-limits";
self.onmessage = ({ data }: MessageEvent<{ bytes: Uint8Array; format: OfficeFormat }>) => {
  try {
    self.postMessage({ model: parseOffice(data.bytes, data.format) });
  } catch (error) {
    const message =
      error instanceof Error && /^(This document|No previewable|文档|未找到可预览)/.test(error.message)
        ? error.message
        : "无法预览此 Office 文件，可能已加密或损坏。";
    self.postMessage({ error: message });
  }
};
