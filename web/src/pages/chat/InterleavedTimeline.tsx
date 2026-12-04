// 面板聊天的交错时间线：正文、思考、工具组按发生顺序排。
//
// 与 Studio 的 AssistantTimeline 同一套排法（见 studio/AssistantTimeline.tsx）：
// 连续的检索折叠成一行「搜索了 N 次 · Xs」，思考是可展开的一步，正文按轮次插回
// 原来的位置——而不是「一大段答案 + 末尾一串搜索记录」，那样看不出哪句话是搜完之后写的。
//
// 数据来自 message.parts（thinking / text / tool_calls / tool，按流顺序）。最终答案
// 不在 parts 里，是 content 去掉各轮 text 之后剩下的尾巴，由调用方算好传进来。

import { useEffect, useRef, useState } from "react";
import type { ChatSearchHit } from "../../types";
import { groupTitle, seconds, toolLabel, type Block, type ToolItem } from "./interleaved";
import { Markdown } from "./Markdown";

export function InterleavedTimeline({
  blocks, tail, citations, sources, streaming,
}: {
  blocks: Block[];
  /** content 里没被 parts 覆盖的尾巴（最终答案）。 */
  tail: string;
  citations: Record<string, string>;
  sources: ChatSearchHit[];
  streaming: boolean;
}) {
  const all: Block[] = tail.trim() ? [...blocks, { kind: "text", text: tail }] : blocks;
  // 连续的步骤（思考 / 检索）包进同一个带竖线的容器——那条竖线是原来的样子；
  // 正文气泡独立成块，不挂在竖线上。
  const groups: ({ kind: "text"; text: string; index: number }
    | { kind: "steps"; blocks: Exclude<Block, { kind: "text" }>[]; index: number })[] = [];
  all.forEach((block, index) => {
    if (block.kind === "text") {
      groups.push({ kind: "text", text: block.text, index });
      return;
    }
    const last = groups[groups.length - 1];
    if (last && last.kind === "steps") last.blocks.push(block);
    else groups.push({ kind: "steps", blocks: [block], index });
  });
  return (
    <div className="chat-interleaved">
      {groups.map((group) => {
        if (group.kind === "text") {
          return (
            <div className="chat-bubble" key={`t${group.index}`}>
              <Markdown content={group.text} citations={citations} sources={sources} />
              {streaming && group.index === all.length - 1 && <span className="chat-cursor" />}
            </div>
          );
        }
        return (
          <div className="chat-il-steps" key={`s${group.index}`}>
            {group.blocks.map((block, offset) => {
              const index = group.index + offset;
              const live = streaming && index === all.length - 1;
              return block.kind === "thinking" ? (
                <ThinkingRow
                  key={`k${index}`}
                  text={block.text}
                  durationMs={block.durationMs}
                  live={live}
                />
              ) : (
                <ToolGroup key={`g${index}`} items={block.items} live={live} />
              );
            })}
          </div>
        );
      })}
    </div>
  );
}

/// 思考：流式时自动展开并滚到底，结束后收起成一行；手动点过以手动为准。
function ThinkingRow({
  text, durationMs, live,
}: {
  text: string;
  durationMs?: number;
  live: boolean;
}) {
  const [manual, setManual] = useState<boolean | null>(null);
  const open = manual ?? live;
  const bodyRef = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    if (!open || !live) return;
    const el = bodyRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [text, open, live]);

  return (
    <div className={`chat-il-think${open ? " open" : ""}`}>
      <button type="button" className="chat-il-head" onClick={() => setManual(!open)}>
        <span className="chat-il-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        <span className="chat-il-title">
          <strong>思考</strong>
          {live ? "中…" : durationMs != null ? `了 ${seconds(durationMs)}` : "过程"}
        </span>
        <span className="chat-il-meta">{text.length} 字</span>
      </button>
      {open && <div className="chat-il-think-body" ref={bodyRef}>{text}</div>}
    </div>
  );
}

function ToolGroup({ items, live }: { items: ToolItem[]; live: boolean }) {
  const [manual, setManual] = useState<boolean | null>(null);
  const running = items.some((item) => item.hits === 0 && !item.sources.length);
  const open = manual ?? (live && running);
  const ms = items.reduce((sum, item) => sum + (item.durationMs ?? 0), 0);
  return (
    <div className={`chat-il-group${open ? " open" : ""}`}>
      <button type="button" className="chat-il-head" onClick={() => setManual(!open)}>
        <span className="chat-il-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        <span className="chat-il-title">{groupTitle(items)}</span>
        {ms > 0 && <span className="chat-il-meta">· {seconds(ms)}</span>}
        {live && running && <span className="chat-il-running">· 进行中</span>}
      </button>
      {open && (
        <div className="chat-il-body">
          {items.map((item, index) => (
            <ToolRow key={index} item={item} />
          ))}
        </div>
      )}
    </div>
  );
}

function ToolRow({ item }: { item: ToolItem }) {
  const [open, setOpen] = useState(false);
  const pending = item.hits === 0 && item.sources.length === 0;
  return (
    <div className={`chat-il-row${pending ? " is-running" : ""}`}>
      <button type="button" className="chat-il-row-head" onClick={() => setOpen(!open)}>
        <span className="chat-il-chevron" aria-hidden="true">{open ? "▾" : "▸"}</span>
        {pending && (
          <span className="chat-il-row-icon" aria-hidden="true">
            <span className="chat-il-spinner" />
          </span>
        )}
        <span className="chat-il-row-name">{item.query || toolLabel(item.name)}</span>
        <span className="chat-il-row-state">
          {pending ? "进行中…" : `${item.hits} 条`}
        </span>
      </button>
      {open && item.sources.length > 0 && (
        <div className="chat-sources chat-il-sources">
          {item.sources.map((source, index) => (
            <a
              key={`${source.url}-${index}`}
              className="chat-source"
              href={source.url}
              target="_blank"
              rel="noreferrer noopener"
              title={source.title}
            >
              <span className="chat-source-index">{index + 1}</span>
              <span className="chat-source-title">{source.title ?? source.url}</span>
              {source.site && <span className="chat-source-site">{source.site}</span>}
            </a>
          ))}
        </div>
      )}
      {open && item.sources.length === 0 && (
        <div className="chat-il-empty">没有拿到来源列表。</div>
      )}
    </div>
  );
}
