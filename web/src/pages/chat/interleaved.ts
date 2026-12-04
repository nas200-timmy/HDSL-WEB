// 交错时间线的纯逻辑：parts → 块。放在 .ts 里是为了能用 node --test 直接测
// （.tsx 会把 React 与 Markdown 渲染器一起拉进来）。

import type { ChatPart } from "../../types";

export type Source = { title?: string; url?: string; site?: string };

export type ToolItem = {
  name: string;
  query: string;
  hits: number;
  sources: Source[];
  durationMs?: number;
};

export type Block =
  | { kind: "text"; text: string }
  | { kind: "thinking"; text: string; durationMs?: number }
  | { kind: "tools"; items: ToolItem[] };

function parseQuery(argsJson?: string): string {
  if (!argsJson) return "";
  try {
    const args = JSON.parse(argsJson) as { query?: string; url?: string; queries?: string[] };
    return args.query || args.url || (args.queries ?? []).join("、") || "";
  } catch {
    return "";
  }
}

function parseHits(content?: string): Source[] {
  if (!content) return [];
  // tool content 前面有一句中文提示（“以下是「博查」返回的检索结果…”），
  // 直接 JSON.parse 会失败；截第一个 { 到最后一个 } 再解析。
  const start = content.indexOf("{");
  const end = content.lastIndexOf("}");
  if (start < 0 || end <= start) return [];
  try {
    const data = JSON.parse(content.slice(start, end + 1)) as { items?: Source[] };
    return Array.isArray(data.items) ? data.items : [];
  } catch {
    return [];
  }
}

/** parts → 交错块；连续的 tool 合成一组，text/thinking 各自成块，顺序不变。 */
export function blocksFromParts(parts: ChatPart[]): Block[] {
  const calls = new Map<string, ToolItem>();
  const blocks: Block[] = [];
  for (const part of parts) {
    if (part.type === "text") {
      if (part.text?.trim()) blocks.push({ kind: "text", text: part.text });
      continue;
    }
    if (part.type === "thinking") {
      if (part.text?.trim()) {
        blocks.push({ kind: "thinking", text: part.text, durationMs: part.durationMs });
      }
      continue;
    }
    if (part.type === "tool_calls") {
      for (const call of part.calls ?? []) {
        const item: ToolItem = {
          name: call.name, query: parseQuery(call.arguments), hits: 0, sources: [],
        };
        calls.set(call.id, item);
        const last = blocks[blocks.length - 1];
        if (last?.kind === "tools") last.items.push(item);
        else blocks.push({ kind: "tools", items: [item] });
      }
      continue;
    }
    if (part.type === "tool") {
      // tool 结果按 id 找回对应的那次调用，补上条数与来源
      const item = part.id ? calls.get(part.id) : undefined;
      const sources = part.sources ?? parseHits(part.content);
      if (item) {
        item.hits = part.hits ?? sources.length;
        item.sources = sources;
        item.durationMs = part.durationMs;
      }
    }
  }
  return blocks;
}


export function seconds(ms?: number): string {
  const value = Math.max(0, ms ?? 0) / 1000;
  return value < 10 ? `${value.toFixed(1)} 秒` : `${Math.round(value)} 秒`;
}

export function toolLabel(name: string): string {
  if (name === "scrape_web") return "读取网页";
  if (name === "search_web" || name === "web_search") return "搜索";
  return name;
}

export function groupTitle(items: ToolItem[]): string {
  const names = new Set(items.map((item) => item.name));
  if (names.size === 1) {
    const only = items[0].name;
    if (only === "scrape_web") return `读取了 ${items.length} 个网页`;
    if (only === "search_web" || only === "web_search") return `搜索了 ${items.length} 次`;
    return `${toolLabel(only)} × ${items.length}`;
  }
  return `执行了 ${items.length} 个步骤`;
}

