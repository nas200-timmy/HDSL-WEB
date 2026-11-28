// ---------------------------------------------------------------------------
// Markdown rendering for chat: GFM + sanitize + highlight, custom CodeBlock
// with copy/download. Raw HTML is never enabled (docs/chat.md §12.2).
// ---------------------------------------------------------------------------

import { memo, useState } from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import rehypeHighlight from "rehype-highlight";
import rehypeSanitize from "rehype-sanitize";
import "highlight.js/styles/github.css";
import { Icon } from "../icons";
import { useToast } from "../ui";

function CodeBlock({ className, children }: { className?: string; children?: React.ReactNode }) {
  const toast = useToast();
  const language = /language-(\w+)/.exec(className ?? "")?.[1] ?? "";
  const text = Array.isArray(children) ? children.join("") : String(children ?? "");
  const [expanded, setExpanded] = useState(false);
  const long = text.split("\n").length > 30;
  return (
    <div className="codeblock">
      <div className="codeblock-head">
        <span>{language || "text"}</span>
        <span style={{ display: "flex", gap: 8 }}>
          {long && (
            <button className="btn-text" style={{ padding: "0 6px", fontSize: 11 }} onClick={() => setExpanded((open) => !open)}>
              {expanded ? "折叠" : "展开"}
            </button>
          )}
          <button
            className="btn-text"
            style={{ padding: "0 6px", fontSize: 11 }}
            onClick={() => {
              void navigator.clipboard.writeText(text);
              toast("已复制");
            }}
          >
            复制
          </button>
        </span>
      </div>
      <pre style={{ maxHeight: long && !expanded ? 200 : undefined, overflowY: long && !expanded ? "auto" : undefined }}>
        <code className={className}>{children}</code>
      </pre>
    </div>
  );
}

function linkHref(href?: string): string | undefined {
  if (!href) return undefined;
  if (/^(https?:|mailto:)/i.test(href)) return href;
  return undefined;
}

export const Markdown = memo(function Markdown({ content }: { content: string }) {
  return (
    <div className="md">
      <ReactMarkdown
        remarkPlugins={[remarkGfm]}
        rehypePlugins={[rehypeSanitize, rehypeHighlight]}
        components={{
          pre({ children }) {
            return <>{children}</>;
          },
          code({ className, children, ...props }) {
            const inline = !className && typeof children === "string" && !children.includes("\n");
            if (inline) {
              return <code {...props}>{children}</code>;
            }
            return <CodeBlock className={className}>{children}</CodeBlock>;
          },
          a({ href, children }) {
            return (
              <a href={linkHref(href)} target="_blank" rel="noopener noreferrer">
                {children}
              </a>
            );
          },
        }}
      >
        {content}
      </ReactMarkdown>
    </div>
  );
});

export function CopyButton({ text, label = "复制" }: { text: string; label?: string }) {
  const toast = useToast();
  return (
    <button
      className="icon-btn"
      title={label}
      onClick={() => {
        void navigator.clipboard.writeText(text);
        toast("已复制");
      }}
    >
      <Icon name="CONTENT_COPY" size={16} />
    </button>
  );
}
