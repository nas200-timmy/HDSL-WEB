// assistant 消息的时间线渲染：正文、思考、工具组按发生顺序交错。
//
// 参照 Kimi Code 网页端的多步展示：连续的命令折叠成一行「运行了 N 条命令 · Xs」，
// 点开才展开每条；思考过程也是时间线上的一步；正在跑的那组自动展开并显示实时状态。
// 老消息没有 timeline（后端 4bec3c87 之前落库的），调用方退回旧排法。

import { useState } from "react";
import { Markdown } from "../pages/chat/Markdown";
import type { ChatSearchHit } from "../types";
import {
  ErrorIcon, ExtensionIcon, FolderIcon, PublicIcon, SearchIcon, TerminalIcon,
} from "../components/icons";
import { ShellStep, shellCommandSummary, shellStepState } from "./ShellStep";

export type TimelineEntry =
  | { kind: "text"; text: string }
  | { kind: "thinking"; text: string }
  | {
      kind: "tool";
      name: string;
      result: Record<string, unknown>;
      ms?: number;
      pending?: boolean;
      args?: Record<string, unknown>;
    };

type ToolEntry = Extract<TimelineEntry, { kind: "tool" }>;

type Block =
  | { kind: "text"; text: string }
  | { kind: "thinking"; text: string }
  | { kind: "tools"; items: ToolEntry[] };

/// 连续的 tool 条目合成一组；文本/思考各自成块，顺序保持不变。
function groupEntries(entries: TimelineEntry[]): Block[] {
  const blocks: Block[] = [];
  for (const entry of entries) {
    if (entry.kind === "tool") {
      const last = blocks[blocks.length - 1];
      if (last?.kind === "tools") last.items.push(entry);
      else blocks.push({ kind: "tools", items: [entry] });
      continue;
    }
    if (entry.kind === "text") {
      if (entry.text.trim() === "") continue;
      blocks.push({ kind: "text", text: entry.text });
      continue;
    }
    if (entry.text.trim() === "") continue;
    blocks.push({ kind: "thinking", text: entry.text });
  }
  return blocks;
}

function toolIcon(name: string) {
  if (name === "shell_exec") return <TerminalIcon size={14} />;
  if (name === "web_search" || name === "search_web") return <SearchIcon size={14} />;
  if (name === "asset_search" || name === "asset_view") return <FolderIcon size={14} />;
  if (name.startsWith("style_") || name.startsWith("character_")) return <ExtensionIcon size={14} />;
  return <PublicIcon size={14} />;
}

/// 一组里全是命令就说「命令」，全是同一个工具就说工具名，混着来就说「步骤」。
function groupTitle(items: ToolEntry[], labelOf: (name: string) => string): string {
  const names = new Set(items.map((item) => item.name));
  if (names.size === 1) {
    const only = items[0].name;
    if (only === "shell_exec") return `运行了 ${items.length} 条命令`;
    return `${labelOf(only)} × ${items.length}`;
  }
  return `执行了 ${items.length} 个步骤`;
}

function formatMs(ms: number): string {
  if (ms < 1000) return `${ms}ms`;
  const seconds = ms / 1000;
  return seconds < 10 ? `${seconds.toFixed(1)}s` : `${Math.round(seconds)}s`;
}

function totalMs(items: ToolEntry[]): number {
  return items.reduce((sum, item) => sum + (item.ms ?? 0), 0);
}

export function AssistantTimeline({
  entries, citations, sources, labelOf, live,
}: {
  entries: TimelineEntry[];
  citations: Record<string, string>;
  sources: ChatSearchHit[];
  labelOf: (name: string) => string;
  /** 这轮还在跑：最后一组保持展开，并在末尾显示实时状态行。 */
  live: boolean;
}) {
  const blocks = groupEntries(entries);
  const running = live ? runningTool(entries) : null;
  const doneCount = entries.filter((entry) => entry.kind === "tool" && !entry.pending).length;

  return (
    <div className="studio-timeline">
      {blocks.map((block, index) => {
        if (block.kind === "text") {
          return (
            <div className="chat-bubble studio-timeline-text" key={`t${index}`}>
              <Markdown content={block.text} citations={citations} sources={sources} />
            </div>
          );
        }
        if (block.kind === "thinking") {
          return <ThinkingBlock key={`k${index}`} text={block.text} />;
        }
        const isLast = index === blocks.length - 1;
        return (
          <ToolGroup
            key={`g${index}`}
            items={block.items}
            labelOf={labelOf}
            defaultOpen={live && isLast && block.items.some((item) => item.pending)}
          />
        );
      })}
      {running && (
        <div className="studio-timeline-live">
          <span className="studio-timeline-spinner" aria-hidden="true" />
          <span>正在{labelOf(running.name)}</span>
          {doneCount > 0 && <span className="studio-timeline-live-meta">已执行 {doneCount} 步</span>}
        </div>
      )}
    </div>
  );
}

function runningTool(entries: TimelineEntry[]): ToolEntry | null {
  for (let i = entries.length - 1; i >= 0; i--) {
    const entry = entries[i];
    if (entry.kind === "tool") return entry.pending ? entry : null;
  }
  return null;
}

/// 思考过程：默认折叠成一行，点开看全文。
function ThinkingBlock({ text }: { text: string }) {
  const [open, setOpen] = useState(false);
  return (
    <div className={`studio-think${open ? " is-open" : ""}`}>
      <button type="button" className="studio-think-head" onClick={() => setOpen(!open)}>
        <span className="studio-think-bulb" aria-hidden="true">💡</span>
        <span>思考过程</span>
        <span className="studio-think-chars">{text.length} 字</span>
      </button>
      {open && <div className="studio-think-body">{text}</div>}
    </div>
  );
}

function ToolGroup({
  items, labelOf, defaultOpen,
}: {
  items: ToolEntry[];
  labelOf: (name: string) => string;
  defaultOpen: boolean;
}) {
  const [open, setOpen] = useState(defaultOpen);
  const ms = totalMs(items);
  const failed = items.filter((item) => !item.pending && isFailure(item)).length;
  return (
    <div className={`studio-toolgroup${open ? " is-open" : ""}`}>
      <button type="button" className="studio-toolgroup-head" onClick={() => setOpen(!open)}>
        <span className="studio-toolgroup-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        <span className="studio-toolgroup-title">{groupTitle(items, labelOf)}</span>
        {ms > 0 && <span className="studio-toolgroup-ms">· {formatMs(ms)}</span>}
        {failed > 0 && (
          <span className="studio-toolgroup-failed">· {failed} 条未成功</span>
        )}
      </button>
      {open && (
        <div className="studio-toolgroup-body">
          {items.map((item, index) => (
            <ToolRow key={index} item={item} labelOf={labelOf} />
          ))}
        </div>
      )}
    </div>
  );
}

function isFailure(item: ToolEntry): boolean {
  const result = item.result ?? {};
  if (typeof result.error === "string" && result.error) return true;
  if (item.name === "shell_exec" && typeof result.exitCode === "number") {
    return result.exitCode !== 0;
  }
  return false;
}

function ToolRow({
  item, labelOf,
}: {
  item: ToolEntry;
  labelOf: (name: string) => string;
}) {
  const [open, setOpen] = useState(false);
  const summary = item.name === "shell_exec"
    ? shellCommandSummary(item.pending ? { command: item.args?.command } : item.result ?? {})
    : labelOf(item.name);
  const state = item.pending
    ? "运行中…"
    : item.name === "shell_exec"
      ? shellStepState(item.result ?? {})
      : isFailure(item) ? "失败" : "完成";
  return (
    <div className={`studio-toolrow${item.pending ? " is-running" : ""}`}>
      <button type="button" className="studio-toolrow-head" onClick={() => setOpen(!open)}>
        <span className="studio-toolrow-icon" aria-hidden="true">
          {item.pending
            ? <span className="studio-timeline-spinner" />
            : isFailure(item) ? <ErrorIcon size={14} /> : toolIcon(item.name)}
        </span>
        <span className="studio-toolrow-name">{summary}</span>
        <span className="studio-toolrow-state">{state}</span>
        {item.ms != null && item.ms > 0 && (
          <span className="studio-toolrow-ms">{formatMs(item.ms)}</span>
        )}
      </button>
      {open && (
        <div className="studio-toolrow-body">
          {item.pending ? (
            <pre className="studio-step-result">{JSON.stringify(item.args ?? {}, null, 2)}</pre>
          ) : item.name === "shell_exec" ? (
            <ShellStep result={item.result ?? {}} />
          ) : (
            <pre className="studio-step-result">{JSON.stringify(item.result ?? {}, null, 2)}</pre>
          )}
        </div>
      )}
    </div>
  );
}

/// 从落库的 tool_calls_json 里读回时间线；老消息没有这个字段就返回 null。
export function parseTimeline(raw: string | null): TimelineEntry[] | null {
  if (!raw) return null;
  try {
    const parsed = JSON.parse(raw) as { timeline?: TimelineEntry[] };
    return Array.isArray(parsed?.timeline) && parsed.timeline.length > 0
      ? parsed.timeline : null;
  } catch {
    return null;
  }
}

/// 供调用方在流式过程中构造时间线：同类相邻的文本/思考合并。
export function pushTimelineText(
  entries: TimelineEntry[], kind: "text" | "thinking", delta: string
): TimelineEntry[] {
  if (!delta) return entries;
  const last = entries[entries.length - 1];
  if (last && last.kind === kind) {
    return [...entries.slice(0, -1), { ...last, text: last.text + delta }];
  }
  return [...entries, { kind, text: delta }];
}

export function pushTimelineTool(
  entries: TimelineEntry[], item: ToolEntry
): TimelineEntry[] {
  return [...entries, item];
}

/// 结果到达：把最后一条同名 pending 落成结果；没有就追加。
export function settleTimelineTool(
  entries: TimelineEntry[], name: string, result: Record<string, unknown>, ms?: number
): TimelineEntry[] {
  for (let i = entries.length - 1; i >= 0; i--) {
    const entry = entries[i];
    if (entry.kind === "tool" && entry.pending && entry.name === name) {
      const settled: ToolEntry = { kind: "tool", name, result, ms };
      return [...entries.slice(0, i), settled, ...entries.slice(i + 1)];
    }
  }
  return [...entries, { kind: "tool", name, result, ms }];
}
