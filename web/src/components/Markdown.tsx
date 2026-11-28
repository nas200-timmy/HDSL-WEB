// Chat markdown: react-markdown + GFM + KaTeX. react-markdown never renders
// raw HTML, so the sanitise story is "no HTML in, no HTML out"; the same
// plugin chain is bundled for the legacy surface by scripts/render-markdown.mjs.

import React from "react";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import rehypeKatex from "rehype-katex";
import "katex/dist/katex.min.css";

export function Markdown({ children }: { children: string }) {
  return (
    <div className="markdown">
      <ReactMarkdown
        remarkPlugins={[remarkGfm, remarkMath]}
        rehypePlugins={[rehypeKatex]}
        components={{
          a: ({ href, children: inner }) => (
            <a href={href} target="_blank" rel="noopener noreferrer">{inner}</a>
          ),
        }}
      >
        {children}
      </ReactMarkdown>
    </div>
  );
}
