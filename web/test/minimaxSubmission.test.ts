import test from "node:test";
import assert from "node:assert/strict";
import {
  classifyAdmissionFailure,
  describeTurnError,
  enqueueBody,
  extractErrorKey,
  friendlyAdmissionError,
  pausedQueueBody,
  parseQueueSnapshot,
  readSessionRunning,
} from "../src/minimax/submissionModel.ts";
import { interpretSseData, applyCompleteMessage } from "../src/minimax/timeline.ts";
import { normalizeMessage } from "../src/minimax/normalize.ts";
import { buildTurnSegments } from "../src/minimax/turnModel.ts";
import type { MessageItem } from "../src/minimax/types.ts";

test("准入失败分类：队列暂停交给用户三选，忙/优先级/压缩中转入排队，跨进程占用不塞队列", () => {
  assert.equal(classifyAdmissionFailure(409, "local_session_queue_paused", "The session Queue is paused"), "paused-prompt");
  assert.equal(classifyAdmissionFailure(409, undefined, "The session Queue is paused"), "paused-prompt");
  assert.equal(classifyAdmissionFailure(409, "local_session_busy", "Session already has an active Turn. Use queue send to deliver the message after it."), "queue");
  assert.equal(classifyAdmissionFailure(409, "local_session_has_queued_messages", "An earlier queued message has priority"), "queue");
  assert.equal(classifyAdmissionFailure(409, "local_session_compacting", "Session compaction is active"), "queue");
  assert.equal(classifyAdmissionFailure(409, "local_plan_mode_requires_new_turn", "Plan mode transitions require a new Turn. Keep the message queued until the current Turn ends."), "queue");
  assert.equal(classifyAdmissionFailure(409, "local_session_busy", "Session is running in another MCode process. Stop it from that process."), "fail");
  assert.equal(classifyAdmissionFailure(400, "local_turn_invalid_input", "bad input"), "fail");
});

test("错误文案与错误码提取：不丢原始原因，user-stop 不报错误", () => {
  assert.equal(extractErrorKey(new Error('{"code":409,"key":"local_session_queue_paused"} local_session_queue_paused')), "local_session_queue_paused");
  const err = Object.assign(new Error("The session Queue is paused"), { code: "local_session_queue_paused" });
  assert.equal(extractErrorKey(err), "local_session_queue_paused");
  assert.match(friendlyAdmissionError(409, "local_session_queue_paused", "The session Queue is paused"), /队列处于暂停状态/);
  assert.equal(describeTurnError({ message: "aborted by user", errorSource: "user-stop" }), "");
  assert.match(describeTurnError({ message: "401 Unauthorized: invalid api key" }), /^模型认证失败/);
  assert.match(describeTurnError({ message: "429 rate limit exceeded" }), /^模型限流或额度不足/);
  assert.equal(describeTurnError({}), "任务执行失败，模型未返回具体错误信息");
});

test("SSE session_status error 帧携带错误详情，queue_fallback 单独识别", () => {
  const errFrame = interpretSseData(JSON.stringify({
    data_json: JSON.stringify({ type: "session_status", session_status: { type: "error", message: "Summary request timed out", errorSource: "runtime" } }),
  }));
  assert.equal(errFrame.kind, "status");
  if (errFrame.kind === "status") {
    assert.equal(errFrame.running, false);
    assert.equal(errFrame.errorMessage, "Summary request timed out");
  }
  const fin = interpretSseData(JSON.stringify({ data_json: JSON.stringify({ type: "session_status", session_status: { type: "finished" } }) }));
  assert.deepEqual(fin, { kind: "status", running: false });
  const qf = interpretSseData(JSON.stringify({ data_json: JSON.stringify({ type: "queue_fallback", queue_fallback: { item_id: "qi-1", reason: "turn-busy" } }) }));
  assert.deepEqual(qf, { kind: "queue-fallback", itemId: "qi-1", reason: "turn-busy" });
});

test("preparation_error 与 compaction_failed 的原因字段进入时间线可见 notice，不再渲染隐形空气泡", () => {
  const prep = normalizeMessage({
    msg_id: "t1-preparation-error",
    role: "assistant",
    finish_reason: "error",
    msg_content: "",
    preparation_error: { code: "MODEL_UNAVAILABLE", message: "The selected model is unavailable." },
    timestamp: 101,
  });
  assert.equal(prep.errorText, "The selected model is unavailable.");

  const comp = normalizeMessage({
    msg_id: "compaction-a1",
    role: "assistant",
    kind: "compaction_failed",
    msg_content: "",
    error: "Summary request timed out",
    timestamp: 105,
  });
  assert.equal(comp.errorText, "Summary request timed out");

  const user = normalizeMessage({ msg_id: "u1", role: "user", msg_content: "你好，有回答吗", timestamp: 100 });
  const segs = buildTurnSegments([user, prep, comp], false);
  assert.equal(segs.length, 2);
  const asst = segs[1];
  assert.equal(asst.kind, "assistant");
  if (asst.kind === "assistant") {
    const notices = asst.chunks.filter((c) => c.kind === "notice");
    assert.equal(notices.length, 2);
    assert.equal(notices[0].kind === "notice" && notices[0].tone, "error");
    assert.equal(notices[0].kind === "notice" && notices[0].detail, "The selected model is unavailable.");
    assert.equal(notices[1].kind === "notice" && notices[1].detail, "Summary request timed out");
  }

  let merged: MessageItem[] = [];
  merged = applyCompleteMessage(merged, {
    msg_id: "t2-preparation-error",
    role: "assistant",
    finish_reason: "error",
    preparation_error: { message: "流式中途的准备失败原因" },
    timestamp: 200,
  });
  assert.equal(merged[0].errorText, "流式中途的准备失败原因");
});

test("undelivered 用户消息保留未送达原因供气泡提示重发", () => {
  const m = normalizeMessage({
    msg_id: "u-undelivered",
    role: "user",
    kind: "undelivered",
    msg_content: "顺便把压缩也加上",
    undelivered: { reason: "turn_ended", failure: "AbortError" },
  });
  assert.equal(m.text, "顺便把压缩也加上");
  assert.equal(m.undeliveredReason, "turn_ended");
});

test("队列快照、暂停重发 client_intent 与去重 client_request_id 线格式", () => {
  const snap = parseQueueSnapshot({
    paused: true,
    pending_count: 2,
    items: [
      { item_id: "a", content: "第一条", status: "queued" },
      { itemId: "b", content: "第二条", status: "paused", failed_reason: "rate_limit" },
    ],
  });
  assert.equal(snap.paused, true);
  assert.equal(snap.pendingCount, 2);
  assert.equal(snap.items[1].itemId, "b");
  assert.equal(snap.items[1].failedReason, "rate_limit");

  assert.deepEqual(pausedQueueBody("keep"), { client_intent: "paused-queue-keep", clientIntent: "paused-queue-keep" });
  assert.deepEqual(pausedQueueBody("clear"), { client_intent: "paused-queue-clear", clientIntent: "paused-queue-clear" });

  const body = enqueueBody({ content: "排队内容", model: { provider_id: "p", model_id: "m" }, clientRequestId: "req-123" });
  assert.equal(body.client_request_id, "req-123");
  assert.equal(body.content, "排队内容");
  assert.equal("attachments" in body, false);
});

test("readSessionRunning 按 status.status_type === 1 读取服务端真实运行状态", () => {
  const raw = { sessions: [{ session_id: "s1", status: { status_type: 1 } }, { session_id: "s2", status: { status_type: 3 } }] };
  assert.equal(readSessionRunning(raw, "s1"), true);
  assert.equal(readSessionRunning(raw, "s2"), false);
  assert.equal(readSessionRunning(raw, "missing"), null);
});
