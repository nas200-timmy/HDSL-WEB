import test from "node:test";
import assert from "node:assert/strict";
import {
  initialTimelineFoldState, reduceSseEvent, stateFromSnapshot, type TimelineFoldState,
} from "../src/rescue/timelineReducer.ts";

function mkGen() {
  let n = 0;
  return () => `k${++n}`;
}

function canonical(state: TimelineFoldState) {
  return state.items.map((it) => {
    if (it.role === "user") return { role: "user", text: it.text, origin: it.origin, turnOrdinal: it.turnOrdinal };
    if (it.role === "notice") return { role: "notice", kind: it.kind, text: it.text };
    return {
      role: "assistant",
      model: it.model,
      userTurnOrdinal: it.userTurnOrdinal,
      entries: it.entries.map((e) => {
        if (e.kind === "text" || e.kind === "thinking") return { kind: e.kind, text: e.text };
        return { kind: "tool", name: e.name, callId: e.callId, pending: !!e.pending, result: e.result, args: e.args };
      }),
    };
  });
}

test("realtime SSE fold and persisted snapshot fold produce identical timeline structure", () => {
  const mk = mkGen();
  let live = initialTimelineFoldState();
  const feed = (ev: Record<string, unknown> & { type: string }) => { live = reduceSseEvent(live, ev, mk); };

  feed({ type: "user", text: "帮我排查构建失败" });
  feed({ type: "model_step_started", model: "k3" });
  feed({ type: "thinking_delta", text: "先查" });
  feed({ type: "thinking_delta", text: "报错日志。" });
  feed({ type: "assistant_delta", text: "我先运行" });
  feed({ type: "assistant_delta", text: "构建命令。" });
  feed({ type: "tool_call", id: "t1", name: "Bash", arguments: '{"command":"./gradlew build"}' });
  feed({ type: "tool_call", id: "t2", name: "Bash", arguments: '{"command":"git status"}' });
  feed({ type: "tool_result", id: "t1", name: "Bash", result: "FAILURE: compile error in A.java" });
  feed({ type: "tool_result", id: "t2", name: "Bash", result: "clean" });
  feed({ type: "thinking_delta", text: "错误在 A.java 第 12 行。" });
  feed({ type: "assistant_delta", text: "已定位到 A.java。" });
  feed({ type: "turn_end", reason: "stop" });

  feed({ type: "user", text: "顺手修掉它" });
  feed({ type: "model_step_started", model: "k3" });
  feed({ type: "assistant_delta", text: "我来修复。" });
  feed({ type: "tool_call", id: "t3", name: "Edit", arguments: '{"path":"A.java"}' });
  feed({ type: "tool_result", id: "t3", name: "Edit", result: '{"ok":true}' });
  feed({ type: "turn_end", reason: "stop" });

  // 对应后端持久化 history（每条模型 step 落盘一条 assistant 消息）
  const snapshot = {
    running: false,
    history: [
      { role: "user", content: "帮我排查构建失败" },
      { role: "assistant", model: "k3", thinking: "先查报错日志。", content: "我先运行构建命令。", toolCalls: [
        { id: "t1", name: "Bash", arguments: '{"command":"./gradlew build"}' },
        { id: "t2", name: "Bash", arguments: '{"command":"git status"}' },
      ] },
      { role: "tool", toolCallId: "t1", name: "Bash", content: "FAILURE: compile error in A.java" },
      { role: "tool", toolCallId: "t2", name: "Bash", content: "clean" },
      { role: "assistant", model: "k3", thinking: "错误在 A.java 第 12 行。", content: "已定位到 A.java。" },
      { role: "user", content: "顺手修掉它" },
      { role: "assistant", model: "k3", content: "我来修复。", toolCalls: [
        { id: "t3", name: "Edit", arguments: '{"path":"A.java"}' },
      ] },
      { role: "tool", toolCallId: "t3", name: "Edit", content: '{"ok":true}' },
    ],
  };
  const fromSnap = stateFromSnapshot(snapshot, mk);

  assert.deepEqual(canonical(live), canonical(fromSnap));
  assert.equal(live.items.filter((i) => i.role === "user").length, 2);
});

test("consecutive snapshots and optimistic user bubbles never duplicate content", () => {
  const mk = mkGen();
  let s = initialTimelineFoldState();
  // 乐观气泡先画，随后 SSE user 到达
  s = { ...s, items: [{ key: "opt", role: "user", text: "你好", turnOrdinal: 1 }] };
  s = reduceSseEvent(s, { type: "user", text: "你好" }, mk);
  assert.equal(s.items.length, 1, "SSE user event dedupes optimistic bubble");

  const snap = {
    type: "snapshot", running: false,
    history: [
      { role: "user", content: "你好" },
      { role: "assistant", model: "m", content: "你好呀", toolCalls: [{ id: "x", name: "Read", arguments: "{}" }] },
      { role: "tool", toolCallId: "x", name: "Read", content: "file" },
    ],
  };
  s = reduceSseEvent(s, snap, mk);
  const once = canonical(s);
  s = reduceSseEvent(s, snap, mk);
  assert.deepEqual(canonical(s), once, "snapshot replay is idempotent and replaces state");
});

test("tool result without matching call never leaves spinning orphan", () => {
  let s = initialTimelineFoldState();
  s = reduceSseEvent(s, { type: "tool_result", id: "missing", name: "Bash", result: "done" });
  const tools = s.items.flatMap((it) => it.role === "assistant" ? it.entries.filter((e) => e.kind === "tool") : []);
  assert.equal(tools.length, 1);
  assert.equal(tools[0].pending, false);
});

test("server-attributed external origin survives live and snapshot folds", () => {
  const mk = mkGen();
  const envelope = "[外部无头调用 · 不可信来源 token=ext-a · task=ext-1]\n" +
    "以下正文来自外部自动化调用通道。\n---\n原始提示词";
  const live = reduceSseEvent(initialTimelineFoldState(),
    { type: "user", text: envelope, origin: "external_headless" }, mk);
  const snap = stateFromSnapshot({
    running: false,
    history: [{ role: "user", content: envelope, origin: "external_headless" }],
  }, mk);
  assert.equal(live.items.length, 1);
  assert.equal(live.items[0].role === "user" ? live.items[0].origin : null, "external_headless");
  assert.equal(snap.items[0].role === "user" ? snap.items[0].origin : null, "external_headless");

  // A human-typed message with identical text but no origin remains unmarked.
  const spoof = reduceSseEvent(initialTimelineFoldState(),
    { type: "user", text: envelope }, mk);
  assert.equal(spoof.items[0].role === "user" ? spoof.items[0].origin : null, undefined);
});
