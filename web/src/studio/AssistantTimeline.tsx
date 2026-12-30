// assistant 消息的时间线渲染：正文、思考、工具组按发生顺序交错。
//
// 参照 Kimi Code 网页端的多步展示：连续的命令折叠成一行「运行了 N 条命令 · Xs」，
// 点开才展开每条；思考过程也是时间线上的一步；正在跑的那组自动展开并显示实时状态。
// 老消息没有 timeline（后端 4bec3c87 之前落库的），调用方退回旧排法。

import { memo, useEffect, useRef, useState, type ReactNode } from "react";
import { StreamingMarkdown } from "../pages/chat/Markdown";
import { modelDisplayName } from "../pages/chat/modelDisplay";
import { thinkingLabel } from "../pages/chat/ThinkingPicker";
import type { ChatSearchHit } from "../types";
import {
  AddCircleIcon, CheckIcon, EditIcon, ErrorIcon, ExtensionIcon, FolderIcon, LightbulbIcon, PublicIcon, SearchIcon, TerminalIcon,
} from "../components/icons";
import { DiffView, diffStats } from "./DiffView";
import { WriteFileCard } from "./WriteFileCard";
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
      /** 只见到工具名、还没真正开始执行（tool_prepare）。结束时没被执行的要清掉。 */
      prepared?: boolean;
      /** 工具调用 id（有它时 `Agent` 行可以跳转到对应子 Agent 的详情）。 */
      callId?: string;
    };

type ToolEntry = Extract<TimelineEntry, { kind: "tool" }>;

/// 子 Agent 的实时摘要（卡片上显示的状态、模型与思考挡位），按工具调用 id 关联。
export interface AgentCardInfo {
  id: string;
  status: string;
  model?: string | null;
  reasoningLevel?: string | null;
  subagentType?: string | null;
  runInBackground?: boolean;
  runCount?: number;
}

type Block =
  | { kind: "text"; text: string }
  | { kind: "thinking"; text: string }
  | { kind: "tools"; items: ToolEntry[] }
  | { kind: "agents"; items: ToolEntry[] };

/// 连续的 tool 条目合成一组；文本/思考各自成块，顺序保持不变。
/// `Agent` 工具单独成块（Agent 卡片组），不和普通工具混在一起。
function groupEntries(entries: TimelineEntry[]): Block[] {
  const blocks: Block[] = [];
  for (const entry of entries) {
    if (entry.kind === "tool") {
      const last = blocks[blocks.length - 1];
      if (entry.name === "Agent") {
        if (last?.kind === "agents") last.items.push(entry);
        else blocks.push({ kind: "agents", items: [entry] });
        continue;
      }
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

/// 查询/执行类工具在不同入口里可能叫 shell_exec（Studio）或 Bash（Rescue）。
export function isShellTool(name: string): boolean {
  return name === "shell_exec" || name === "Bash";
}

/// Bash 里执行单条 git 命令（如 `git status`、`cd /repo && git log --oneline -5`）时返回其 git 命令文本，
/// 让前端按 Git 卡片样式展示（标题 Git · git log、正文直接输出 git 结果），与内置 Git 工具一致；
/// 多命令管道 / 混合 shell 脚本不强行套 Git 样式，仍走普通 shell 展示。返回 null 表示普通 shell 命令。
function bashGitSummary(item: ToolEntry, result: Record<string, unknown>): string | null {
  if (!isShellTool(item.name)) return null;
  const raw = typeof item.args?.command === "string" ? item.args.command
    : typeof result.command === "string" ? result.command : "";
  const text = raw.trim();
  if (!text || text.includes("\n")) return null;
  // 允许 `cd <dir> && git ...` 形式；禁止其它命令串联（管道 |、重定向 > 等仍按 shell 展示）
  if (/[|<>]/.test(text.replace(/"(?:[^"\\]|\\.)*"/g, "").replace(/'[^']*'/g, ""))) return null;
  const parts = text.split(/&&/);
  const gitPart = parts[parts.length - 1].trim();
  for (let i = 0; i < parts.length - 1; i++) {
    if (!parts[i].trim().startsWith("cd ")) return null;
  }
  if (!/^git(\s|$)/.test(gitPart)) return null;
  return gitPart.length > 72 ? gitPart.slice(0, 72) + "…" : gitPart;
}

function BranchGitIcon({ size = 14 }: { size?: number }) {
  return (
    <svg width={size} height={size} viewBox="0 0 24 24" fill="none" stroke="currentColor"
      strokeWidth="2" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
      <circle cx="6" cy="6" r="3" />
      <circle cx="6" cy="18" r="3" />
      <circle cx="18" cy="6" r="3" />
      <path d="M6 9v6" />
      <path d="M15.5 8.5A5.5 5.5 0 0 0 10 6" />
      <path d="M6 18h4a4 4 0 0 0 4-4v-5" />
    </svg>
  );
}

function toolIcon(name: string) {
  if (isShellTool(name)) return <TerminalIcon size={14} />;
  if (name === "Edit") return <EditIcon size={14} />;
  if (name === "Write") return <AddCircleIcon size={14} />;
  if (name === "web_search" || name === "search_web" || name === "Grep" || name === "Glob" || name === "FetchURL") {
    return <SearchIcon size={14} />;
  }
  if (name === "asset_search" || name === "asset_view" || name === "Read") {
    return <FolderIcon size={14} />;
  }
  if (name.startsWith("style_") || name.startsWith("character_") || name === "TodoList"
      || name === "AskUserQuestion" || name === "ExitPlanMode" || name === "Agent") {
    return <ExtensionIcon size={14} />;
  }
  return <PublicIcon size={14} />;
}

/// 一组里全是命令就说「命令」，全是同一个工具就说工具名，混着来就说「步骤」。
function groupTitle(items: ToolEntry[], labelOf: (name: string) => string): string {
  const names = new Set(items.map((item) => item.name));
  if (names.size === 1) {
    const only = items[0].name;
    if (isShellTool(only)) return `运行了 ${items.length} 条命令`;
    return `${labelOf(only)} × ${items.length}`;
  }
  return `执行了 ${items.length} 个步骤`;
}

function formatMs(ms: number): string {
  if (ms < 1000) return `${ms}ms`;
  const seconds = ms / 1000;
  return seconds < 10 ? `${seconds.toFixed(1)}s` : `${Math.round(seconds)}s`;
}

export const AssistantTimeline = memo(function AssistantTimeline({
  entries, citations, sources, labelOf, live, onOpenAgent, agents, textActions, toolExtra, variant = "bubble",
}: {
  entries: TimelineEntry[];
  citations: Record<string, string>;
  sources: ChatSearchHit[];
  labelOf: (name: string) => string;
  /** 这轮还在跑：最后一组保持展开，并在末尾显示实时状态行。 */
  live: boolean;
  /** 点 `Agent` 工具行上的「查看子 Agent」时回调（参数是工具调用 id）。 */
  onOpenAgent?: (callId: string) => void;
  /** 子 Agent 摘要（按工具调用 id 关联）：Agent 卡片显示运行状态、模型与思考挡位。 */
  agents?: Record<string, AgentCardInfo>;
  /** 可选：每个正文气泡正下方渲染的操作区（不传则保持原样，Studio 调用不受影响）。 */
  textActions?: (text: string) => ReactNode;
  /** 可选：每组工具行正下方渲染的附加卡片（如 Rescue 的 present 交付卡片；不传则不渲染）。 */
  toolExtra?: (items: { name: string; result?: Record<string, unknown>; pending?: boolean }[]) => ReactNode;
  /**
   * bubble（默认）：正文包一层独立气泡卡，思考走 Markdown 渲染（Studio 保持原样）；
   * prose：正文直接平铺成无框段落、思考用纯文本渲染，避免多步回复散成一堆卡片。
   */
  variant?: "bubble" | "prose";
}) {
  const blocks = groupEntries(entries);
  const running = live ? runningTool(entries) : null;
  const doneCount = entries.filter((entry) => entry.kind === "tool" && !entry.pending).length;
  const prose = variant === "prose";

  return (
    <div className="studio-timeline">
      {blocks.map((block, index) => {
        const isLast = index === blocks.length - 1;
        if (block.kind === "text") {
          if (prose) {
            return (
              <div className="studio-timeline-text-item is-prose" key={`t${index}`}>
                <div className="studio-timeline-prose">
                  <StreamingMarkdown content={block.text} streaming={live && isLast} citations={citations} sources={sources} breaks />
                </div>
                {textActions ? <div className="studio-timeline-text-actions">{textActions(block.text)}</div> : null}
              </div>
            );
          }
          return (
            <div className="studio-timeline-text-item" key={`t${index}`}>
              <div className="chat-bubble studio-timeline-text">
                <StreamingMarkdown content={block.text} streaming={live && isLast} citations={citations} sources={sources} />
              </div>
              {textActions ? <div className="studio-timeline-text-actions">{textActions(block.text)}</div> : null}
            </div>
          );
        }
        if (block.kind === "thinking") {
          // 只有最后一块思考才算「正在想」；前面的早已结束。
          return (
            <ThinkingBlock key={`k${index}`} text={block.text}
              live={live && index === blocks.length - 1} plain={prose} />
          );
        }
        if (block.kind === "agents") {
          return (
            <AgentGroup
              key={`a${index}`}
              items={block.items}
              labelOf={labelOf}
              live={live && isLast}
              agents={agents}
              onOpenAgent={onOpenAgent}
            />
          );
        }
        return (
          <div key={`g${index}`}>
            <ToolGroup
              items={block.items}
              labelOf={labelOf}
              live={live && isLast}
              turnLive={live}
              autoOpen={live && isLast && block.items.some((item) => item.pending)}
              onOpenAgent={onOpenAgent}
            />
            {toolExtra ? toolExtra(block.items) : null}
          </div>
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
});

function runningTool(entries: TimelineEntry[]): ToolEntry | null {
  for (let i = entries.length - 1; i >= 0; i--) {
    const entry = entries[i];
    if (entry.kind === "tool") return entry.pending ? entry : null;
  }
  return null;
}

/// 自动展开只在「这一步还在跑（live）」期间成立：下一步一来（思考→正文/工具、工具组
/// →下一步）或本轮结束，live 一落回 false 就同帧折回默认折叠——和面板聊天 Timeline
/// 的「锁存只在这一轮内生效」同一套语义，让人一眼看出模型还在动、没卡死，也不至于整
/// 屏都是展开的长思考。手动点过就以手动为准。
///
/// @param autoOpen 这一步是否值得自动展开（思考：是；工具组：组里还有 pending 的调用）
/// @param live     这一步是不是当前正在跑的最后一步
function useLiveOpen(autoOpen: boolean, live: boolean): [boolean, () => void] {
  const [manual, setManual] = useState<boolean | null>(null);
  // 本轮内展开过就记一笔：工具组跑完后到下一步开始之前保持可见，别刚跑完就折。
  const [seen, setSeen] = useState(false);
  // 派生状态：prop 变化时在 render 阶段同步一次（React 认可的写法），立即重渲染。
  if (live && autoOpen && !seen) setSeen(true);
  if (!live && seen) setSeen(false);
  const open = manual ?? (live && (autoOpen || seen));
  return [open, () => setManual(!open)];
}

/// 思考过程：是当前这一步时自动展开并滚到底；下一步开始（或本轮结束）自动折起。
/// 手动点过就以手动为准。
function ThinkingBlock({ text, live, plain = false }: { text: string; live: boolean; plain?: boolean }) {
  const [open, toggle] = useLiveOpen(live, live);
  const bodyRef = useRef<HTMLDivElement | null>(null);

  // 流式时跟着滚到底，否则只能看到开头几行、以为它停住了。
  useEffect(() => {
    if (!open || !live) return;
    const el = bodyRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [text, open, live]);

  return (
    <div className={`studio-think${open ? " is-open" : ""}${live ? " is-live" : ""}`}>
      <button
        type="button"
        className="studio-think-head"
        onClick={toggle}
      >
        <span className="studio-toolgroup-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        <span className="studio-think-bulb" aria-hidden="true"><LightbulbIcon size={14} /></span>
        <span>思考过程</span>
        {live
          ? <span className="studio-think-chars"><span className="studio-timeline-spinner" aria-hidden="true" />思考中…</span>
          : <span className="studio-think-chars">{text.length} 字</span>}
      </button>
      {open && (plain
        ? <div className="studio-think-body studio-think-plain" ref={bodyRef}>{text}</div>
        : <div className="studio-think-body md-think-body" ref={bodyRef}><StreamingMarkdown content={text} streaming={live} className="studio-think-md" /></div>
      )}
    </div>
  );
}

function ToolGroup({
  items, labelOf, live, turnLive, autoOpen, onOpenAgent,
}: {
  items: ToolEntry[];
  labelOf: (name: string) => string;
  /** 这组是当前正在跑的最后一步：下一步开始就折起。 */
  live: boolean;
  /** 整轮助手回答还在生成中：为 false 时残留的 pending 不再画转圈。 */
  turnLive: boolean;
  /** 这轮还在跑且组里有 pending：自动展开。手动点过就以手动为准。 */
  autoOpen: boolean;
  onOpenAgent?: (callId: string) => void;
}) {
  // 新建文件完成的那一下（该组是回合最后一块且整轮仍在跑）保持组展开，下一步开始就折回。
  const hasCreatedWrite = items.some((item) =>
    item.name === "Write" && !item.pending && !isFailure(item)
    && (typeof item.args?.content === "string"
        || (typeof item.result?.output === "string" && item.result.output.startsWith("created "))));
  const [open, toggle] = useLiveOpen(autoOpen || (hasCreatedWrite && live), live);
  // 只有整轮仍在进行且项仍 pending 才算活跃运行；历史里残留的 pending 是中断孤儿。
  const activePending = turnLive ? items.filter((item) => item.pending).length : 0;
  const pendingCount = items.filter((item) => item.pending).length;
  const settledMs = items.reduce((sum, item) => sum + (!item.pending ? (item.ms ?? 0) : 0), 0);
  const failed = items.filter((item) => !item.pending && isFailure(item)).length;
  const interrupted = items.filter((item) => !item.pending && item.result?.interrupted).length;
  return (
    <div className={`studio-toolgroup${open ? " is-open" : ""}`}>
      <button type="button" className="studio-toolgroup-head" onClick={toggle}>
        <span className="studio-toolgroup-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        <span className="studio-toolgroup-title">{groupTitle(items, labelOf)}</span>
        {activePending > 0 ? (
          <span className="studio-toolgroup-ms studio-toolgroup-running">
            · <span className="studio-timeline-spinner" aria-hidden="true" /> 进行中 {items.length - activePending}/{items.length}
          </span>
        ) : settledMs > 0 ? (
          <span className="studio-toolgroup-ms" title="各项工具累计执行耗时（并行项不累加实际等待时间）">
            · 累计 {formatMs(settledMs)}
          </span>
        ) : null}
        {pendingCount > 0 && activePending === 0 && (
          <span className="studio-toolgroup-ms">· {pendingCount} 项未收到结果</span>
        )}
        {interrupted > 0 && activePending === 0 && (
          <span className="studio-toolgroup-ms">· {interrupted} 项中断</span>
        )}
        {failed > 0 && (
          <span className="studio-toolgroup-failed">· {failed} 项失败</span>
        )}
      </button>
      {open && (
        <div className="studio-toolgroup-body">
          {items.map((item, index) => (
            <ToolRow
              key={index}
              item={item}
              labelOf={labelOf}
              live={live && index === items.length - 1}
              turnLive={turnLive}
              onOpenAgent={onOpenAgent}
            />
          ))}
        </div>
      )}
    </div>
  );
}

/// `Agent` 工具特别版分组：标题行「Agent 运行中 N / 总共 M」+ 每行一张子 Agent
/// 卡片（任务名、类型 · 模型 · 思考挡位、状态徽标）；卡片主体点开即打开该子 Agent
/// 的实时转录视图，卡片右侧的小箭头展开参数（完整提示词）。
function AgentGroup({
  items, labelOf, live, agents, onOpenAgent,
}: {
  items: ToolEntry[];
  labelOf: (name: string) => string;
  live: boolean;
  agents?: Record<string, AgentCardInfo>;
  onOpenAgent?: (callId: string) => void;
}) {
  const run = items.filter((item) => item.pending).length;
  return (
    <div className="studio-agentgroup">
      <div className="studio-agentgroup-head">
        <span className="studio-toolgroup-title">{labelOf("Agent")}</span>
        <span className="studio-agentgroup-count">{run} / {items.length}</span>
        {live && <span className="studio-agentgroup-live" aria-hidden="true" />}
      </div>
      <div className="studio-agentgroup-body">
        {items.map((item, index) => (
          <AgentCard
            key={index}
            item={item}
            labelOf={labelOf}
            agents={agents}
            onOpenAgent={onOpenAgent}
          />
        ))}
      </div>
    </div>
  );
}

function AgentCard({
  item, labelOf, agents, onOpenAgent,
}: {
  item: ToolEntry;
  labelOf: (name: string) => string;
  agents?: Record<string, AgentCardInfo>;
  onOpenAgent?: (callId: string) => void;
}) {
  const [open, toggle] = useLiveOpen(false, false);
  const args = item.args ?? {};
  const description = typeof args.description === "string" && args.description.trim()
    ? args.description.trim()
    : "";
  const info = item.callId && agents ? agents[item.callId] : undefined;
  const agentType = info?.subagentType
    ?? (typeof args.subagent_type === "string" && args.subagent_type.trim()
      ? args.subagent_type.trim()
      : args.resume ? "subagent" : "coder");
  const status = info?.status ?? (item.pending ? "running" : "done");
  const running = status === "running";
  const failed = isFailure(item) || status === "error" || status === "lost";
  const model = modelDisplayName(info?.model);
  const level = info?.reasoningLevel ? thinkingLabel(info.reasoningLevel) : "";
  const detail = [
    agentType,
    info?.runInBackground ? "后台" : "",
    info?.runCount && info.runCount > 1 ? `第 ${info.runCount} 轮` : "",
    model && model !== "默认" ? model : "",
    level ? `思考 ${level}` : "",
  ].filter(Boolean).join(" · ");
  const canOpen = !!item.callId && !!onOpenAgent;
  return (
    <div className={`studio-agentcard${running ? " is-running" : ""}${failed ? " is-failed" : ""}`}>
      <button
        type="button"
        className="studio-agentcard-main"
        disabled={!canOpen}
        onClick={() => item.callId && onOpenAgent?.(item.callId)}
        title={canOpen ? "查看这个子 Agent 的思考、工具调用与结果" : undefined}
      >
        <span className="studio-agentcard-avatar" aria-hidden="true">
          {running
            ? <span className="studio-timeline-spinner" />
            : failed ? <ErrorIcon size={15} /> : <CheckIcon size={15} />}
        </span>
        <span className="studio-agentcard-text">
          <span className="studio-agentcard-title">{description || labelOf("Agent")}</span>
          <span className="studio-agentcard-detail">{detail}</span>
        </span>
      </button>
      <button
        type="button"
        className="studio-agentcard-toggle"
        aria-label="展开参数"
        title="展开任务参数"
        onClick={toggle}
      >
        {open ? "▾" : "▸"}
      </button>
      {open && (
        <pre className="studio-step-result studio-agentcard-args">
          {JSON.stringify(args, null, 2)}
        </pre>
      )}
    </div>
  );
}

function isFailure(item: ToolEntry): boolean {
  const result = item.result ?? {};
  if (typeof result.error === "string" && result.error) return true;
  if (isShellTool(item.name) && typeof result.exitCode === "number") {
    return result.exitCode !== 0;
  }
  return false;
}

/// 编辑 / 写入类工具在标题里带上文件名（`编辑文件 Foo.java`），否则光看「编辑文件」
/// 不知道动的是哪个文件。
function fileLabel(item: ToolEntry, labelOf: (name: string) => string): string {
  const path = typeof item.args?.path === "string" ? item.args.path : "";
  if (!path) return labelOf(item.name);
  const base = path.split(/[\\/]/).pop() || path;
  return `${labelOf(item.name)} ${base}`;
}

function ToolRow({
  item, labelOf, live = false, turnLive = true, onOpenAgent,
}: {
  item: ToolEntry;
  labelOf: (name: string) => string;
  /** 这行是当前回合最后一个工具：刚改完文件时自动展开 diff，下一步开始就折回。 */
  live?: boolean;
  /** 整轮是否仍在运行：非 live 时 item.pending 是孤儿，不再转圈。 */
  turnLive?: boolean;
  onOpenAgent?: (callId: string) => void;
}) {
  // 只见到工具名、参数还没到：说「准备调用」，别拿通用标签充数（shell 会显示成
  // 「执行命令」，看不到命令本身）。
  const shell = isShellTool(item.name);
  const result = item.result ?? {};
  const bashGit = bashGitSummary(item, result);
  const output = typeof result.output === "string" ? result.output : "";
  const diff = typeof result.diff === "string" ? result.diff : "";
  const running = item.pending && turnLive;
  const orphaned = item.pending && !turnLive;
  const interrupted = !!result.interrupted;
  const failed = isFailure(item);
  const createdWrite = item.name === "Write" && !diff && !failed
    && (typeof item.args?.content === "string"
        || (typeof result.output === "string" && result.output.startsWith("created ")));
  const writePath = typeof item.args?.path === "string" ? item.args.path : "";
  const writeContent = typeof item.args?.content === "string" ? item.args.content : null;
  // 新建文件在运行期间及刚完成那一下保持展开并展示正文；diff 仅在该步骤 live 时自动展开（方案 2）。
  const [open, toggle] = useLiveOpen(failed || diff !== "" || createdWrite, live && !failed);
  const plainOutput = Object.keys(result).every((key) => key === "output" || key === "truncated");
  const stats = diff ? diffStats(diff) : null;
  const created = item.name === "Write" && !diff && output.startsWith("created ");
  const summary = (item.prepared && turnLive)
    ? `准备调用 ${labelOf(item.name)}`
    : bashGit
      ? `Git · ${bashGit}`
      : shell
        ? shellCommandSummary(running || typeof result.command !== "string"
            ? { command: item.args?.command } : result)
        : fileLabel(item, labelOf);
  const state = (item.prepared && turnLive) || running
    ? (item.prepared ? "准备中…" : "运行中…")
    : orphaned
      ? "未收到结果"
      : interrupted
        ? "已中断"
        : bashGit
          ? (failed ? "Git · 失败" : "Git · 完成")
          : shell && !failed
            ? shellStepState(result)
            : failed ? "失败" : created ? "已创建" : "完成";
  const agentCallId = item.name === "Agent" && item.callId && onOpenAgent ? item.callId : null;
  const head = (
    <button type="button" className="studio-toolrow-head" onClick={toggle}>
      <span className="studio-toolgroup-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
      <span className="studio-toolrow-icon" aria-hidden="true">
        {running
          ? <span className="studio-timeline-spinner" />
          : orphaned
            ? <span style={{ opacity: 0.6 }}>○</span>
            : failed ? <ErrorIcon size={14} /> : bashGit ? <BranchGitIcon size={14} /> : toolIcon(item.name)}
      </span>
      <span className="studio-toolrow-name">{summary}</span>
      {stats && (stats.added > 0 || stats.removed > 0) && (
        <span className="studio-toolrow-diffstat">
          {stats.added > 0 && <span className="add">+{stats.added}</span>}
          {stats.removed > 0 && <span className="del">-{stats.removed}</span>}
        </span>
      )}
      <span className="studio-toolrow-state">{state}</span>
      {item.ms != null && item.ms > 0 && (
        <span className="studio-toolrow-ms">{formatMs(item.ms)}</span>
      )}
    </button>
  );
  return (
    <div className={`studio-toolrow${running ? " is-running" : ""}${failed ? " is-failed" : ""}${(orphaned || interrupted) ? " is-interrupted" : ""}`}>
      {agentCallId ? (
        <div className="studio-toolrow-head-row">
          {head}
          <button
            type="button"
            className="studio-toolrow-agent-link"
            onClick={() => onOpenAgent!(agentCallId)}
            title="查看这个子 Agent 的思考、工具调用与结果"
          >
            查看子 Agent
          </button>
        </div>
      ) : head}
      {open && (
        <div className="studio-toolrow-body">
          {failed && failureSummaryText(result) && (
            <div className="studio-toolrow-error-hint">{failureSummaryText(result)}</div>
          )}
          {(item.prepared && turnLive) ? (
            <div className="studio-muted studio-toolrow-waiting">等模型把参数写完…</div>
          ) : running ? (
            createdWrite && writeContent !== null ? (
              <WriteFileCard path={writePath} content={writeContent} />
            ) : Object.keys(item.args ?? {}).length > 0 ? (
              <pre className="studio-step-result">{JSON.stringify(item.args, null, 2)}</pre>
            ) : (
              <div className="studio-muted studio-toolrow-waiting">没有参数。</div>
            )
          ) : orphaned ? (
            <div className="studio-muted studio-toolrow-waiting">
              该工具调用在执行过程中未收到结果（回合已结束或连接中断）。
              {Object.keys(item.args ?? {}).length > 0 && (
                <pre className="studio-step-result">{JSON.stringify(item.args, null, 2)}</pre>
              )}
            </div>
          ) : bashGit ? (
            <div>
              <div className="studio-muted" style={{ fontSize: 11, marginBottom: 4 }}>$ {bashGit}</div>
              {output.trim() !== ""
                ? <pre className="studio-step-result">{formatToolOutputForDisplay(output)}</pre>
                : <div className="studio-muted">git 命令执行完成（无输出）。</div>}
            </div>
          ) : shell ? (
            <ShellStep result={{ ...result, output: formatToolOutputForDisplay(output) }} />
          ) : diff ? (
            <DiffView diff={diff} />
          ) : createdWrite && writeContent !== null ? (
            <WriteFileCard path={writePath} content={writeContent} />
          ) : plainOutput && output !== "" ? (
            <pre className="studio-step-result">{formatToolOutputForDisplay(output)}</pre>
          ) : (
            <pre className="studio-step-result">{formatToolOutputForDisplay(JSON.stringify(result, null, 2))}</pre>
          )}
        </div>
      )}
    </div>
  );
}

/// 工具结果里的截断尾巴（如 "… (74 more lines: continue with offset=11)"）是给模型看的续读指令，
/// 展示给人时换成易懂的提示；模型收到的原始 tool result 完全不变。
function formatToolOutputForDisplay(text: string): string {
  return text.replace(
    /…\s*\((\d+)\s+more\s+lines:\s*continue\s+with\s+offset=\d+\)/g,
    "…（后续已折叠 $1 行，可在右侧文件预览或下一轮查看）",
  ).replace(/\((\d+)\s+more\s+lines:\s*continue\s+with\s+offset=\d+\)/g, "（后续已折叠 $1 行）");
}

function failureSummaryText(result: Record<string, unknown>): string {
  const error = typeof result.error === "string" ? result.error.trim() : "";
  const message = typeof result.message === "string" ? result.message.trim() : "";
  if (error && message) {
    const full = `${error}: ${message}`;
    return full.length > 200 ? `${full.slice(0, 200)}…` : full;
  }
  if (error) return error.length > 200 ? `${error.slice(0, 200)}…` : error;
  if (message) return message.length > 200 ? `${message.slice(0, 200)}…` : message;
  return "";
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

/// 模型流式输出里刚出现工具名：先插一条「准备调用」，参数还没到。
export function prepareTimelineTool(entries: TimelineEntry[], name: string): TimelineEntry[] {
  return [...entries, { kind: "tool", name, result: {}, pending: true, prepared: true }];
}

/// 真正开始执行：把同名的「准备调用」升格（补参数）；没有就追加。
/// `callId` 是模型给出的工具调用 id：带上它，`Agent` 行可以链接到子 Agent。
export function startTimelineTool(
  entries: TimelineEntry[], name: string, args?: Record<string, unknown>,
  callId?: string
): TimelineEntry[] {
  for (let i = 0; i < entries.length; i++) {
    const entry = entries[i];
    if (entry.kind === "tool" && entry.pending && entry.prepared && entry.name === name) {
      const started: ToolEntry = { ...entry, args, prepared: false, callId };
      return [...entries.slice(0, i), started, ...entries.slice(i + 1)];
    }
  }
  return [...entries, { kind: "tool", name, result: {}, pending: true, args, callId }];
}

/// 这轮结束：模型流了工具名但最后没执行的（或被截断的）清掉，别留幽灵行。
export function dropUnstartedTools(entries: TimelineEntry[]): TimelineEntry[] {
  return entries.filter(
    (entry) => !(entry.kind === "tool" && entry.pending && entry.prepared)
  );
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
      const settled: ToolEntry = { ...entry, result, ms, pending: false, prepared: false };
      return [...entries.slice(0, i), settled, ...entries.slice(i + 1)];
    }
  }
  return [...entries, { kind: "tool", name, result, ms }];
}
