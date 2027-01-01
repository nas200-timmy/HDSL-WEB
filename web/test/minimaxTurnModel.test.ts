import test from "node:test";
import assert from "node:assert/strict";
import {
  activitySummaryLabel,
  buildTurnSegments,
  formatDurationText,
  toolActionLabel,
  toolInputDetail,
  toolLineSummary,
  toolOutputText,
} from "../src/minimax/turnModel.ts";
import type { MessageItem, ToolCallItem } from "../src/minimax/types.ts";

function tool(id: string, name: string, args = "", status = 2, result = ""): ToolCallItem {
  return { id, name, status, args, result };
}

function msg(id: string, patch: Partial<MessageItem>): MessageItem {
  return {
    id,
    role: "assistant",
    text: "",
    thinking: "",
    timestamp: 1000,
    toolCalls: [],
    deliverables: [],
    canFork: false,
    canRewind: false,
    ...patch,
  };
}

test("连续非用户消息合并为一个回合，思考与工具聚成活动块、正文单独成块", () => {
  const segs = buildTurnSegments([
    msg("u1", { role: "user", text: "帮我查一下", timestamp: 10_000 }),
    msg("a1", { thinking: "先看目录", thinkingMs: 400, timestamp: 11_000 }),
    msg("a2", { toolCalls: [tool("t1", "bash", '{"command":"ls -la"}'), tool("t2", "read", '{"file_path":"src/README.md"}')], timestamp: 12_000 }),
    msg("a3", { text: "目录里有这些文件。", timestamp: 15_000 }),
  ], false);

  assert.equal(segs.length, 2);
  const asst = segs[1];
  assert.equal(asst.kind, "assistant");
  if (asst.kind !== "assistant") return;
  assert.deepEqual(asst.chunks.map((c) => c.kind), ["activity", "text"]);
  const act = asst.chunks[0];
  if (act.kind === "activity") assert.equal(act.label, "思考 1 次, 查看 1 个文件, 执行 1 条命令");
  assert.equal(asst.durationMs, 5000);
});

test("活动摘要统计中英文逗号分隔并区分各类工具", () => {
  const label = activitySummaryLabel([
    { kind: "think", key: "k1", text: "a" },
    { kind: "think", key: "k2", text: "b" },
    { kind: "tool", key: "t1", tool: tool("t1", "Edit", "{}") },
    { kind: "tool", key: "t2", tool: tool("t2", "WebSearch", "{}") },
  ]);
  assert.equal(label, "思考 2 次, 修改 1 个文件, 调用 1 次工具");
});

test("工具动作文案、文件行范围摘要与输入输出提取不输出大括号包装", () => {
  const bash = tool("b1", "bash", '{"command":"ls -la /data | head -20","description":"查看目录"}', 2, JSON.stringify({ content: [{ type: "text", text: "total 12\ndrwxr-xr-x 2 root root" }] }));
  assert.equal(toolActionLabel(bash), "已执行");
  assert.equal(toolLineSummary(bash), "ls -la /data | head -20");
  assert.ok(toolInputDetail(bash.args).startsWith("ls -la /data | head -20"));
  assert.ok(!toolInputDetail(bash.args).includes('"command"'));
  assert.equal(toolOutputText(bash.result), "total 12\ndrwxr-xr-x 2 root root");

  const rd = tool("r1", "read", '{"file_path":"/data/hdsl/README.md","offset":1,"limit":180}');
  assert.equal(toolActionLabel(rd), "已读取文件");
  assert.ok(toolLineSummary(rd).includes("（1～180）"));

  assert.equal(toolOutputText('{"stdout":"ok\\n","stderr":""}'), "ok\n");
  assert.equal(toolOutputText("纯文本输出"), "纯文本输出");
});

test("耗时与时间点格式化", () => {
  assert.equal(formatDurationText(152_000), "2 分 32 秒");
  assert.equal(formatDurationText(4_200), "4 秒");
});

test("流式追加工具/正文时活动分组与内部工具行 key 保持稳定（不重建不丢展开状态）", () => {
  const s1 = buildTurnSegments([
    msg("u1", { role: "user", text: "查一下", timestamp: 10_000 }),
    msg("a1", { thinking: "先看目录", timestamp: 11_000 }),
  ], true);
  const s2 = buildTurnSegments([
    msg("u1", { role: "user", text: "查一下", timestamp: 10_000 }),
    msg("a1", { thinking: "先看目录", toolCalls: [tool("", "bash", '{"command":"ls"}')], timestamp: 11_500 }),
    msg("a2", { toolCalls: [tool("t2", "bash", '{"command":"pwd"}')], timestamp: 12_000 }),
  ], true);
  const s3 = buildTurnSegments([
    msg("u1", { role: "user", text: "查一下", timestamp: 10_000 }),
    msg("a1", { thinking: "先看目录", toolCalls: [tool("t1-backfilled", "bash", '{"command":"ls"}')], timestamp: 11_500 }),
    msg("a2", { toolCalls: [tool("t2", "bash", '{"command":"pwd"}')], text: "结果如下", timestamp: 12_000 }),
  ], true);

  const a1 = s1[1].kind === "assistant" ? s1[1] : null;
  const a2 = s2[1].kind === "assistant" ? s2[1] : null;
  const a3 = s3[1].kind === "assistant" ? s3[1] : null;
  assert.ok(a1 && a2 && a3);

  // s2 中第一组在正文前 flush，s3 中该组因正文位置移动仍使用首个条目 key，不随 chunks.length / 条目数变化
  const groupS2 = a2.chunks.find((c) => c.kind === "activity")!;
  const groupS3 = a3.chunks.find((c) => c.kind === "activity")!;
  assert.equal(groupS2.key, groupS3.key, "追加工具与正文后分组 key 不得变化");

  // a1 在 s2 与 s3 之间的内部工具行 entry key 完全一致（即使 t.id 从空回填为正式 id）
  const entryKeysS2 = a2.chunks.flatMap((c) => (c.kind === "activity" ? c.entries.map((e) => e.key) : []));
  const entryKeysS3 = a3.chunks.flatMap((c) => (c.kind === "activity" ? c.entries.map((e) => e.key) : []));
  assert.ok(entryKeysS2.every((k) => entryKeysS3.includes(k)), "工具 id 回填时 entry key 也不能变");
});
