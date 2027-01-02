import type { MessageItem, ToolCallItem } from "./types";

function prettyJsonBlock(text: string, maxChars: number): string {
  let out = text;
  try {
    out = JSON.stringify(JSON.parse(text), null, 2);
  } catch {
    // 非 JSON 原文保留。
  }
  if (out.length > maxChars) return out.slice(0, maxChars) + `\n…（已截断，共 ${out.length} 字符）`;
  return out;
}

export type ActivityEntry =
  | { kind: "think"; key: string; text: string; thinkingMs?: number }
  | { kind: "tool"; key: string; tool: ToolCallItem };

export type TurnChunk =
  | { kind: "activity"; key: string; entries: ActivityEntry[]; label: string }
  | { kind: "text"; key: string; msg: MessageItem; streaming: boolean }
  | { kind: "notice"; key: string; label: string; detail?: string; tone?: "info" | "error" };

export type TurnSegment =
  | { kind: "user"; key: string; msg: MessageItem }
  | {
      kind: "assistant";
      key: string;
      chunks: TurnChunk[];
      durationMs?: number;
      hasActivity: boolean;
      running: boolean;
    };

export function toolCategory(name: string): "command" | "read" | "write" | "search" | "web" | "other" {
  const k = name.toLowerCase();
  if (/(bash|shell|terminal|exec|command|run_code|run_script)/.test(k)) return "command";
  if (/(write|edit|patch|replace|create_file|apply_patch|notebook)/.test(k)) return "write";
  if (/(grep|glob|search|find|list_dir|ls)/.test(k)) return "search";
  if (/(web_search|web_fetch|fetch|http|browser|url)/.test(k)) return "web";
  if (/(read|view|cat|open_file|get_file)/.test(k)) return "read";
  return "other";
}

export function toolActionLabel(tool: ToolCallItem): string {
  const running = tool.status === 1 || tool.status === 4 || tool.status === 5;
  const failed = tool.status === 3;
  const cat = toolCategory(tool.name);
  switch (cat) {
    case "command":
      return failed ? "执行失败" : running ? "正在执行" : "已执行";
    case "read":
      return failed ? "读取失败" : running ? "正在读取文件" : "已读取文件";
    case "write":
      return failed ? "修改失败" : running ? "正在修改文件" : "已编辑文件";
    case "search":
      return failed ? "搜索失败" : running ? "正在搜索" : "已搜索";
    case "web":
      return failed ? "访问失败" : running ? "正在访问网页" : "已访问网页";
    default:
      return failed ? "工具调用失败" : running ? `正在调用 ${tool.name}` : `已调用 ${tool.name}`;
  }
}

export function toolStatusText(status: number): string {
  switch (status) {
    case 1:
      return "执行中";
    case 2:
      return "已执行";
    case 3:
      return "执行失败";
    case 4:
      return "生成参数中";
    case 5:
      return "准备执行";
    default:
      return "已完成";
  }
}

function parseArgs(input: string): Record<string, unknown> | null {
  if (!input) return null;
  try {
    const v = JSON.parse(input);
    return v && typeof v === "object" && !Array.isArray(v) ? (v as Record<string, unknown>) : null;
  } catch {
    return null;
  }
}

function firstString(o: Record<string, unknown>, keys: string[]): string {
  for (const k of keys) {
    const v = o[k];
    if (typeof v === "string" && v.trim()) return v.trim();
  }
  return "";
}

export function shortFileLabel(p: string): string {
  const norm = p.replace(/\\/g, "/").replace(/\/+$/, "");
  const parts = norm.split("/").filter(Boolean);
  if (parts.length <= 2) return p;
  return parts.slice(-2).join("/");
}

/** 折叠工具行右侧的紧凑摘要（命令原样、文件带行范围，如 README.md (1～180)）。 */
export function toolLineSummary(tool: ToolCallItem): string {
  const o = parseArgs(tool.args);
  const cleanOneLine = (s: string) => {
    const one = s.replace(/\s+/g, " ").trim();
    return one.length > 110 ? one.slice(0, 110) + "…" : one;
  };
  if (o) {
    const cat = toolCategory(tool.name);
    if (cat === "command") {
      const cmd = firstString(o, ["command", "cmd", "script"]);
      if (cmd) return cleanOneLine(cmd);
    }
    if (cat === "read" || cat === "write") {
      const p = firstString(o, ["file_path", "filePath", "path", "filename"]);
      if (p) {
        let label = shortFileLabel(p);
        const off = o.offset ?? o.start_line ?? o.startLine;
        const endLine = o.end_line ?? o.endLine;
        const lim = o.limit;
        const start = typeof off === "number" && off > 0 ? off : 1;
        const end = typeof endLine === "number" ? endLine : typeof lim === "number" && lim > 0 ? start + lim - 1 : null;
        if (cat === "read" && end !== null && end >= start) label += `（${start}～${end}）`;
        return label;
      }
    }
    const s = firstString(o, ["pattern", "query", "url", "description", "prompt"]);
    if (s) return cleanOneLine(s);
  }
  const first = (tool.args || "").replace(/\s+/g, " ").trim();
  return first.length > 110 ? first.slice(0, 110) + "…" : first;
}

/** 展开卡「输入」区：优先给出可读的命令/参数文本而不是 JSON 大括号墙。 */
export function toolInputDetail(input: string): string {
  const o = parseArgs(input);
  if (!o) return (input || "").slice(0, 12000);
  const cmd = firstString(o, ["command", "cmd"]);
  if (cmd) {
    const lines = [cmd];
    for (const [k, v] of Object.entries(o)) {
      if (k === "command" || k === "cmd") continue;
      if (v === undefined || v === null || v === "") continue;
      if (typeof v === "string" || typeof v === "number" || typeof v === "boolean") {
        lines.push(`# ${k}: ${String(v).slice(0, 400)}`);
      }
    }
    return lines.join("\n").slice(0, 12000);
  }
  const entries = Object.entries(o).filter(([, v]) => v !== undefined && v !== null);
  if (entries.length > 0 && entries.every(([, v]) => ["string", "number", "boolean"].includes(typeof v))) {
    return entries
      .map(([k, v]) => {
        const s = String(v);
        return s.includes("\n") ? `${k}:\n${s}` : `${k}: ${s}`;
      })
      .join("\n")
      .slice(0, 12000);
  }
  return prettyJsonBlock(input, 12000);
}

/** 展开卡「输出」区：解出 content 文本块 / output / stdout 等真实文本，而非包装 JSON。 */
export function toolOutputText(result: string, maxChars = 12000): string {
  if (!result) return "";
  let out = result;
  const fromObj = (o: Record<string, unknown>): string => {
    if (typeof o.content === "string") return o.content;
    if (Array.isArray(o.content)) {
      const texts: string[] = [];
      for (const item of o.content) {
        if (typeof item === "string") texts.push(item);
        else if (item && typeof item === "object") {
          const r = item as Record<string, unknown>;
          if (typeof r.text === "string") texts.push(r.text);
          else if (typeof r.content === "string") texts.push(r.content);
        }
      }
      if (texts.length > 0) return texts.join("\n");
    }
    if (typeof o.output === "string") return o.output;
    if (typeof o.stdout === "string" || typeof o.stderr === "string") {
      return [o.stdout, o.stderr].filter((x) => typeof x === "string" && x.length > 0).join("\n");
    }
    if (typeof o.text === "string") return o.text;
    if (typeof o.result === "string") return o.result;
    return JSON.stringify(o, null, 2);
  };
  try {
    const parsed = JSON.parse(result);
    if (typeof parsed === "string") out = parsed;
    else if (parsed && typeof parsed === "object") out = fromObj(parsed as Record<string, unknown>);
  } catch {
    // 非 JSON 原文输出。
  }
  if (out.length > maxChars) return out.slice(0, maxChars) + `\n…（输出已截断，共 ${out.length} 字符）`;
  return out;
}

export function activitySummaryLabel(entries: ActivityEntry[]): string {
  let think = 0;
  let command = 0;
  let read = 0;
  let write = 0;
  let other = 0;
  for (const e of entries) {
    if (e.kind === "think") {
      think++;
      continue;
    }
    const cat = toolCategory(e.tool.name);
    if (cat === "command") command++;
    else if (cat === "read") read++;
    else if (cat === "write") write++;
    else other++;
  }
  const parts: string[] = [];
  if (think > 0) parts.push(`思考 ${think} 次`);
  if (read > 0) parts.push(`查看 ${read} 个文件`);
  if (command > 0) parts.push(`执行 ${command} 条命令`);
  if (write > 0) parts.push(`修改 ${write} 个文件`);
  if (other > 0) parts.push(`调用 ${other} 次工具`);
  return parts.length > 0 ? parts.join(", ") : "执行过程";
}

export function formatDurationText(ms: number): string {
  const sec = Math.max(1, Math.round(ms / 1000));
  if (sec < 60) return `${sec} 秒`;
  const m = Math.floor(sec / 60);
  const s = sec % 60;
  return s > 0 ? `${m} 分 ${s} 秒` : `${m} 分钟`;
}

const HOME_SLOGANS: Record<"morning" | "afternoon" | "evening" | "night", [string, string]> = {
  morning: ["今天的第一行代码，就交给我吧", "开工啦，今天也和你一起高效营业"],
  afternoon: ["下午好呀，卡住的代码发来看看", "下午状态在线，随时准备开工。"],
  evening: ["这个代码修完，今天就收工", "快收工了，剩下的我帮你收尾"],
  night: ["都半夜了，代码写完就收工", "全世界都睡了，让我把活儿悄悄干完。"],
};

export function pickHomeSlogan(date: Date, variant?: number): string {
  const h = date.getHours();
  const bucket = h >= 5 && h < 11 ? "morning" : h >= 11 && h < 17 ? "afternoon" : h >= 17 && h < 22 ? "evening" : "night";
  const idx = variant !== undefined ? (variant % 2 + 2) % 2 : Math.floor(Math.random() * 2);
  return HOME_SLOGANS[bucket][idx];
}

export function formatClockHHmm(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return "";
  const d = new Date(ts);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function noticeLabel(kind: string): string {
  return kind === "compaction_start" ? "正在压缩上下文…"
    : kind === "compaction" ? "上下文已压缩"
      : kind === "compaction_failed" ? "上下文压缩未完成"
        : "代码审查";
}

function flushActivity(buf: ActivityEntry[], chunks: TurnChunk[]) {
  if (buf.length === 0) return;
  const snapshot = [...buf];
  chunks.push({
    // 只取组内首个条目的稳定 key：绝不拼 chunks.length / snapshot.length，
    // 否则流式追加工具或正文时 key 变化会让 React 重建组件、清空用户展开状态。
    kind: "activity",
    key: `act-${snapshot[0].key}`,
    entries: snapshot,
    label: activitySummaryLabel(snapshot),
  });
  buf.length = 0;
}

export function buildTurnSegments(messages: MessageItem[], running: boolean): TurnSegment[] {
  const segments: TurnSegment[] = [];
  const n = messages.length;
  let lastNonUserIdx = -1;
  for (let i = 0; i < n; i++) {
    if (messages[i].role !== "user") lastNonUserIdx = i;
  }

  let i = 0;
  while (i < n) {
    const m = messages[i];
    if (m.role === "user") {
      segments.push({ kind: "user", key: m.id || `u-${i}`, msg: m });
      i++;
      continue;
    }
    const startIdx = i;
    const items: MessageItem[] = [];
    while (i < n && messages[i].role !== "user") {
      items.push(messages[i]);
      i++;
    }
    const endIdx = i - 1;
    let prevUserTs = 0;
    for (let j = startIdx - 1; j >= 0; j--) {
      if (messages[j].role === "user") {
        prevUserTs = messages[j].timestamp || 0;
        break;
      }
    }
    let lastTs = 0;
    let sumStepMs = 0;
    const chunks: TurnChunk[] = [];
    const buf: ActivityEntry[] = [];

    items.forEach((msg, localIdx) => {
      if (msg.systemEvent) return;
      if (msg.timestamp > lastTs) lastTs = msg.timestamp;
      if (msg.kind && (msg.kind.startsWith("compaction") || msg.kind.startsWith("review"))) {
        flushActivity(buf, chunks);
        const failed = msg.kind === "compaction_failed";
        chunks.push({
          kind: "notice",
          key: `nt-${msg.id || startIdx}-${localIdx}`,
          label: noticeLabel(msg.kind),
          ...(failed ? { tone: "error" as const, ...(msg.errorText ? { detail: msg.errorText } : {}) } : {}),
        });
        return;
      }
      if (msg.thinking) {
        buf.push({ kind: "think", key: `th-${msg.id || startIdx}-${localIdx}`, text: msg.thinking, thinkingMs: msg.thinkingMs });
      }
      if (msg.thinkingMs) sumStepMs += msg.thinkingMs;
      msg.toolCalls.forEach((t, ti) => {
        if (t.durationMs) sumStepMs += t.durationMs;
        buf.push({ kind: "tool", key: `tool-${msg.id || startIdx}-${localIdx}-${ti}`, tool: t });
      });
      if ((msg.text && msg.text.trim()) || msg.deliverables.length > 0) {
        flushActivity(buf, chunks);
        const isLastStreamingMsg = running && endIdx === lastNonUserIdx && localIdx === items.length - 1;
        chunks.push({
          kind: "text",
          key: `tx-${msg.id || startIdx}-${localIdx}`,
          msg,
          streaming: isLastStreamingMsg,
        });
      }
      if (msg.errorText || (msg.finishReason === "error" && !(msg.text && msg.text.trim()))) {
        flushActivity(buf, chunks);
        chunks.push({
          kind: "notice",
          key: `err-${msg.id || startIdx}-${localIdx}`,
          label: "本轮任务执行失败",
          tone: "error",
          detail: msg.errorText || "模型未返回具体错误信息",
        });
      }
    });
    flushActivity(buf, chunks);

    const isLastSegmentRunning = running && endIdx === lastNonUserIdx;
    if (isLastSegmentRunning && items.length > 0 && items[items.length - 1].role === "user") {
      // unreachable guard kept simple
    }
    let durationMs: number | undefined;
    if (prevUserTs > 0 && lastTs > prevUserTs && lastTs - prevUserTs < 3_600_000) {
      durationMs = lastTs - prevUserTs;
    } else if (sumStepMs > 0) {
      durationMs = sumStepMs;
    }

    // 如果最后一条 assistant 消息在运行中还没产生 text/tool/thinking 块，追加实时提示由渲染层处理。
    segments.push({
      kind: "assistant",
      key: items[0].id || `a-${startIdx}`,
      chunks,
      durationMs,
      hasActivity: chunks.some((c) => c.kind === "activity"),
      running: isLastSegmentRunning,
    });
  }
  return segments;
}
