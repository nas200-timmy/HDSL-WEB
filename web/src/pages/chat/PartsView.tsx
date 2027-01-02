import { memo, useState } from "react";
import type { ChatPart, ChatSearchHit } from "../../types";
import { Markdown } from "./Markdown";
import { useStreamText } from "./useStreamText";
import { toolLabel, toolQueryOf, toolSourcesOf, toolStatusText } from "./partsModel";

interface ViewProps {
  parts: ChatPart[];
  streaming: boolean;
  citations: Record<string, string>;
  sources: ChatSearchHit[];
}

const TextBubble = memo(function TextBubble({
  text, streaming, citations, sources, showCursor,
}: {
  text: string; streaming: boolean; citations: Record<string, string>; sources: ChatSearchHit[]; showCursor: boolean;
}) {
  const shown = useStreamText(text, streaming);
  return (
    <div className="chat-bubble">
      <Markdown content={shown} streaming={streaming} citations={citations} sources={sources} />
      {showCursor && <span className="chat-cursor" />}
    </div>
  );
});

function ThinkingCard({ text, durationMs, defaultOpen }: { text: string; durationMs?: number; defaultOpen: boolean }) {
  const [override, setOverride] = useState<boolean | null>(null);
  const open = override ?? defaultOpen;
  return (
    <div className={`chat-reasoning${open ? " expanded" : ""}`}>
      <button type="button" className="chat-reasoning-head" onClick={() => setOverride(!open)} aria-expanded={open}>
        <span className="chat-reasoning-title">{defaultOpen ? "思考中" : "思考"}</span>
        <span className="chat-reasoning-count">
          {durationMs != null ? `${(durationMs / 1000).toFixed(1)} 秒` : `${text.length} 字`}
        </span>
        <span className="chat-reasoning-toggle">{open ? "收起" : "展开"}</span>
      </button>
      {open && <div className="chat-reasoning-body">{text}</div>}
    </div>
  );
}

function ToolCard({ part }: { part: ChatPart }) {
  const [expanded, setExpanded] = useState(false);
  const status = part.status || (part.content ? "done" : "running");
  const cssStatus = status === "running" || status === "preparing" ? "running" : status === "error" ? "failed" : "done";
  const query = toolQueryOf(part);
  const sources = toolSourcesOf(part);
  const label = toolLabel(part.name);
  return (
    <div className="chat-tools">
      <div className="chat-tool-round">
        <button
          type="button"
          className={`chat-tool-chip ${cssStatus}${expanded ? " expanded" : ""}`}
          onClick={() => setExpanded((v) => !v)}
          aria-expanded={expanded}
        >
          <span className="chat-tool-icon">
            {cssStatus === "running" ? "…" : part.name === "scrape_web" || part.name === "read_link" ? "📄" : "🔍"}
          </span>
          <span className="chat-tool-query">{query ? `${label} · ${query}` : label}</span>
          <span className="chat-tool-meta">{toolStatusText(part)}</span>
          <span className="chat-tool-chevron">{expanded ? "收起" : "详情"}</span>
        </button>
        {expanded && (
          sources.length > 0 ? (
            <div className="chat-sources">
              {sources.map((s, idx) => (
                <a key={`${s.url}-${idx}`} className="chat-source" href={s.url} target="_blank" rel="noreferrer noopener" title={s.title}>
                  <span className="chat-source-index">{idx + 1}</span>
                  <span className="chat-source-title">{s.title || s.url}</span>
                  {s.site && <span className="chat-source-site">{s.site}</span>}
                </a>
              ))}
            </div>
          ) : part.content ? (
            <pre className="chat-tool-output">{part.content}</pre>
          ) : null
        )}
      </div>
    </div>
  );
}

export function MessagePartsView({ parts, streaming, citations, sources }: ViewProps) {
  if (parts.length === 0) {
    if (!streaming) return null;
    return (
      <div className="chat-bubble chat-thinking">
        <span className="chat-dot" />
        <span className="chat-dot" />
        <span className="chat-dot" />
      </div>
    );
  }

  let lastIdx = parts.length - 1;
  return (
    <>
      {parts.map((part, idx) => {
        if (part.type === "thinking") {
          return <ThinkingCard key={part.id || `th-${idx}`} text={part.text || ""} durationMs={part.durationMs} defaultOpen={streaming && idx === lastIdx} />;
        }
        if (part.type === "text") {
          return (
            <TextBubble
              key={part.id || `tx-${idx}`}
              text={part.text || ""}
              streaming={streaming && idx === lastIdx}
              showCursor={streaming && idx === lastIdx}
              citations={citations}
              sources={sources}
            />
          );
        }
        if (part.type === "tool") {
          return <ToolCard key={part.id || `tool-${idx}`} part={part} />;
        }
        if (part.type === "notice") {
          return <div key={part.id || `nt-${idx}`} className="chat-part-notice">{part.text}</div>;
        }
        return null;
      })}
    </>
  );
}
