import test from "node:test";
import assert from "node:assert/strict";
import { isSystemEventMessage, normalizeConversationMessages, normalizeMessage } from "../src/minimax/normalize.ts";
import {
  applyCompleteMessage,
  applyStreamChunk,
  mergeServerMessages,
} from "../src/minimax/timeline.ts";
import { buildTurnSegments } from "../src/minimax/turnModel.ts";
import type { MessageItem } from "../src/minimax/types.ts";

/** 取自运行时消息表的真实落库形态（msg_id 前缀 todo_、msg_type=3、顶层没有 role）。 */
const TODO_EVENT_WIRE = {
  msg_id: "todo_1798868095853_4",
  msg_type: 3,
  msg_content: JSON.stringify({
    eventType: "todo_updated",
    todos: [{ content: "门禁、Chromium 验证、提交", status: "pending", priority: "high", id: "3" }],
  }),
  turn_id: "turn_15239329",
  query_key: "turn:turn_15239329",
  timestamp: 1798868095854,
};

function assistantWire(id: string, text: string, msgType = 2) {
  return {
    msg_id: id,
    role: "assistant",
    msg_type: msgType,
    msg_content: text,
    turn_id: "turn-1",
    timestamp: 1798868096000 + id.length,
    tool_calls: [],
  };
}

test("todo_updated 系统事件帧（SSE type=2 与流式 chunk）不进入消息列表", () => {
  const afterComplete = applyCompleteMessage([], TODO_EVENT_WIRE);
  assert.equal(afterComplete.length, 0, "type=2 的 todo_updated 事件不能被当成助手正文追加");

  const afterChunk = applyStreamChunk([], TODO_EVENT_WIRE);
  assert.equal(afterChunk.length, 0, "流式通道收到系统事件也不能新建消息");

  assert.equal(isSystemEventMessage(TODO_EVENT_WIRE), true);
});

test("HTTP 快照的 camelCase 视图（msgType=3、无 role）同样被识别为系统事件", () => {
  const httpView = {
    msgId: "todo_1798868095853_9",
    msgType: 3,
    msgContent: TODO_EVENT_WIRE.msg_content,
    turnId: "turn-1",
    timestamp: 1798868095854,
  };
  assert.equal(isSystemEventMessage(httpView), true);
  assert.equal(normalizeMessage(httpView).systemEvent, true);
});

test("entitlement_limit_reached 与 runtime.warning 等其它 SystemEvent 也不当正文", () => {
  assert.equal(isSystemEventMessage({
    msg_id: "entitlement_1798868095853_1",
    msg_type: 3,
    msg_content: '{"eventType":"entitlement_limit_reached","reason":"quota"}',
  }), true);
  assert.equal(isSystemEventMessage({
    msg_id: "evt-warning-1",
    msg_type: 3,
    msg_content: '{"eventType":"runtime.warning","message":"连接器重连中"}',
  }), true);
});

test("快照过滤 + 合并 + 回合分段后时间线里没有 todo JSON，正常正文与压缩通知保留", () => {
  const rawSnapshot = [
    assistantWire("a-1", "我先核对一下当前进度。", 1), // msg_type=1 但 role=assistant：正常对话消息，必须保留
    TODO_EVENT_WIRE,
    {
      msg_id: "comp-1",
      role: "assistant",
      kind: "compaction",
      msg_content: "",
      timestamp: 1798868095900,
    },
    assistantWire("a-2", "核对完毕，工作树干净。"),
  ];
  const serverItems = normalizeConversationMessages(rawSnapshot);
  const merged = mergeServerMessages(serverItems, [], false);
  assert.deepEqual(merged.map((m) => m.id), ["a-1", "comp-1", "a-2"]);

  const segments = buildTurnSegments(merged, false);
  const texts = segments.flatMap((s) => s.kind === "assistant" ? s.chunks : [])
    .filter((c) => c.kind === "text")
    .map((c) => (c.kind === "text" ? c.msg.text : ""));
  assert.deepEqual(texts, ["我先核对一下当前进度。", "核对完毕，工作树干净。"]);
  const notices = segments.flatMap((s) => s.kind === "assistant" ? s.chunks : [])
    .filter((c) => c.kind === "notice");
  assert.equal(notices.length, 1);
});

test("流式文本中间穿插 todo 事件：正文仍按原 msg_id 拼接，不插入 JSON 气泡", () => {
  const chunk = (msgId: string, text: string) => ({
    msg_id: msgId, role: "assistant", msg_content: text, timestamp: 1798868096000,
  });
  let list: MessageItem[] = [];
  list = applyStreamChunk(list, chunk("m-stream-1", "正在处理"));
  list = applyCompleteMessage(list, TODO_EVENT_WIRE);
  list = applyStreamChunk(list, chunk("m-stream-1", "，请稍候"));
  assert.equal(list.length, 1);
  assert.equal(list[0].id, "m-stream-1");
  assert.equal(list[0].text, "正在处理，请稍候");
});

test("mergeServerMessages 清掉内存缓存里已经混入的系统事件行（页面无需手动刷新）", () => {
  const polluted = { ...normalizeMessage(TODO_EVENT_WIRE), text: '{"eventType":"todo_updated"}' };
  assert.equal(polluted.systemEvent, true);
  const normal = normalizeMessage(assistantWire("a-live", "正常回复"));
  const merged = mergeServerMessages([polluted, normal], [polluted, normal], true);
  assert.deepEqual(merged.map((m) => m.id), ["a-live"]);
});

test("不误伤真正的对话消息：role 明确的助手消息即使正文是 JSON 也保留", () => {
  const realJsonAnswer = assistantWire("a-json", '{"summary":"一切正常","ok":true}');
  assert.equal(isSystemEventMessage(realJsonAnswer), false);
  const m = normalizeMessage(realJsonAnswer);
  assert.equal(m.systemEvent, undefined);
  assert.equal(applyCompleteMessage([], realJsonAnswer).length, 1);
  assert.equal(m.text, '{"summary":"一切正常","ok":true}');

  const userMsg = { msg_id: "u-1", role: "user", msg_type: 1, msg_content: '{"todos":[1]}' };
  assert.equal(isSystemEventMessage(userMsg), false);
});
