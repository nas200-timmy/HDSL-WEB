import { parseOffice } from "./parse";
import type { OfficeFormat } from "../../server/preview-limits";
self.onmessage = ({ data }: MessageEvent<{ bytes: Uint8Array; format: OfficeFormat }>) => {
  try {
    self.postMessage({ model: parseOffice(data.bytes, data.format) });
  } catch (error) {
    const message =
      error instanceof Error && /^(This document|No previewable)/.test(error.message)
        ? error.message
        : "Unable to preview this Office file. It may be encrypted or damaged.";
    self.postMessage({ error: message });
  }
};
