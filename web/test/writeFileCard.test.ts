import test from "node:test";
import assert from "node:assert/strict";
import { buildWritePreview, formatBytesShort } from "../src/studio/writeFileCardModel.ts";

test("buildWritePreview keeps line numbers and strips trailing newline artifact", () => {
  const p = buildWritePreview("line1\n\nline3\n");
  assert.deepEqual(p.lines, ["line1", "", "line3"]);
  assert.equal(p.totalLines, 3);
  assert.equal(p.truncatedByView, false);
});

test("buildWritePreview caps oversized files and reports remainder", () => {
  const content = Array.from({ length: 500 }, (_, i) => `row ${i}`).join("\n");
  const p = buildWritePreview(content, 100);
  assert.equal(p.lines.length, 100);
  assert.equal(p.totalLines, 500);
  assert.equal(p.truncatedByView, true);
});

test("formatBytesShort formats common sizes", () => {
  assert.equal(formatBytesShort(0), "0 B");
  assert.equal(formatBytesShort(512), "512 B");
  assert.ok(formatBytesShort(2048).includes("KB"));
});
