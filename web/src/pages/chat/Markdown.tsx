import { createContext, memo, useContext, useEffect, useMemo, useState, type MouseEvent, type ReactNode } from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import rehypeSanitize from "rehype-sanitize";
import rehypeKatex from "rehype-katex";
import rehypeHighlight from "rehype-highlight";
import { ContentCopyIcon, DownloadIcon } from "../../components/icons";
import type { ChatSearchHit } from "../../types";
import { hastText, languageOf, prepareText, sanitizeSchema } from "./markdown-schema";
import { DiffView } from "../../studio/DiffView";
import { mermaidCacheKey, renderMermaidSvg } from "../../pi/desktop/lib/mermaid-renderer";
import {
  parseOpenFenceTail,
  resolveStreamingDefinitions,
  splitStreamingMarkdown,
} from "../../pi/desktop/lib/streaming-markdown";
import { toast } from "../../store";
import { tryCopyClipboardText } from "../../utils";

function stripAnsi(text: string): string {
  return text.replace(/\u001b\[[0-9;]*m/g, "");
}

/** 代码块超过该字符数时只做轻量行着色/纯文本，避免一次性 AST 高亮卡死主线程。 */
const HIGHLIGHT_CHAR_LIMIT = 120_000;

/** 单换行保留：把段落文本里的 `\n` 转成 mdast `break` 节点（不依赖 remark-breaks 新包）。 */
function remarkSoftBreaks() {
  // mdast-util-visit 手写最简递归，避免新增依赖
  const visit = (node: any) => {
    if (!node || !Array.isArray(node.children)) return;
    const next: any[] = [];
    for (const child of node.children) {
      if (child.type === "text" && typeof child.value === "string" && child.value.includes("\n")) {
        const parts = child.value.split("\n");
        for (let i = 0; i < parts.length; i++) {
          if (i > 0) next.push({ type: "break" });
          if (parts[i]) next.push({ type: "text", value: parts[i] });
        }
      } else {
        visit(child);
        next.push(child);
      }
    }
    node.children = next;
  };
  return (tree: any) => visit(tree);
}

function isDarkSurface(): boolean {
  if (typeof document === "undefined") return false;
  const cls = document.documentElement.className || "";
  if (/\bdark\b|theme-dark|is-dark/i.test(cls)) return true;
  try {
    const bg = getComputedStyle(document.body).backgroundColor;
    const m = bg.match(/(\d+)[,.\s]+(\d+)[,.\s]+(\d+)/);
    if (m) {
      const lum = (0.299 * Number(m[1]) + 0.587 * Number(m[2]) + 0.114 * Number(m[3])) / 255;
      return lum < 0.45;
    }
  } catch {
    // ignore
  }
  return false;
}

/** Mermaid 图表块：按需懒加载 mermaid chunk；流式未完成或语法错误时回退到代码块展示。 */
const MermaidDiagram = memo(function MermaidDiagram({ code, streaming }: { code: string; streaming?: boolean }) {
  const [svg, setSvg] = useState<string | null>(null);
  const [error, setError] = useState(false);
  const [showSource, setShowSource] = useState(false);
  const dark = isDarkSurface();
  const cacheKey = useMemo(() => mermaidCacheKey(code, dark), [code, dark]);

  useEffect(() => {
    if (streaming || showSource) return;
    let alive = true;
    setError(false);
    renderMermaidSvg(code, dark)
      .then((rendered) => { if (alive) setSvg(rendered); })
      .catch(() => { if (alive) { setSvg(null); setError(true); } });
    return () => { alive = false; };
  }, [cacheKey, code, dark, showSource, streaming]);

  if (streaming) {
    return <div className="rw-mermaid-note">mermaid 图表将在流式输出完成后渲染</div>;
  }

  const sourceBody = <pre className="chat-code-body wrap"><code>{code}</code></pre>;
  return (
    <div className="chat-code rw-mermaid-card">
      <div className="chat-code-head">
        <span className="chat-code-lang">mermaid</span>
        <span className="spacer" />
        <button type="button" className="chat-code-btn" onClick={() => setShowSource((v) => !v)}>
          {showSource ? "图表" : "源码"}
        </button>
        <button type="button" className="chat-code-btn" onClick={() => void copyText(code)}>复制</button>
      </div>
      {error && <div className="rw-mermaid-error">Mermaid 图表语法有误，已显示源码</div>}
      {!showSource && !error && svg && (
        <div className="rw-mermaid-svg" dangerouslySetInnerHTML={{ __html: svg }} />
      )}
      {!showSource && !error && !svg && <div className="rw-mermaid-loading">正在渲染图表…</div>}
      {(showSource || error) && sourceBody}
    </div>
  );
});

async function copyText(text: string, label = "内容"): Promise<boolean> {
  const ok = await tryCopyClipboardText(text);
  toast(ok ? "success" : "error", ok ? `已复制${label}` : `复制${label}失败：浏览器拒绝剪贴板访问，请手动选中复制`);
  return ok;
}

function looksLikeDiff(raw: string): boolean {
  return /^@@\s/.test(raw) || (/^---\s/m.test(raw) && /^\+\+\+\s/m.test(raw)) || /^---\s+\S.*\n\+\+\+\s+\S.*\n@@/m.test(raw);
}

/** 代码块：语言标签 + 复制 + 下载 + 换行；diff/patch 走红绿 diff 视图，mermaid 走图表视图。 */
function CodeBlock({ node, children, streaming }: { node?: any; children?: ReactNode; streaming?: boolean }) {
  const [copied, setCopied] = useState(false);
  const [wrap, setWrap] = useState(false);
  const [expanded, setExpanded] = useState(false);
  const raw = hastText(node).replace(/\n$/, "");
  const language = languageOf(node).toLowerCase();
  const long = raw.split("\n").length > 32;

  if (language === "mermaid") {
    return <MermaidDiagram code={raw} streaming={streaming} />;
  }
  if (language === "diff" || language === "patch" || looksLikeDiff(raw)) {
    return (
      <div className="chat-code">
        <div className="chat-code-head">
          <span className="chat-code-lang">diff</span>
          <span className="spacer" />
          <button type="button" className="chat-code-btn" onClick={() => void copyText(raw)}>复制</button>
        </div>
        <div className="rw-md-diff"><DiffView diff={raw} showHeader maxLines={600} /></div>
      </div>
    );
  }

  const copy = async () => {
    const ok = await tryCopyClipboardText(stripAnsi(raw));
    if (ok) {
      setCopied(true);
      window.setTimeout(() => setCopied(false), 1200);
    } else {
      toast("error", "复制代码失败：浏览器拒绝剪贴板访问，请手动选中代码复制");
    }
  };
  const download = () => {
    const blob = new Blob([stripAnsi(raw)], { type: "text/plain;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.download = `snippet${language ? "." + language : ".txt"}`;
    link.click();
    URL.revokeObjectURL(url);
  };

  return (
    <div className="chat-code">
      <div className="chat-code-head">
        <span className="chat-code-lang">{language || "text"}</span>
        <span className="spacer" />
        <button type="button" className="chat-code-btn" onClick={() => setWrap((value) => !value)}>
          {wrap ? "不换行" : "换行"}
        </button>
        <button type="button" className="chat-code-btn" onClick={download} title="下载代码">
          <DownloadIcon size={14} />
        </button>
        <button type="button" className="chat-code-btn" onClick={() => void copy()} title="复制代码">
          <ContentCopyIcon size={14} />
          {copied ? "已复制" : "复制"}
        </button>
      </div>
      <pre className={`chat-code-body${wrap ? " wrap" : ""}${long && !expanded ? " collapsed" : ""}`}>
        {raw.length > HIGHLIGHT_CHAR_LIMIT ? <code>{raw}</code> : children}
      </pre>
      {long && (
        <button type="button" className="chat-code-more" onClick={() => setExpanded((value) => !value)}>
          {expanded ? "收起" : `展开全部（${raw.split("\n").length} 行）`}
        </button>
      )}
    </div>
  );
}

/** 同一份配置提为模块常量，避免每次渲染生成新数组击穿内部缓存。 */
const REMARK_PLUGINS_BASE: any = [remarkGfm, [remarkMath, { singleDollarTextMath: false }]];
const REMARK_PLUGINS_BREAKS: any = [remarkGfm, [remarkMath, { singleDollarTextMath: false }], remarkSoftBreaks];
const REHYPE_PLUGINS = [
  [rehypeSanitize, sanitizeSchema],
  [rehypeKatex, { throwOnError: false, strict: false }],
  [rehypeHighlight, { ignoreMissing: true, detect: false }],
] as any;

/** 流式标记通过 context 下发，让 components 引用保持模块级稳定，不再每次渲染重挂载 <pre>/<a>。 */
const StreamingFlagContext = createContext(false);

function MarkdownPre({ node, children }: { node?: any; children?: ReactNode }) {
  const streaming = useContext(StreamingFlagContext);
  return <CodeBlock node={node} streaming={streaming}>{children}</CodeBlock>;
}

function MarkdownLink({ href, children }: { href?: string; children?: ReactNode }) {
  return <a href={href} target="_blank" rel="noopener noreferrer">{children}</a>;
}

const MARKDOWN_COMPONENTS = { pre: MarkdownPre, a: MarkdownLink };

function handleMathClick(event: MouseEvent<HTMLDivElement>) {
  const formula = (event.target as HTMLElement).closest(".katex");
  if (!formula) return;
  const annotation = formula.querySelector('annotation[encoding="application/x-tex"]');
  const tex = annotation?.textContent?.trim();
  if (!tex) return;
  void copyText(tex, "公式 TeX");
}

function markdownContainerClass(breaks: boolean | undefined, className: string | undefined): string {
  return `chat-markdown${breaks ? " md-preserve-breaks" : ""}${className ? " " + className : ""}`;
}

/** 只渲染 ReactMarkdown 片段（不自带 .chat-markdown 外壳），便于流式分块共享同一个外层容器。 */
const MarkdownBody = memo(function MarkdownBody({ text, breaks }: { text: string; breaks?: boolean }) {
  return (
    <ReactMarkdown
      remarkPlugins={breaks ? REMARK_PLUGINS_BREAKS : REMARK_PLUGINS_BASE}
      rehypePlugins={REHYPE_PLUGINS}
      components={MARKDOWN_COMPONENTS}
    >
      {text}
    </ReactMarkdown>
  );
});

interface MarkdownPartProps {
  content: string;
  streaming?: boolean;
  citations?: Record<string, string>;
  sources?: ChatSearchHit[];
  breaks?: boolean;
  className?: string;
}

const MarkdownPart = memo(function MarkdownPart({ content, streaming, citations, sources, breaks, className }: MarkdownPartProps) {
  const text = content ?? "";
  const prepared = useMemo(
    () => prepareText(text, { streaming, citations, sources }),
    [text, streaming, citations, sources],
  );
  return (
    <StreamingFlagContext.Provider value={!!streaming}>
      <div className={markdownContainerClass(breaks, className)} onClick={handleMathClick}>
        <MarkdownBody text={prepared} breaks={breaks} />
      </div>
    </StreamingFlagContext.Provider>
  );
});

export const Markdown = memo(MarkdownPart);

/**
 * 流式 Markdown 渲染器：把文本切成若干已闭合的顶层块，历史块 memo 缓存、
 * 每帧只重新解析最后一段未完成的尾部块；超长未闭合代码围栏直接用轻量 <pre> 展示，
 * 避免半截代码块让整个尾部陷入语法解析卡顿。
 * 所有分块直接挂在一个 .chat-markdown 容器下，结束流式后与静态 Markdown 的 DOM 层级完全一致。
 */
export const StreamingMarkdown = memo(function StreamingMarkdown({
  content, streaming = false, citations, sources, breaks = false, className,
}: {
  content: string;
  streaming?: boolean;
  citations?: Record<string, string>;
  sources?: ChatSearchHit[];
  breaks?: boolean;
  className?: string;
}) {
  const text = useMemo(
    () => prepareText(content ?? "", { streaming, citations, sources }),
    [content, streaming, citations, sources],
  );
  const blocks = useMemo(() => (streaming ? splitStreamingMarkdown(text) : [text]), [text, streaming]);
  const definitions = useMemo(
    () => (streaming ? resolveStreamingDefinitions(blocks) : blocks.map(() => "")),
    [blocks, streaming],
  );
  const openTail = streaming && blocks.length > 0 ? parseOpenFenceTail(blocks[blocks.length - 1]) : null;

  return (
    <StreamingFlagContext.Provider value={streaming}>
      <div className={markdownContainerClass(breaks, className)} onClick={handleMathClick}>
        {blocks.map((block, index) => {
          const isLast = index === blocks.length - 1;
          if (isLast && openTail) {
            return (
              <div className="chat-code" key={index}>
                <div className="chat-code-head"><span className="chat-code-lang">{openTail.lang || "text"}</span></div>
                <pre className="chat-code-body"><code>{openTail.code}</code></pre>
              </div>
            );
          }
          const extra = definitions[index] ?? "";
          return (
            <MarkdownBody
              key={index}
              text={extra ? `${block}${extra}` : block}
              breaks={breaks}
            />
          );
        })}
      </div>
    </StreamingFlagContext.Provider>
  );
});

