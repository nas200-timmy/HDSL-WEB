import test from "node:test";
import assert from "node:assert/strict";
import {
  displayPartsOf,
  plainTextFromParts,
  toolLabel,
  toolQueryOf,
  toolSourcesOf,
  toolStatusText,
} from "../src/pages/chat/partsModel.ts";
import type { ChatPart } from "../src/types.ts";

test("自包含 tool part 提取查询、来源与状态文案", () => {
  const p: ChatPart = {
    type: "tool",
    id: "c1",
    name: "search_web",
    arguments: JSON.stringify({ query: "MiniMax  M4  文档" }),
    content: "结果正文",
    status: "done",
    hits: 5,
  };
  assert.equal(toolLabel(p.name), "联网搜索");
  assert.equal(toolQueryOf(p), "MiniMax M4 文档");
  assert.equal(toolStatusText(p), "5 条结果");
  assert.deepEqual(toolSourcesOf(p), []);

  const p2: ChatPart = {
    type: "tool",
    id: "c2",
    name: "search_web",
    arguments: '{"query":"x"}',
    content: '检索说明：{"items":[{"title":"A","url":"https://a.example","site":"example"}]}',
    status: "done",
  };
  assert.equal(toolSourcesOf(p2).length, 1);

  const running: ChatPart = { type: "tool", id: "c3", name: "search_web", status: "running" };
  assert.equal(toolStatusText(running), "正在执行…");
});

test("displayPartsOf 过滤空思考/正文并在无 parts 时从 content/reasoning 回退", () => {
  const filtered = displayPartsOf([
    { type: "thinking", text: "   " },
    { type: "text", text: "你好" },
  ]);
  assert.equal(filtered.length, 1);
  assert.equal(filtered[0].text, "你好");

  const fallback = displayPartsOf([], "旧正文", "旧思考");
  assert.equal(fallback.length, 2);
  assert.equal(plainTextFromParts(fallback), "旧正文");
});
