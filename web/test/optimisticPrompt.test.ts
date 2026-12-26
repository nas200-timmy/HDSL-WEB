import test from "node:test";
import assert from "node:assert/strict";
import {
  appendOptimisticPrompt,
  appendServerUserPrompt,
  rollbackOptimisticPrompt,
} from "../src/rescue/optimisticPrompt.ts";

test("HTTP 响应晚于 SSE user 事件到达时，最终只有 1 个用户气泡", () => {
  // 1. SSE user 先到
  let items = appendServerUserPrompt([] as { key: string; role: string; text?: string; attachments?: unknown[]; entries?: unknown[]; turnOrdinal?: number }[],
    { key: "sse-1", role: "user", text: "在你眼里有什么工具可以使用的", attachments: [], turnOrdinal: 2 });
  // 2. HTTP 成功后 send() 的乐观插入才执行
  items = appendOptimisticPrompt(items,
    { key: "opt-u", role: "user", text: "在你眼里有什么工具可以使用的", attachments: [], turnOrdinal: 2 },
    { key: "opt-a", role: "assistant", text: "", attachments: [], entries: [], turnOrdinal: 2 });
  const users = items.filter((it) => it.role === "user");
  assert.equal(users.length, 1);
});

test("乐观气泡先插入时，SSE user 事件不会重复添加", () => {
  let items = appendOptimisticPrompt([] as { key: string; role: string; text?: string; attachments?: unknown[]; entries?: unknown[] }[],
    { key: "opt-u", role: "user", text: "hi", attachments: [] },
    { key: "opt-a", role: "assistant", text: "", entries: [] });
  items = appendServerUserPrompt(items, { key: "sse-1", role: "user", text: "hi", attachments: [] });
  assert.equal(items.filter((it) => it.role === "user").length, 1);
});

test("发送失败回滚只删本次乐观 key，保留已到达的真实 SSE 气泡与后续消息", () => {
  const initial = [{ key: "keep-u", role: "user", text: "hi", attachments: [] }];
  let items = appendOptimisticPrompt(initial as never[],
    { key: "opt-u", role: "user", text: "hi", attachments: [] } as never,
    { key: "opt-a", role: "assistant", entries: [] } as never);
  items.push({ key: "other-real", role: "assistant", text: "别的新消息" } as never);
  const after = rollbackOptimisticPrompt(items, "opt-u", "opt-a");
  assert.equal(after.filter((it: { key: string }) => it.key === "opt-u").length, 0);
  assert.equal(after.filter((it: { key: string }) => it.key === "other-real").length, 1);
  // 原本就存在的同文本真实气泡不能被误删
  assert.equal(after.filter((it: { key: string }) => it.key === "keep-u").length, 1);
});
