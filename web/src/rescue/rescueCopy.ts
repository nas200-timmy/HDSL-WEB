// 应急 Agent 回复复制：把一条回答（TimelineEntry[]）整理成可粘贴的文本。
//
// 多步执行中会产生多段正文（过程说明 + 最终结论），用户点「复制」通常要的是最后结论：
//   - finalAnswerText：最后一段非空正文（最终结论）；
//   - bubbleTextEntries：全部正文块拼接（含过程说明，不含思考与工具调用）；
//   - primaryAnswerText：有最终结论取最终结论，否则退回全部正文（复制按钮默认内容）；
//   - fullAnswerText：整个回答（含思考与每次工具调用的参数、输出），方便发给别的模型复盘。

import type { TimelineEntry } from "../studio/AssistantTimeline";
import { markdownToPlainText } from "../studio/copyText.ts";

type ToolTimelineEntry = Extract<TimelineEntry, { kind: "tool" }>;

/** 只拼接气泡正文块（不含思考、工具调用）。 */
export function bubbleTextEntries(entries: TimelineEntry[]): string {
  return entries
    .filter((entry): entry is Extract<TimelineEntry, { kind: "text" }> => entry.kind === "text")
    .map((entry) => entry.text.trim())
    .filter((text) => text !== "")
    .join("\n\n");
}

/** 最后一段非空正文（最终结论）；纯工具/思考阶段没有正文时返回空串。 */
export function finalAnswerText(entries: TimelineEntry[]): string {
  for (let i = entries.length - 1; i >= 0; i--) {
    const entry = entries[i];
    if (entry.kind === "text" && entry.text.trim() !== "") return entry.text.trim();
  }
  return "";
}

/** 「复制」主按钮默认内容：优先最终结论，没有则退回全部正文。 */
export function primaryAnswerText(entries: TimelineEntry[]): string {
  return finalAnswerText(entries) || bubbleTextEntries(entries);
}

function toolArgSummary(item: ToolTimelineEntry): string {
  const args = item.args;
  if (!args || Object.keys(args).length === 0) return "";
  if (typeof args.command === "string") return args.command;
  if (typeof args.path === "string") return args.path;
  if (typeof args.query === "string") return args.query;
  return JSON.stringify(args);
}

function toolResultText(item: ToolTimelineEntry): string {
  if (item.pending) return "（执行中…）";
  const result = item.result ?? {};
  if (typeof result.error === "string" && result.error !== "") {
    // JSON 形式的 error 直接展示 message/error 原文，比 {"error":"..."} 更易读。
    if (typeof result.message === "string") return `${result.error}: ${result.message}`;
    return result.error;
  }
  if (typeof result.output === "string" && result.output !== "") {
    const exit = typeof result.exitCode === "number" && result.exitCode !== 0
      ? `（退出码 ${result.exitCode}）\n` : "";
    return `${exit}${result.output.trim()}`;
  }
  const rest = { ...result };
  delete rest.diff;
  const diff = typeof result.diff === "string" && result.diff !== "" ? result.diff : "";
  const jsonText = Object.keys(rest).length > 0 ? JSON.stringify(rest, null, 2) : "";
  const pieces = [jsonText, diff].filter((part) => part !== "");
  return pieces.join("\n\n") || "（无输出）";
}

function pushToolBlock(
  out: string[],
  item: ToolTimelineEntry,
  labelOf: (name: string) => string,
  plain: boolean,
): void {
  const summary = toolArgSummary(item);
  const label = labelOf(item.name) || item.name;
  out.push(plain
    ? `【工具调用】${label}${summary ? `：${summary}` : ""}`
    : `**工具调用** \`${item.name}\`${summary ? ` · \`${summary.replace(/`/g, "\\`")}\`` : ""}`);
  if (item.args && Object.keys(item.args).length > 0 && item.name !== "Bash") {
    out.push(plain
      ? `参数：${JSON.stringify(item.args, null, 2)}`
      : `参数：\n\`\`\`json\n${JSON.stringify(item.args, null, 2)}\n\`\`\``);
  }
  const resultText = toolResultText(item);
  out.push(plain
    ? `结果：\n${resultText}`
    : `结果：\n\`\`\`\n${resultText.replace(/```/g, "ˋˋˋ")}\n\`\`\``);
}

/**
 * 生成整条回答（含工具调用）的文本：
 * - 思考块汇总到开头「思考过程」一节；
 * - 正文与工具调用按发生顺序排列，方便别的模型理解因果。
 */
export function fullAnswerText(
  entries: TimelineEntry[],
  labelOf: (name: string) => string,
  plain: boolean,
): string {
  const out: string[] = [];
  const thinking = entries
    .filter((entry): entry is Extract<TimelineEntry, { kind: "thinking" }> =>
      entry.kind === "thinking" && entry.text.trim() !== "")
    .map((entry) => entry.text.trim())
    .join("\n\n");
  if (thinking) {
    out.push(plain ? "【思考过程】" : "## 思考过程", plain ? thinking : thinking);
  }

  const body = plain
    ? (text: string) => markdownToPlainText(text)
    : (text: string) => text;
  for (const entry of entries) {
    if (entry.kind === "text") {
      const text = entry.text.trim();
      if (text === "") continue;
      out.push(plain ? body(text) : `## 回复\n\n${body(text)}`);
    } else if (entry.kind === "tool") {
      pushToolBlock(out, entry, labelOf, plain);
    }
  }
  return out.join("\n\n").trim();
}
