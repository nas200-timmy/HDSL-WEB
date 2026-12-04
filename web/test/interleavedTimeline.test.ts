import test from "node:test";
import assert from "node:assert/strict";
import { blocksFromParts, groupTitle, type Block } from "../src/pages/chat/interleaved.ts";
import type { ChatPart } from "../src/types.ts";

function parts(...items: ChatPart[]): ChatPart[] {
  return items;
}

test("正文、思考、检索按发生顺序成块", () => {
  const blocks = blocksFromParts(parts(
    { type: "thinking", text: "先想想", durationMs: 1200 },
    { type: "text", text: "我先查一下。" },
    { type: "tool_calls", calls: [{ id: "c1", name: "search_web", arguments: '{"query":"DeepSeek V4"}' }] },
    { type: "tool", id: "c1", hits: 3, durationMs: 800 },
    { type: "text", text: "查到了。" },
  ));

  assert.deepEqual(blocks.map((block) => block.kind), ["thinking", "text", "tools", "text"]);
  const tools = blocks[2] as Extract<Block, { kind: "tools" }>;
  assert.equal(tools.items.length, 1);
  assert.equal(tools.items[0].query, "DeepSeek V4");
  assert.equal(tools.items[0].hits, 3);
  assert.equal(tools.items[0].durationMs, 800);
});

test("连续的 tool_calls 合成一组，不连续的分开", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"query":"a"}' },
      { id: "c2", name: "search_web", arguments: '{"query":"b"}' },
    ] },
    { type: "tool", id: "c1", hits: 2 },
    { type: "tool", id: "c2", hits: 1 },
    { type: "text", text: "中间说句话" },
    { type: "tool_calls", calls: [{ id: "c3", name: "scrape_web", arguments: '{"url":"https://x"}' }] },
    { type: "tool", id: "c3", hits: 1 },
  ));

  const groups = blocks.filter((block) => block.kind === "tools");
  assert.equal(groups.length, 2, "中间隔了正文就要分成两组");
  assert.equal((groups[0] as Extract<Block, { kind: "tools" }>).items.length, 2);
  assert.equal((groups[1] as Extract<Block, { kind: "tools" }>).items.length, 1);
});

test("tool 结果按 id 找回对应调用，不串台", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"query":"第一"}' },
      { id: "c2", name: "search_web", arguments: '{"query":"第二"}' },
    ] },
    // 结果故意倒序回来
    { type: "tool", id: "c2", hits: 20 },
    { type: "tool", id: "c1", hits: 10 },
  ));

  const group = blocks[0] as Extract<Block, { kind: "tools" }>;
  assert.equal(group.items[0].query, "第一");
  assert.equal(group.items[0].hits, 10);
  assert.equal(group.items[1].query, "第二");
  assert.equal(group.items[1].hits, 20);
});

test("tool content 里带中文提示也能解析出来源", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [{ id: "c1", name: "search_web", arguments: '{"query":"q"}' }] },
    {
      type: "tool", id: "c1",
      content: '以下是「博查」返回的检索结果：{"items":[{"title":"标题","url":"https://x","site":"X"}]}',
    },
  ));

  const group = blocks[0] as Extract<Block, { kind: "tools" }>;
  assert.equal(group.items[0].sources.length, 1);
  assert.equal(group.items[0].sources[0].title, "标题");
  assert.equal(group.items[0].hits, 1, "没给 hits 时按来源条数算");
});

test("空文本块不产生空气泡", () => {
  const blocks = blocksFromParts(parts(
    { type: "text", text: "   " },
    { type: "thinking", text: "" },
    { type: "text", text: "有内容" },
  ));
  assert.deepEqual(blocks.map((block) => block.kind), ["text"]);
});

test("组标题：同名检索说次数，混着来就说步骤", () => {
  const search = { name: "search_web", query: "q", hits: 1, sources: [] };
  const scrape = { name: "scrape_web", query: "u", hits: 1, sources: [] };
  assert.equal(groupTitle([search, search]), "搜索了 2 次");
  assert.equal(groupTitle([scrape]), "读取了 1 个网页");
  assert.equal(groupTitle([search, scrape]), "执行了 2 个步骤");
});

test("queries 数组也能当查询词", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"queries":["甲","乙"]}' },
    ] },
  ));
  const group = blocks[0] as Extract<Block, { kind: "tools" }>;
  assert.equal(group.items[0].query, "甲、乙");
});
