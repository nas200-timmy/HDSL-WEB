import test from "node:test";
import assert from "node:assert/strict";
import { blocksFromParts, type InterleavedBlock } from "../src/pages/chat/interleaved.ts";
import type { ChatPart } from "../src/types.ts";

function parts(...items: ChatPart[]): ChatPart[] {
  return items;
}

function kinds(blocks: InterleavedBlock[]): string[] {
  return blocks.map((block) => block.kind);
}

test("正文把步骤切成两段，顺序不变", () => {
  const blocks = blocksFromParts(parts(
    { type: "thinking", text: "先想想", durationMs: 1200 },
    { type: "text", text: "我先查一下。" },
    { type: "tool_calls", calls: [{ id: "c1", name: "search_web", arguments: '{"query":"DeepSeek V4"}' }] },
    { type: "tool", id: "c1", hits: 3 },
    { type: "text", text: "查到了。" },
  ));

  assert.deepEqual(kinds(blocks), ["steps", "text", "steps", "text"]);
  const first = blocks[0] as Extract<InterleavedBlock, { kind: "steps" }>;
  assert.equal(first.steps[0].kind, "thinking");
  assert.equal(first.steps[0].durationMs, 1200);
  const second = blocks[2] as Extract<InterleavedBlock, { kind: "steps" }>;
  assert.equal(second.steps[0].query, "DeepSeek V4");
  assert.equal(second.steps[0].hits, 3);
});

test("连续的思考与检索合成一段步骤，交给 Timeline 渲染", () => {
  const blocks = blocksFromParts(parts(
    { type: "thinking", text: "想" },
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"query":"a"}' },
      { id: "c2", name: "search_web", arguments: '{"query":"b"}' },
    ] },
    { type: "tool", id: "c1", hits: 2 },
    { type: "tool", id: "c2", hits: 1 },
  ));

  assert.deepEqual(kinds(blocks), ["steps"]);
  const steps = (blocks[0] as Extract<InterleavedBlock, { kind: "steps" }>).steps;
  assert.deepEqual(steps.map((step) => step.kind), ["thinking", "tool", "tool"]);
});

test("tool 结果按 id 找回对应调用，倒序回来也不串台", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"query":"第一"}' },
      { id: "c2", name: "search_web", arguments: '{"query":"第二"}' },
    ] },
    { type: "tool", id: "c2", hits: 20 },
    { type: "tool", id: "c1", hits: 10 },
  ));

  const steps = (blocks[0] as Extract<InterleavedBlock, { kind: "steps" }>).steps;
  assert.equal(steps[0].query, "第一");
  assert.equal(steps[0].hits, 10);
  assert.equal(steps[1].query, "第二");
  assert.equal(steps[1].hits, 20);
});

test("tool content 里带中文提示也能解析出来源", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [{ id: "c1", name: "search_web", arguments: '{"query":"q"}' }] },
    {
      type: "tool", id: "c1",
      content: '以下是「博查」返回的检索结果：{"items":[{"title":"标题","url":"https://x","site":"X"}]}',
    },
  ));

  const steps = (blocks[0] as Extract<InterleavedBlock, { kind: "steps" }>).steps;
  assert.equal(steps[0].sources?.length, 1);
  assert.equal(steps[0].sources?.[0].title, "标题");
  assert.equal(steps[0].hits, 1, "没给 hits 时按来源条数算");
});

test("空文本不产生空气泡，也不会切出空步骤段", () => {
  const blocks = blocksFromParts(parts(
    { type: "text", text: "   " },
    { type: "thinking", text: "" },
    { type: "text", text: "有内容" },
  ));
  assert.deepEqual(kinds(blocks), ["text"]);
});

test("queries 数组也能当查询词", () => {
  const blocks = blocksFromParts(parts(
    { type: "tool_calls", calls: [
      { id: "c1", name: "search_web", arguments: '{"queries":["甲","乙"]}' },
    ] },
  ));
  const steps = (blocks[0] as Extract<InterleavedBlock, { kind: "steps" }>).steps;
  assert.equal(steps[0].query, "甲、乙");
});

test("没有 steps 时（纯文本轮次）不产出步骤段", () => {
  const blocks = blocksFromParts(parts({ type: "text", text: "直接回答" }));
  assert.deepEqual(kinds(blocks), ["text"]);
});
