import test from "node:test";
import assert from "node:assert/strict";
import {
  arrayBufferToBase64,
  attachmentTypeLabel,
  attachmentsToUpstreamPayload,
  formatFileSize,
  guessMimeType,
  isImageMime,
  type PendingAttachment,
} from "../src/minimax/attachmentModel.ts";

test("已落盘暂存的文件与图片都走 file_path（图片仍标 attachment_type=image），未暂存 dataUrl 仅作兜底", () => {
  const list: PendingAttachment[] = [
    { id: "1", fileName: "notes.txt", mimeType: "text/plain", size: 12, stagedPath: "/data/.minimax/staged-attachments/attachment-abc/file-notes.txt" },
    { id: "2", fileName: "pic.png", mimeType: "image/png", size: 100, dataUrl: "data:image/png;base64,AAAA", stagedPath: "/data/.minimax/staged-attachments/attachment-def/file-pic.png" },
    { id: "3", fileName: "legacy.png", mimeType: "image/png", size: 100, dataUrl: "data:image/png;base64,BBBB" },
  ];
  const up = attachmentsToUpstreamPayload(list);
  assert.equal(up?.length, 3);
  const first = up?.[0] as { meta: Record<string, unknown>; local: Record<string, unknown> };
  assert.equal(first.meta.attachment_type, "file");
  assert.equal(first.local.file_path, "/data/.minimax/staged-attachments/attachment-abc/file-notes.txt");
  const second = up?.[1] as { meta: Record<string, unknown>; local: Record<string, unknown> };
  assert.equal(second.meta.attachment_type, "image");
  assert.equal(second.local.file_path, "/data/.minimax/staged-attachments/attachment-def/file-pic.png");
  assert.equal("data_url" in second.local, false);
  const third = up?.[2] as { meta: Record<string, unknown>; local: Record<string, unknown> };
  assert.equal(third.meta.attachment_type, "image");
  assert.equal(third.local.data_url, "data:image/png;base64,BBBB");
});

test("上传中的附件不会被当成可发送附件漏发", () => {
  assert.equal(attachmentsToUpstreamPayload([{ id: "u", fileName: "a.pdf", mimeType: "application/pdf", size: 10, uploading: true }]), undefined);
});

test("MIME 猜测、大小与类型标签、大文件 base64 分块编码", () => {
  assert.equal(guessMimeType("报告.md", ""), "text/markdown");
  assert.equal(guessMimeType("x.pdf", "application/pdf"), "application/pdf");
  assert.equal(guessMimeType("未知.xyz123", ""), "application/octet-stream");
  assert.equal(isImageMime("", "photo.JPG"), true);
  assert.equal(isImageMime("application/pdf", "a.pdf"), false);
  assert.equal(formatFileSize(512), "512 B");
  assert.equal(formatFileSize(2048), "2.0 KB");
  assert.equal(attachmentTypeLabel("设计稿.Final.PDF"), "PDF");
  const bytes = new Uint8Array(100_000);
  for (let i = 0; i < bytes.length; i++) bytes[i] = i % 251;
  const b64 = arrayBufferToBase64(bytes.buffer);
  assert.equal(b64.length, Math.ceil(100_000 / 3) * 4);
});
