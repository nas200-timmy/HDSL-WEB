import type { ChatPart } from "../../types";

export interface ToolSourceItem {
  title?: string;
  url?: string;
  site?: string;
}

export function toolLabel(name?: string): string {
  const n = (name || "").toLowerCase();
  if (n === "search_web" || n === "search") return "联网搜索";
  if (n === "scrape_web" || n === "scrape" || n === "read_link") return "读取网页";
  return name || "工具";
}

export function toolQueryOf(part: ChatPart): string {
  const raw = part.arguments || "";
  if (!raw.trim()) return "";
  try {
    const o = JSON.parse(raw) as Record<string, unknown>;
    const str = (v: unknown) => (typeof v === "string" && v.trim() ? v.trim() : "");
    const direct = str(o.query) || str(o.q) || str(o.url) || str(o.command) || str(o.file_path) || str(o.path) || str(o.pattern);
    if (direct) return oneLine(direct);
    if (Array.isArray(o.queries)) {
      const joined = o.queries.map((x) => str(x)).filter(Boolean).join(" / ");
      if (joined) return oneLine(joined);
    }
  } catch {
    // 非完整 JSON 时按原文展示
  }
  return oneLine(raw);
}

function oneLine(s: string): string {
  const v = s.replace(/\s+/g, " ").trim();
  return v.length > 120 ? v.slice(0, 120) + "…" : v;
}

export function toolSourcesOf(part: ChatPart): ToolSourceItem[] {
  if (Array.isArray(part.sources) && part.sources.length > 0) return part.sources;
  const content = part.content || "";
  const start = content.indexOf("{");
  const end = content.lastIndexOf("}");
  if (start < 0 || end <= start) return [];
  try {
    const data = JSON.parse(content.slice(start, end + 1)) as { items?: unknown[] };
    if (Array.isArray(data.items)) {
      return data.items.filter((x): x is ToolSourceItem => Boolean(x && typeof x === "object" && typeof (x as ToolSourceItem).url === "string"));
    }
  } catch {
    // 非 JSON 输出不附带来源列表
  }
  return [];
}

export function toolStatusText(part: ChatPart): string {
  const s = part.status || (part.content ? "done" : "running");
  if (s === "preparing") return "准备调用…";
  if (s === "running") return "正在执行…";
  if (s === "error") return "失败";
  if (part.hits !== undefined && part.hits !== null) return `${part.hits} 条结果`;
  return "已完成";
}

export function legacyPartsOf(content?: string, reasoning?: string): ChatPart[] {
  const out: ChatPart[] = [];
  if (reasoning && reasoning.trim()) out.push({ type: "thinking", text: reasoning });
  if (content && content.trim()) out.push({ type: "text", text: content });
  return out;
}

export function displayPartsOf(parts?: ChatPart[], fallbackContent?: string, fallbackReasoning?: string): ChatPart[] {
  const cleaned = (parts ?? []).filter((p) => {
    if (p.type === "text" || p.type === "thinking") return Boolean(p.text && p.text.trim());
    if (p.type === "notice") return Boolean(p.text && p.text.trim());
    return true;
  });
  if (cleaned.length > 0) return cleaned;
  return legacyPartsOf(fallbackContent, fallbackReasoning);
}

export function plainTextFromParts(parts: ChatPart[]): string {
  return parts
    .filter((p) => p.type === "text" && p.text && p.text.trim())
    .map((p) => (p.text || "").trim())
    .join("\n\n");
}
