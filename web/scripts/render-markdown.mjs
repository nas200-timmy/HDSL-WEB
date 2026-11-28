// Server-side markdown renderer for the legacy (no-JS) chat surface.
// Bundled to dist-ssr/render-markdown.cjs by scripts/build-ssr.mjs and run by
// org.jackhuang.hmcl.web.plain.MarkdownSsr: one JSON object on stdin
// ({"content": "...", "sources": [...]?}), the HTML fragment on stdout.
// The plugin chain mirrors the SPA's <Markdown /> component so a transcript
// read without JavaScript carries the same markup.
import React from "react";
import { renderToStaticMarkup } from "react-dom/server";
import MarkdownComponent from "react-markdown";
import remarkGfm from "remark-gfm";
import remarkMath from "remark-math";
import rehypeKatex from "rehype-katex";

function readStdin() {
  return new Promise((resolve, reject) => {
    let data = "";
    process.stdin.setEncoding("utf8");
    process.stdin.on("data", (chunk) => (data += chunk));
    process.stdin.on("end", () => resolve(data));
    process.stdin.on("error", reject);
  });
}

function escapeHtml(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function renderSources(sources) {
  if (!Array.isArray(sources) || sources.length === 0) return "";
  const items = sources
    .map((source) => {
      if (!source || typeof source !== "object") return "";
      const title = escapeHtml(source.title || source.url || "");
      const url = typeof source.url === "string" && /^https?:\/\//i.test(source.url)
        ? escapeHtml(source.url)
        : null;
      const index = typeof source.index === "number" ? `[${source.index}] ` : "";
      return url
        ? `<li>${index}<a href="${url}" rel="noopener noreferrer">${title}</a></li>`
        : `<li>${index}${title}</li>`;
    })
    .filter(Boolean)
    .join("");
  return items ? `<div class="md-sources"><ul>${items}</ul></div>` : "";
}

async function main() {
  const raw = await readStdin();
  const envelope = JSON.parse(raw);
  const content = typeof envelope.content === "string" ? envelope.content : "";
  const html = renderToStaticMarkup(
    React.createElement(
      MarkdownComponent,
      {
        remarkPlugins: [remarkGfm, remarkMath],
        rehypePlugins: [rehypeKatex],
      },
      content
    )
  );
  // The wrapper classes are the contract with web-legacy/legacy.css and the
  // PlainLegacyTest assertions: the legacy surface styles `.legacy-md` and
  // `.chat-markdown` rather than the SPA's own markdown classes.
  process.stdout.write(
    '<div class="chat-markdown legacy-md">' + html + renderSources(envelope.sources) + "</div>");
}

main().catch((error) => {
  process.stderr.write(String(error && error.message ? error.message : error));
  process.exit(1);
});
