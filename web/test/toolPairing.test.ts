import test from "node:test";
import assert from "node:assert/strict";
import { settleToolForCall, startToolForCall, finishTurnEntries } from "../src/rescue/toolPairing.ts";
import type { PairableTool } from "../src/rescue/toolPairing.ts";

function tools(entries: { kind: string }[]): PairableTool[] {
  return entries.filter((e) => e.kind === "tool") as PairableTool[];
}

test("并行 4 条同名 Bash 结果乱序/倒序回来也能按 callId 准确落位", () => {
  let entries: import("../src/rescue/toolPairing.ts").PairableEntry[] = [{ kind: "text", text: "先查一下" }];
  // 4 个 prepared 依次到达 → 4 个 tool_call（call-1..4）
  entries = [{ kind: "tool", name: "Bash", result: {}, pending: true, prepared: true },
    { kind: "tool", name: "Bash", result: {}, pending: true, prepared: true },
    { kind: "tool", name: "Bash", result: {}, pending: true, prepared: true },
    { kind: "tool", name: "Bash", result: {}, pending: true, prepared: true }];
  for (let i = 1; i <= 4; i++) {
    entries = startToolForCall(entries, "Bash", { command: `cmd-${i}` }, `call-${i}`);
  }
  assert.equal(tools(entries).length, 4, "prepared 占位行被复用而不是堆叠成 8 行");

  // 结果乱序回来：2 → 4 → 1 → 3
  for (const i of [2, 4, 1, 3]) {
    entries = settleToolForCall(entries, "Bash", `call-${i}`, { command: `cmd-${i}`, output: `out-${i}` }, 10 * i);
  }
  const list = tools(entries);
  for (let i = 0; i < 4; i++) {
    assert.equal(list[i].pending, false, `call-${i + 1} 不再 pending`);
    assert.equal(list[i].callId, `call-${i + 1}`);
    assert.deepEqual(list[i].args, { command: `cmd-${i + 1}` });
    assert.equal((list[i].result as { output: string }).output, `out-${i + 1}`);
    assert.equal(list[i].ms, 10 * (i + 1));
  }
});

test("结果缺 callId 时退回同名 FIFO 匹配，绝不落进错误的 prepared 或重复加行", () => {
  const entries = [
    { kind: "tool", name: "Bash", result: {}, pending: true, callId: "a", args: { command: "first" } },
    { kind: "tool", name: "Bash", result: {}, pending: true, callId: "b", args: { command: "second" } },
  ];
  const after1 = settleToolForCall(entries, "Bash", undefined, { output: "r1" });
  const after2 = settleToolForCall(after1, "Bash", undefined, { output: "r2" });
  assert.equal(tools(after2).length, 2, "不另造游离结果行");
  assert.equal((after2[0] as PairableTool).result.output, "r1");
  assert.equal((after2[1] as PairableTool).result.output, "r2");
});

test("同一结果重放时只更新 pending 行，不会覆盖已完成的同名下一行", () => {
  const settled = settleToolForCall(
    [
      { kind: "tool", name: "Bash", result: { output: "done" }, pending: false, callId: "a" },
      { kind: "tool", name: "Bash", result: {}, pending: true, callId: "b" },
    ],
    "Bash", undefined, { output: "dup" },
  );
  assert.equal((settled[0] as PairableTool).result.output, "done");
});

test("整轮结束后 finishTurnEntries 清掉未执行 prepared、把残留 pending 标为 interrupted", () => {
  const out = finishTurnEntries([
    { kind: "tool", name: "Bash", result: {}, pending: true, prepared: true },
    { kind: "tool", name: "Bash", result: {}, pending: true, prepared: false, callId: "running" },
    { kind: "tool", name: "Bash", result: { output: "ok" }, pending: false, callId: "done" },
  ]);
  assert.equal(out.length, 2);
  const stuck = out[0] as PairableTool;
  assert.equal(stuck.pending, false);
  assert.equal(stuck.result.interrupted, true);
});
