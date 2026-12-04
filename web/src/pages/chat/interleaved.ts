// 交错时间线的纯逻辑：parts → 「正文块 / 步骤块」交替的序列。
//
// 步骤块直接交给原有的 Timeline 组件渲染（同一套 .chat-timeline-* 样式：容器一条
// 竖线、标题前的 ▸ 三角、正文无额外边框），这里只负责把正文按轮次插回原来的位置。
// 放在 .ts 里是为了能用 node --test 直接测（.tsx 会把 React 拉进来）。

import type { ChatPart } from "../../types";
import type { TimelineStep } from "./Timeline";

export type InterleavedBlock =
  | { kind: "text"; text: string }
  | { kind: "steps"; steps: TimelineStep[] };

function parseQuery(argsJson?: string): string {
  if (!argsJson) return "";
  try {
    const args = JSON.parse(argsJson) as { query?: string; url?: string; queries?: string[] };
    return args.query || args.url || (args.queries ?? []).join("、") || "";
  } catch {
    return "";
  }
}

function parseHits(content?: string): { title?: string; url?: string; site?: string }[] {
  if (!content) return [];
  // tool content 前面有一句中文提示（“以下是「博查」返回的检索结果…”），
  // 直接 JSON.parse 会失败；截第一个 { 到最后一个 } 再解析。
  const start = content.indexOf("{");
  const end = content.lastIndexOf("}");
  if (start < 0 || end <= start) return [];
  try {
    const data = JSON.parse(content.slice(start, end + 1)) as {
      items?: { title?: string; url?: string; site?: string }[];
    };
    return Array.isArray(data.items) ? data.items : [];
  } catch {
    return [];
  }
}

/**
 * parts → 交错块。thinking / tool_calls / tool 攒成一段步骤（交给 Timeline），
 * 遇到 text 就先把步骤落块、再放正文，顺序保持不变。
 */
export function blocksFromParts(parts: ChatPart[]): InterleavedBlock[] {
  const blocks: InterleavedBlock[] = [];
  const calls = new Map<string, { step: TimelineStep }>();
  let pending: TimelineStep[] = [];
  let index = 0;

  const flushSteps = () => {
    if (pending.length > 0) {
      blocks.push({ kind: "steps", steps: pending });
      pending = [];
    }
  };

  for (const part of parts) {
    if (part.type === "text") {
      if (!part.text?.trim()) continue;
      flushSteps();
      blocks.push({ kind: "text", text: part.text });
      continue;
    }
    if (part.type === "thinking") {
      if (!part.text?.trim()) continue;
      pending.push({
        kind: "thinking",
        id: `t${index++}`,
        round: 0,
        text: part.text,
        durationMs: part.durationMs,
      });
      continue;
    }
    if (part.type === "tool_calls") {
      for (const call of part.calls ?? []) {
        const step: TimelineStep = {
          kind: "tool",
          id: `s${index++}`,
          round: 0,
          name: call.name,
          query: parseQuery(call.arguments),
          hits: 0,
        };
        calls.set(call.id, { step });
        pending.push(step);
      }
      continue;
    }
    if (part.type === "tool") {
      // 结果按 id 找回对应的那次调用，补上条数与来源（倒序回来也不会串台）
      const found = part.id ? calls.get(part.id) : undefined;
      const sources = part.sources ?? parseHits(part.content);
      if (found) {
        found.step.hits = part.hits ?? sources.length;
        found.step.sources = sources;
      }
    }
  }
  flushSteps();
  return blocks;
}
