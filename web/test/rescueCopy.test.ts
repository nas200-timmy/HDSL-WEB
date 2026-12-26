import test from "node:test";
import assert from "node:assert/strict";
import { bubbleTextEntries, fullAnswerText } from "../src/rescue/rescueCopy.ts";
import type { TimelineEntry } from "../src/studio/AssistantTimeline.tsx";

const labelOf = (name: string) => (name === "Bash" ? "运行命令" : name);

const entries: TimelineEntry[] = [
  { kind: "thinking", text: "先查一下文件" },
  { kind: "text", text: "第一段 **加粗** 结论。" },
  {
    kind: "tool", name: "Bash",
    args: { command: "ls -la" },
    result: { command: "ls -la", exitCode: 0, output: "a.txt\n" },
    ms: 12,
  },
  { kind: "text", text: "看到 `a.txt`。" },
];

test("bubbleTextEntries 只取气泡正文，不含思考与工具", () => {
  assert.equal(bubbleTextEntries(entries), "第一段 **加粗** 结论。\n\n看到 `a.txt`。");
  assert.equal(bubbleTextEntries([{ kind: "thinking", text: "只有思考" }]), "");
});

test("fullAnswerText Markdown 版包含思考、工具参数与输出", () => {
  const md = fullAnswerText(entries, labelOf, false);
  assert.ok(md.includes("## 思考过程"));
  assert.ok(md.includes("先查一下文件"));
  assert.ok(md.includes("## 回复\n\n第一段 **加粗** 结论。"));
  assert.ok(md.includes("`Bash`"));
  assert.ok(md.includes("ls -la"));
  assert.ok(md.includes("a.txt"));
});

test("fullAnswerText 纯文本版剥掉排版记号且保留工具结果", () => {
  const plain = fullAnswerText(entries, labelOf, true);
  assert.ok(plain.includes("【思考过程】"));
  assert.ok(plain.includes("第一段 加粗 结论。"));
  assert.ok(!plain.includes("**"));
  assert.ok(plain.includes("【工具调用】运行命令：ls -la"));
  assert.ok(plain.includes("a.txt"));
});
