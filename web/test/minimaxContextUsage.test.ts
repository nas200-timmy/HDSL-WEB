import test from "node:test";
import assert from "node:assert/strict";
import {
  buildContextSegments,
  classifyCompactionError,
  extractContextUsage,
  snapshotFromMessages,
} from "../src/minimax/contextUsage.ts";
import { normalizeMessage } from "../src/minimax/normalize.ts";
import {
  applyCompleteMessage,
  applyStreamChunk,
  mergeServerMessages,
} from "../src/minimax/timeline.ts";

const sampleUsage = {
  context_window_tokens: 200000,
  used_tokens: 42310,
  total_count_source: "PROVIDER_USAGE_ANCHORED",
  components: [
    { kind: "SYSTEM_PROMPT", tokens: 6200 },
    { kind: "TOOLS", tokens: 9800 },
    { kind: "MEMORY", tokens: 2310 },
    { kind: "MESSAGES", tokens: 24000 },
  ],
};

test("normalizeMessage 从顶层 context_usage 与 raw_json 双路径提取占用与组件", () => {
  const direct = normalizeMessage({ msg_id: "m1", role: "assistant", msg_content: "hi", context_usage: sampleUsage });
  assert.equal(direct.contextUsed, 42310);
  assert.equal(direct.contextWindow, 200000);
  assert.equal(direct.contextSource, "PROVIDER_USAGE_ANCHORED");
  assert.equal(direct.contextComponents?.length, 4);

  const viaRaw = normalizeMessage({
    msg_id: "m2",
    role: "assistant",
    msg_content: "hi",
    raw_json: JSON.stringify({ context_usage: { ...sampleUsage, used_tokens: 50000 } }),
  });
  assert.equal(viaRaw.contextUsed, 50000);

  assert.equal(extractContextUsage({ context_usage: { used_tokens: 100, context_window_tokens: 0 } }), undefined);
});

test("流式 chunk 实时更新 context_usage，完整帧与旧快照均不冲掉它", () => {
  let list = applyStreamChunk([], { msg_id: "a1", msg_content: "第一步" });
  assert.equal(list[0].contextUsed, undefined);

  list = applyStreamChunk(list, {
    msg_id: "a1",
    msg_content: "进行中",
    context_usage: sampleUsage,
  });
  assert.equal(list[0].text, "第一步进行中");
  assert.equal(list[0].contextUsed, 42310);

  // 工具轮次之后的下一次模型请求带来新的 context_usage
  list = applyStreamChunk(list, {
    msg_id: "a1",
    context_usage: { ...sampleUsage, used_tokens: 61200 },
  });
  assert.equal(list[0].contextUsed, 61200);

  // 服务端旧快照尚未落盘最新 context_usage 时，不冲掉本地实时值
  const staleServer = [normalizeMessage({ msg_id: "a1", role: "assistant", msg_content: "第一步" })];
  const mergedLive = mergeServerMessages(staleServer, list, true);
  assert.equal(mergedLive[0].contextUsed, 61200);

  // 完整落库帧本身没带 context_usage 时也保留流式已测到的值
  list = applyCompleteMessage(list, { msg_id: "a1", role: "assistant", msg_content: "第一步完成" });
  assert.equal(list[0].contextUsed, 61200);
});

test("snapshotFromMessages 与官方 swa 一致取最后一条带占用的消息", () => {
  const messages = [
    normalizeMessage({ msg_id: "1", role: "assistant", context_usage: { ...sampleUsage, used_tokens: 1000 } }),
    normalizeMessage({ msg_id: "u1", role: "user", msg_content: "问" }),
    normalizeMessage({ msg_id: "2", role: "assistant", msg_content: "正在输出", context_usage: { ...sampleUsage, used_tokens: 2500 } }),
    normalizeMessage({ msg_id: "u2", role: "user", msg_content: "插话" }),
  ];
  const snap = snapshotFromMessages(messages);
  assert.equal(snap?.usedTokens, 2500);
  assert.equal(snap?.contextWindowTokens, 200000);
});

test("buildContextSegments 分段比例不溢出窗口", () => {
  const snap = snapshotFromMessages([
    normalizeMessage({
      msg_id: "m",
      context_usage: {
        ...sampleUsage,
        used_tokens: 40000,
        // 故意让组件之和大于 usedTokens，验证归一化不溢出
        components: [
          { kind: "SYSTEM_PROMPT", tokens: 30000 },
          { kind: "TOOLS", tokens: 30000 },
          { kind: "MESSAGES", tokens: 30000 },
        ],
      },
    }),
  ]);
  const segs = buildContextSegments(snap);
  assert.equal(segs.length, 3);
  const sumRatio = segs.reduce((s, x) => s + x.windowRatio, 0);
  assert.ok(Math.abs(sumRatio - 0.2) < 1e-6, `ratio sum=${sumRatio}`);

  const noComp = buildContextSegments({ usedTokens: 50000, contextWindowTokens: 200000, components: [] });
  assert.equal(noComp.length, 1);
  assert.equal(noComp[0].windowRatio, 0.25);
});

test("classifyCompactionError 区分无可压缩、正在压缩、会话忙与超时", () => {
  assert.equal(classifyCompactionError(400, "NOTHING_TO_COMPACT", "Nothing to compact").kind, "nothing");
  assert.equal(classifyCompactionError(409, "local_session_compacting", "Session compaction is active").kind, "compacting");
  assert.equal(classifyCompactionError(409, "local_session_busy", "Session already has an active Turn").kind, "busy");
  assert.equal(classifyCompactionError(409, undefined, "Session already has an active Turn. Retry with queueing").kind, "busy");
  assert.equal(classifyCompactionError(502, undefined, "等待 MiniMax 运行时响应头超时").kind, "timeout");
  assert.equal(classifyCompactionError(500, "INTERNAL_ERROR", "internal error").kind, "error");
});
