import test from "node:test";
import assert from "node:assert/strict";
import { collectUndoWorkspaceImpact } from "../src/rescue/undoImpact.ts";

test("按 path 聚合 Edit/Write/Patch/JsonEdit，同文件多次修改合并计数", () => {
  const r = collectUndoWorkspaceImpact([
    { name: "Read", args: { path: "A.java" }, result: {} },
    { name: "Write", args: { path: "A.java" }, result: { output: "ok" } },
    { name: "Edit", args: { path: "A.java" }, result: {} },
    { name: "Patch", args: { path: "b/c.ts" }, result: {} },
    { name: "JsonEdit", args: { path: "conf.json" }, result: {} },
  ]);
  assert.deepEqual(r.files, [
    { path: "A.java", action: "写入", times: 2 },
    { path: "b/c.ts", action: "补丁", times: 1 },
    { path: "conf.json", action: "JSON 修改", times: 1 },
  ]);
  assert.equal(r.shellRan, false);
});

test("prepared 占位或仍 pending 无结果的工具不算已落盘改动", () => {
  const r = collectUndoWorkspaceImpact([
    { name: "Write", args: { path: "planned.java" }, prepared: true, pending: true },
    { name: "Edit", args: { path: "interrupted.java" }, pending: true, result: {} },
    { name: "Edit", args: { path: "done.java" }, pending: false, result: { output: "ok" } },
  ]);
  assert.deepEqual(r.files.map((f) => f.path), ["done.java"]);
});

test("识别 git 写操作、shell 副作用与子代理标记", () => {
  const r = collectUndoWorkspaceImpact([
    { name: "Bash", args: { command: "ls -la" }, result: { output: "a" } },
    { name: "Git", args: { action: "commit", message: "x" }, result: { output: "ok" } },
    { name: "Agent", args: { prompt: "do" }, result: {} },
  ]);
  assert.equal(r.shellRan, true);
  assert.equal(r.gitMutated, true);
  assert.equal(r.subagentRan, true);
});
