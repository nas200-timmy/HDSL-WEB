import assert from "node:assert/strict";
import { test } from "node:test";
import {
  parseOpenFenceTail,
  splitStreamingMarkdown,
} from "../src/pi/desktop/lib/streaming-markdown.ts";

test("splitStreamingMarkdown keeps code fences intact and joins back to exact source", () => {
  const source = "第一段\n\n```ts\nconst a = 1;\n```\n\n第二段还在写";
  const blocks = splitStreamingMarkdown(source);
  assert.equal(blocks.join(""), source);
  assert.ok(blocks.length >= 3);
  assert.ok(!blocks[0].includes("第二段"));
});

test("parseOpenFenceTail recognizes unfinished fence and rejects closed fence", () => {
  const open = parseOpenFenceTail("```ts\nconst x = 1;\n");
  assert.ok(open);
  assert.equal(open?.lang, "ts");
  assert.equal(open?.code, "const x = 1;");

  assert.equal(parseOpenFenceTail("```ts\nconst x = 1;\n```\n"), null);
});
